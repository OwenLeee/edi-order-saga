package dev.owenlee.edisaga.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.OrderLine;
import dev.owenlee.edisaga.contracts.OrderOutcome;
import dev.owenlee.edisaga.contracts.OrderReceived;
import dev.owenlee.edisaga.contracts.OutcomeStatus;
import dev.owenlee.edisaga.contracts.ReservationResult;
import dev.owenlee.edisaga.contracts.ReservationStatus;
import dev.owenlee.edisaga.contracts.SetReservation;
import dev.owenlee.edisaga.contracts.StockLine;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.messaging.MessageCodec;
import dev.owenlee.edisaga.testing.Containers;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@Import(Containers.class)
class OrderFlowTest {

  private static final String PO = "PO-1-00023";
  private static final Instant TOMORROW = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES);
  private static final OrderReceived ORDER = new OrderReceived(TOMORROW, List.of(new OrderLine(1, "HA-1001", 24)));
  private static final OrderReceived OTHER = new OrderReceived(TOMORROW, List.of(new OrderLine(1, "HA-1001", 25)));
  private static final ReservationResult RESERVED = new ReservationResult(ReservationStatus.RESERVED, null);
  private static final ReservationResult REFUSED =
      new ReservationResult(ReservationStatus.REFUSED, "not enough stock for HA-1020");
  private static final OrderOutcome ACCEPTED = new OrderOutcome(OutcomeStatus.ACCEPTED, null);

  @Autowired OrderFlow flow;
  @Autowired JdbcClient jdbc;
  @Autowired KafkaTemplate<String, String> kafka;
  @Autowired PlatformTransactionManager transactions;

  private final MessageCodec codec = new MessageCodec();

  @BeforeEach
  void clean() {
    jdbc.sql("truncate purchase_order, awaiting_answer, timeline, outbox, processed_message cascade").update();
  }

  private static Envelope<OrderReceived> order(String ediMessageId, OrderReceived body) {
    return Envelope.of("NORTHLINE", PO, 0, ediMessageId, body);
  }

  private static Envelope<ReservationResult> reply(int version, ReservationResult result) {
    return Envelope.of("NORTHLINE", PO, version, "000001-0001", result);
  }

  private <T> List<Envelope<T>> sent(String topic, Class<T> type) {
    return jdbc.sql("select payload from outbox where topic = ? order by id").param(topic).query(String.class).list()
        .stream().map(json -> codec.read(json, type)).toList();
  }

  private List<Envelope<SetReservation>> commands() {
    return sent(Topics.INVENTORY_COMMANDS, SetReservation.class);
  }

  private List<Envelope<OrderOutcome>> outcomes() {
    return sent(Topics.ORDER_OUTCOMES, OrderOutcome.class);
  }

  /** State and version of each order, for example "CONFIRMED 1". */
  private List<String> orders() {
    return jdbc.sql("select state || ' ' || version from purchase_order order by id").query(String.class).list();
  }

  private void confirmedOrder(OrderReceived body) {
    flow.orderReceived(order("000001-0001", body));
    flow.inventoryReplied(reply(1, RESERVED));
  }

  @Test
  void aNewOrderAsksForStockOnce() {
    flow.orderReceived(order("000001-0001", ORDER));

    assertThat(orders()).containsExactly("RESERVING 1");
    assertThat(commands()).singleElement().satisfies(command -> {
      assertThat(command.key()).isEqualTo("NORTHLINE:" + PO);
      assertThat(command.version()).isEqualTo(1);
      assertThat(command.ediMessageId()).isEqualTo("000001-0001");
      assertThat(command.body().lines()).containsExactly(new StockLine("HA-1001", 24));
    });
    assertThat(outcomes()).isEmpty();
  }

  @Test
  void reservedConfirmsTheOrder() {
    confirmedOrder(ORDER);

    assertThat(orders()).containsExactly("CONFIRMED 1");
    assertThat(outcomes()).singleElement().satisfies(outcome -> {
      assertThat(outcome.ediMessageId()).isEqualTo("000001-0001");
      assertThat(outcome.body()).isEqualTo(ACCEPTED);
    });
    assertThat(jdbc.sql("select count(*) from awaiting_answer").query(Integer.class).single()).isZero();
  }

  @Test
  void refusedRejectsItWithTheReason() {
    flow.orderReceived(order("000001-0001", ORDER));
    flow.inventoryReplied(reply(1, REFUSED));

    assertThat(orders()).containsExactly("REJECTED 1");
    assertThat(jdbc.sql("select reason from purchase_order").query(String.class).single())
        .isEqualTo("not enough stock for HA-1020");
    assertThat(outcomes()).extracting(Envelope::body)
        .containsExactly(new OrderOutcome(OutcomeStatus.REJECTED, "not enough stock for HA-1020"));
  }

  @Test
  void anOrderPastItsCancelDateIsRejectedWithoutAskingForStock() {
    flow.orderReceived(order("000001-0001", new OrderReceived(Instant.now().minusSeconds(60), ORDER.lines())));

    assertThat(orders()).containsExactly("REJECTED 0");
    assertThat(commands()).isEmpty();
    assertThat(outcomes()).extracting(Envelope::body)
        .containsExactly(new OrderOutcome(OutcomeStatus.REJECTED, "past its cancel date"));
  }

  @Test
  void theSameOrderAgainGetsTheSameAnswer() {
    flow.orderReceived(order("000001-0001", ORDER));
    flow.inventoryReplied(reply(1, REFUSED));
    flow.orderReceived(order("000002-0001", ORDER));

    assertThat(orders()).hasSize(1);
    assertThat(commands()).hasSize(1);
    assertThat(outcomes()).extracting(Envelope::ediMessageId).containsExactly("000001-0001", "000002-0001");
    assertThat(outcomes().get(1).body()).isEqualTo(outcomes().get(0).body());
  }

  @Test
  void theSameOrderWhileInProgressIsAnsweredAtTheEnd() {
    flow.orderReceived(order("000001-0001", ORDER));
    flow.orderReceived(order("000002-0001", ORDER));
    assertThat(outcomes()).isEmpty();

    flow.inventoryReplied(reply(1, RESERVED));

    assertThat(orders()).containsExactly("CONFIRMED 1");
    assertThat(commands()).hasSize(1);
    assertThat(outcomes()).extracting(Envelope::ediMessageId)
        .containsExactlyInAnyOrder("000001-0001", "000002-0001");
    assertThat(outcomes()).extracting(Envelope::body).containsOnly(ACCEPTED);
  }

  @Test
  void everyoneIsAnsweredWhenVeryManyWait() {
    flow.orderReceived(order("000001-0001", ORDER));
    jdbc.sql("""
        insert into awaiting_answer (edi_message_id, order_id)
        select '000002-' || lpad(i::text, 4, '0'), id from purchase_order, generate_series(1, 2500) i""").update();

    flow.inventoryReplied(reply(1, RESERVED));

    assertThat(outcomes()).hasSize(2501).extracting(Envelope::ediMessageId).doesNotHaveDuplicates();
    assertThat(outcomes()).extracting(Envelope::body).containsOnly(ACCEPTED);
    assertThat(jdbc.sql("select count(*) from awaiting_answer").query(Integer.class).single()).isZero();
    assertThat(jdbc.sql("select detail from timeline where step = 'CONFIRMED'").query(String.class).single())
        .startsWith("answered 000001-0001, 000002-0001").endsWith(" and 2496 more");
  }

  @Test
  void aConfirmedOrderSentAgainAfterItsCancelDateIsStillAccepted() {
    Instant soon = Instant.now().plusSeconds(1);
    OrderReceived shortLived = new OrderReceived(soon, ORDER.lines());
    confirmedOrder(shortLived);
    await().atMost(Duration.ofSeconds(5)).until(() -> Instant.now().isAfter(soon));

    flow.orderReceived(order("000002-0001", shortLived));

    assertThat(orders()).containsExactly("CONFIRMED 1");
    assertThat(outcomes()).extracting(Envelope::body).containsExactly(ACCEPTED, ACCEPTED);
  }

  @Test
  void otherContentIsRefusedAndChangesNothing() {
    flow.orderReceived(order("000001-0001", ORDER));
    flow.orderReceived(order("000002-0001", OTHER));

    assertThat(outcomes()).singleElement().satisfies(outcome -> {
      assertThat(outcome.ediMessageId()).isEqualTo("000002-0001");
      assertThat(outcome.body()).isEqualTo(new OrderOutcome(OutcomeStatus.REJECTED,
          "PO PO-1-00023 exists with other content, send a change order instead"));
    });
    assertThat(orders()).containsExactly("RESERVING 1");

    flow.inventoryReplied(reply(1, RESERVED));
    flow.orderReceived(order("000003-0001", OTHER));

    assertThat(orders()).containsExactly("CONFIRMED 1");
    assertThat(jdbc.sql("select lines -> 0 ->> 'quantity' from purchase_order").query(String.class).single())
        .isEqualTo("24");
    assertThat(outcomes()).extracting(o -> o.ediMessageId() + " " + o.body().status()).containsExactly(
        "000002-0001 REJECTED", "000001-0001 ACCEPTED", "000003-0001 REJECTED");
  }

  @Test
  void thePoTwiceInOneFileOpensOneOrder() {
    flow.orderReceived(order("000001-0001", ORDER));
    flow.orderReceived(order("000001-0002", ORDER));
    flow.inventoryReplied(reply(1, RESERVED));

    assertThat(orders()).hasSize(1);
    assertThat(commands()).hasSize(1);
    assertThat(outcomes()).extracting(Envelope::ediMessageId)
        .containsExactlyInAnyOrder("000001-0001", "000001-0002");
  }

  @Test
  void theSameOrderAtTheSameMomentOpensOneOrder() throws Exception {
    List<Callable<Void>> arrivals = IntStream.rangeClosed(1, 8).<Callable<Void>>mapToObj(i -> () -> {
      flow.orderReceived(order("000001-000" + i, ORDER));
      return null;
    }).toList();
    try (var threads = Executors.newFixedThreadPool(8)) {
      for (var arrival : threads.invokeAll(arrivals)) {
        arrival.get();
      }
    }
    assertThat(orders()).containsExactly("RESERVING 1");
    assertThat(commands()).hasSize(1);
    assertThat(jdbc.sql("select count(*) from awaiting_answer").query(Integer.class).single()).isEqualTo(8);
  }

  @Test
  void aRepeatAndTheReplyAtTheSameMomentAreBothAnswered() throws Exception {
    flow.orderReceived(order("000001-0001", ORDER));

    try (var threads = Executors.newSingleThreadExecutor()) {
      Future<?> reply = new TransactionTemplate(transactions).execute(unfinished -> {
        flow.orderReceived(order("000002-0001", ORDER));
        Future<?> started = threads.submit(() -> flow.inventoryReplied(reply(1, RESERVED)));
        // It has to wait for us. If it did not, it would end the order without seeing the second question.
        await().atMost(Duration.ofSeconds(15)).until(() -> started.isDone() || someoneWaitsForALock());
        return started;
      });
      reply.get();
    }

    assertThat(orders()).containsExactly("CONFIRMED 1");
    assertThat(outcomes()).extracting(Envelope::ediMessageId)
        .containsExactlyInAnyOrder("000001-0001", "000002-0001");
  }

  private boolean someoneWaitsForALock() {
    return jdbc.sql("select exists (select 1 from pg_locks where not granted)").query(Boolean.class).single();
  }

  @Test
  void theSamePoNumberAtTwoRetailersIsTwoOrders() {
    flow.orderReceived(order("000001-0001", ORDER));
    flow.orderReceived(Envelope.of("BAYSIDE", PO, 0, "000002-0001", OTHER));

    assertThat(orders()).containsExactly("RESERVING 1", "RESERVING 1");
    assertThat(commands()).extracting(Envelope::key).containsExactly("NORTHLINE:" + PO, "BAYSIDE:" + PO);
  }

  @Test
  void linesWithTheSameSkuAreAddedUp() {
    flow.orderReceived(order("000001-0001", new OrderReceived(TOMORROW, List.of(
        new OrderLine(1, "HA-1002", 1), new OrderLine(2, "HA-1001", 10), new OrderLine(3, "HA-1001", 5)))));

    assertThat(commands().getFirst().body().lines())
        .containsExactly(new StockLine("HA-1001", 15), new StockLine("HA-1002", 1));
  }

  @Test
  void aSumThatDoesNotFitIsStillACommandThatInventoryCanRefuse() {
    flow.orderReceived(order("000001-0001", new OrderReceived(TOMORROW, List.of(
        new OrderLine(1, "HA-1001", Integer.MAX_VALUE), new OrderLine(2, "HA-1001", 5)))));

    assertThat(commands().getFirst().body().lines())
        .containsExactly(new StockLine("HA-1001", Integer.MAX_VALUE));
  }

  @Test
  void aRepeatedMessageChangesNothing() {
    var order = order("000001-0001", ORDER);
    var reply = reply(1, RESERVED);
    flow.orderReceived(order);
    flow.orderReceived(order);
    flow.inventoryReplied(reply);
    flow.inventoryReplied(reply);
    flow.orderReceived(order);

    assertThat(orders()).containsExactly("CONFIRMED 1");
    assertThat(commands()).hasSize(1);
    assertThat(outcomes()).hasSize(1);
  }

  @Test
  void aLateReplyIsOnlyNoted() {
    flow.orderReceived(order("000001-0001", ORDER));
    int before = timeline();
    flow.inventoryReplied(reply(0, REFUSED));
    assertThat(orders()).containsExactly("RESERVING 1");
    assertThat(timeline()).isEqualTo(before + 1);

    flow.inventoryReplied(reply(1, RESERVED));
    before = timeline();
    flow.inventoryReplied(reply(1, REFUSED));

    assertThat(orders()).containsExactly("CONFIRMED 1");
    assertThat(outcomes()).hasSize(1);
    assertThat(timeline()).isEqualTo(before + 1);
  }

  private int timeline() {
    return jdbc.sql("select count(*) from timeline").query(Integer.class).single();
  }

  @Test
  void bothListenersWorkThroughKafka() {
    var order = order("000001-0001", ORDER);
    kafka.send(Topics.ORDERS_INBOUND, order.key(), codec.write(order));
    await().atMost(Duration.ofSeconds(15)).until(() -> orders().equals(List.of("RESERVING 1")));

    var reply = reply(1, RESERVED);
    kafka.send(Topics.INVENTORY_REPLIES, reply.key(), codec.write(reply));
    await().atMost(Duration.ofSeconds(15)).until(() -> orders().equals(List.of("CONFIRMED 1")));
  }
}
