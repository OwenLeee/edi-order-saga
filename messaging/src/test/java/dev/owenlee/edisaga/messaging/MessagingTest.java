package dev.owenlee.edisaga.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.StockLine;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.messaging.MessagingTestApp.Listeners;
import dev.owenlee.edisaga.testing.Containers;
import dev.owenlee.edisaga.testing.TopicReader;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.config.ConfigResource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;

@SpringBootTest
@Import(Containers.class)
class MessagingTest {

  private static final Duration SOON = Duration.ofSeconds(15);

  @Autowired Outbox outbox;
  @Autowired OutboxRelay relay;
  @Autowired ProcessedMessages processed;
  @Autowired JdbcClient jdbc;
  @Autowired PlatformTransactionManager transactions;
  @Autowired JdbcTransactionManager jdbcTransactions;
  @Autowired KafkaTemplate<String, String> kafka;
  @Autowired KafkaAdmin admin;
  @Autowired KafkaListenerEndpointRegistry listeners;
  @Autowired Listeners heard;
  @Autowired KafkaContainer broker;

  private final MessageCodec codec = new MessageCodec();
  private final String run = UUID.randomUUID().toString().substring(0, 8);
  private TransactionTemplate transaction;
  private TopicReader topics;

  @BeforeEach
  void clean() {
    jdbc.sql("truncate outbox, processed_message").update();
    transaction = new TransactionTemplate(transactions);
    topics = new TopicReader(broker.getBootstrapServers());
    heard.calls.clear();
    heard.early.clear();
    heard.work = text -> {};
  }

  private Envelope<StockLine> message(String po, int number) {
    return Envelope.of("NORTHLINE", run + po, 1, "000001-0001", new StockLine("HA-1001", number));
  }

  private void addAll(int messages, int keys) {
    transaction.executeWithoutResult(t -> {
      for (int i = 0; i < messages; i++) {
        outbox.add(Topics.ORDERS_INBOUND, message("-" + i % keys, i));
      }
    });
  }

  private List<ConsumerRecord<String, String>> sentInThisTest() {
    return topics.everything(Topics.ORDERS_INBOUND).stream().filter(r -> r.key().contains(run)).toList();
  }

  private void assertEveryKeyIsInOrder(List<ConsumerRecord<String, String>> records, int messages, int keys) {
    for (int key = 0; key < keys; key++) {
      List<Integer> expected = new ArrayList<>();
      for (int i = key; i < messages; i += keys) {
        expected.add(i);
      }
      String name = "NORTHLINE:" + run + "-" + key;
      assertThat(records.stream().filter(r -> r.key().equals(name))
          .map(r -> codec.read(r.value(), StockLine.class).body().quantity())).isEqualTo(expected);
    }
  }

  private int waiting() {
    return jdbc.sql("select count(*) from outbox where sent_at is null").query(Integer.class).single();
  }

  @Test
  void aRolledBackMessageIsNeverSent() {
    transaction.executeWithoutResult(t -> {
      outbox.add(Topics.ORDERS_INBOUND, message("", 1));
      t.setRollbackOnly();
    });
    assertThat(relay.sendWaiting()).isZero();
    assertThat(sentInThisTest()).isEmpty();

    Envelope<StockLine> kept = message("", 2);
    transaction.executeWithoutResult(t -> outbox.add(Topics.ORDERS_INBOUND, kept));
    assertThat(relay.sendWaiting()).isEqualTo(1);
    assertThat(relay.sendWaiting()).isZero();
    assertThat(sentInThisTest()).singleElement().satisfies(record -> {
      assertThat(record.key()).isEqualTo("NORTHLINE:" + run);
      assertThat(codec.read(record.value(), StockLine.class)).isEqualTo(kept);
    });
  }

  @Test
  void addingOutsideATransactionFails() {
    assertThatThrownBy(() -> outbox.add(Topics.ORDERS_INBOUND, message("", 1)))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> processed.firstTime("test", UUID.randomUUID()))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void messagesOfOneOrderKeepTheirOrder() {
    addAll(1000, 10);

    assertThat(relay.sendWaiting()).isEqualTo(1000);

    List<ConsumerRecord<String, String>> sent = sentInThisTest();
    assertThat(sent).hasSize(1000);
    assertEveryKeyIsInOrder(sent, 1000, 10);
  }

  @Test
  void twoRelaysSendEachMessageOnce() throws Exception {
    addAll(1000, 10);
    Callable<Void> untilNothingWaits = () -> {
      while (waiting() > 0) {
        relay.sendWaiting();
      }
      return null;
    };
    try (var threads = Executors.newFixedThreadPool(2)) {
      for (Future<Void> done : threads.invokeAll(List.of(untilNothingWaits, untilNothingWaits))) {
        done.get();
      }
    }

    List<ConsumerRecord<String, String>> sent = sentInThisTest();
    assertThat(sent).hasSize(1000);
    assertEveryKeyIsInOrder(sent, 1000, 10);
  }

  @Test
  void whenKafkaIsDownTheMessagesWait() {
    addAll(20, 5);
    var nowhere = new DefaultKafkaProducerFactory<String, String>(Map.of(
        "bootstrap.servers", "localhost:1", "max.block.ms", 300,
        "key.serializer", "org.apache.kafka.common.serialization.StringSerializer",
        "value.serializer", "org.apache.kafka.common.serialization.StringSerializer"));
    try {
      assertThat(new OutboxRelay(jdbc, transactions, new KafkaTemplate<>(nowhere)).sendWaiting()).isZero();
    } finally {
      nowhere.destroy();
    }
    assertThat(waiting()).isEqualTo(20);

    assertThat(relay.sendWaiting()).isEqualTo(20);
    assertThat(waiting()).isZero();
    assertEveryKeyIsInOrder(sentInThisTest(), 20, 5);
  }

  @Test
  void aMessageTheBrokerRefusesOnlyHoldsBackItsOwnOrder() {
    Envelope<StockLine> tooBig = Envelope.of("NORTHLINE", run + "-big", 1, "000001-0001",
        new StockLine("x".repeat(2_000_000), 1));
    transaction.executeWithoutResult(t -> {
      outbox.add(Topics.ORDERS_INBOUND, tooBig);
      outbox.add(Topics.ORDERS_INBOUND, message("-big", 2));
      outbox.add(Topics.ORDERS_INBOUND, message("-other", 3));
    });

    assertThat(relay.sendWaiting()).isEqualTo(1);
    assertThat(relay.sendWaiting()).isZero();

    assertThat(sentInThisTest()).extracting(ConsumerRecord::key).containsExactly("NORTHLINE:" + run + "-other");
    assertThat(waiting()).isEqualTo(2);
  }

  @Test
  void largeMessagesAreNotAllReadAtOnce() {
    transaction.executeWithoutResult(t -> {
      for (int i = 1; i <= 30; i++) {
        outbox.add(Topics.ORDERS_INBOUND,
            Envelope.of("NORTHLINE", run + "-" + i, 1, "000001-0001", new StockLine("x".repeat(900_000), 1)));
      }
    });
    var batches = new AtomicInteger();
    var counting = new JdbcTransactionManager(jdbcTransactions.getDataSource()) {
      @Override
      protected void doBegin(Object transaction, TransactionDefinition definition) {
        batches.incrementAndGet();
        super.doBegin(transaction, definition);
      }
    };

    assertThat(new OutboxRelay(jdbc, counting, kafka).sendWaiting()).isEqualTo(30);

    assertThat(waiting()).isZero();
    assertThat(batches.get()).as("27 MB, 10 MB at a time").isGreaterThanOrEqualTo(3);
  }

  @Test
  void aSeenIdIsRefusedAndARollbackForgetsIt() {
    UUID id = UUID.randomUUID();
    transaction.executeWithoutResult(t -> {
      assertThat(processed.firstTime("one", id)).isTrue();
      t.setRollbackOnly();
    });
    assertThat(processed.seen("one", id)).isFalse();
    assertThat(transaction.<Boolean>execute(t -> processed.firstTime("one", id))).isTrue();
    assertThat(processed.seen("one", id)).isTrue();
    assertThat(processed.seen("another", id)).isFalse();
    assertThat(transaction.<Boolean>execute(t -> processed.firstTime("one", id))).isFalse();
    assertThat(transaction.<Boolean>execute(t -> processed.firstTime("another", id))).isTrue();
  }

  @Test
  void aBadMessageGoesToDeadLettersAndTheNextIsHandled() {
    heard.work = text -> {
      if (text.startsWith("bad")) {
        throw new IllegalArgumentException("cannot read this");
      }
    };
    kafka.send("test.bad", 3, run, "bad " + run);
    kafka.send("test.bad", 3, run, "good " + run);

    await().atMost(SOON).until(() -> heard.calls.contains("good " + run));
    assertThat(heard.calls).containsExactly("bad " + run, "bad " + run, "bad " + run, "good " + run);
    assertThat(topics.withKey("test.bad.bad.dlt", run)).singleElement().satisfies(record -> {
      assertThat(record.value()).isEqualTo("bad " + run);
      assertThat(record.partition()).isEqualTo(3);
    });
  }

  @Test
  void whenTheDatabaseIsDownTheMessageWaits() {
    AtomicInteger tries = new AtomicInteger();
    AtomicInteger handled = new AtomicInteger();
    heard.work = text -> {
      if (tries.incrementAndGet() <= 10) {
        throw new CannotGetJdbcConnectionException("down", new SQLException("no route", "08001"));
      }
      handled.incrementAndGet();
    };
    kafka.send("test.waiting", run, "wait " + run);

    await().atMost(SOON).until(() -> handled.get() == 1);
    assertThat(tries).hasValue(11);
    assertThat(topics.withKey("test.waiting.waiting.dlt", run)).isEmpty();
  }

  @Test
  void aBadMessageStillEndsInDeadLettersAfterTheDatabaseWasDown() {
    AtomicInteger tries = new AtomicInteger();
    heard.work = text -> {
      SQLException cause = tries.incrementAndGet() <= 5
          ? new SQLException("no route", "08001") : new SQLException("breaks a check", "23514");
      throw new IllegalStateException(cause);
    };
    kafka.send("test.waiting", run, "late " + run);

    await().atMost(SOON).until(() -> topics.withKey("test.waiting.waiting.dlt", run).size() == 1);
    assertThat(tries).hasValue(8);
  }

  @Test
  void aNewGroupStartsAtTheBeginning() throws Exception {
    kafka.send("test.early", run, "early " + run).get();

    listeners.getListenerContainer("early").start();

    await().atMost(SOON).untilAsserted(() -> assertThat(heard.early).containsExactly("early " + run));
  }

  @Test
  void everyTopicAndItsDeadLettersExist() throws Exception {
    try (Admin client = Admin.create(admin.getConfigurationProperties())) {
      Map<String, TopicDescription> found = client.describeTopics(List.of(
          "edi.messages.raw", "edi.messages.raw.gateway-translator.dlt",
          "orders.inbound", "orders.inbound.order-inbound.dlt",
          "inventory.commands", "inventory.commands.inventory.dlt",
          "inventory.replies", "inventory.replies.order-inventory.dlt",
          "shipment.commands", "shipment.commands.shipment.dlt",
          "shipment.replies", "shipment.replies.order-shipment.dlt",
          "orders.outcomes", "orders.outcomes.gateway-outcomes.dlt")).allTopicNames().get();
      assertThat(found.values()).allSatisfy(topic -> assertThat(topic.partitions()).hasSize(6));

      ConfigResource raw = new ConfigResource(ConfigResource.Type.TOPIC, "edi.messages.raw");
      assertThat(client.describeConfigs(List.of(raw)).all().get().get(raw).get("retention.ms").value())
          .isEqualTo(String.valueOf(Duration.ofDays(7).toMillis()));
    }
  }

  @Test
  void deadLettersAreKeptForEverAlsoInATopicFromAnOlderVersion() throws Exception {
    ConfigResource topic = new ConfigResource(ConfigResource.Type.TOPIC, "inventory.commands.inventory.dlt");
    try (Admin client = Admin.create(admin.getConfigurationProperties())) {
      assertThat(retention(client, topic)).isEqualTo("-1");
      client.incrementalAlterConfigs(Map.of(topic, List.of(new AlterConfigOp(
          new ConfigEntry("retention.ms", "604800000"), AlterConfigOp.OpType.SET)))).all().get();
      await().atMost(SOON).until(() -> retention(client, topic).equals("604800000"));

      admin.initialize();

      await().atMost(SOON).until(() -> retention(client, topic).equals("-1"));
    }
  }

  private static String retention(Admin client, ConfigResource topic) throws Exception {
    return client.describeConfigs(List.of(topic)).all().get().get(topic).get("retention.ms").value();
  }
}
