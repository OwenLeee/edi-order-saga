package dev.owenlee.edisaga.shipment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.testing.TopicReader;
import java.time.Duration;
import java.time.Instant;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.kafka.KafkaContainer;

/** The same commands, now through Kafka. */
class ShipmentListenerTest extends ShipmentFixture {

  @Autowired KafkaTemplate<String, String> kafka;
  @Autowired KafkaContainer broker;
  @Autowired KafkaProperties settings;
  @Value("${edisaga.carrier.answer-within}") Duration answerWithin;

  private void send(String text) {
    kafka.send(Topics.SHIPMENT_COMMANDS, RETAILER + ":" + po, text).join();
  }

  @Test
  void throughKafka() {
    send(codec.write(book(2)));
    await().atMost(LONG).until(() -> answers().size() == 1);
    send(codec.write(cancel(3, Instant.now().minusSeconds(3600))));
    await().atMost(LONG).until(() -> answers().size() == 2);

    assertThat(answers()).containsExactly("BOOKED 2", "CANCELLED 3");
    await("both answers on " + Topics.SHIPMENT_REPLIES).atMost(LONG).until(() ->
        new TopicReader(broker.getBootstrapServers()).withKey(Topics.SHIPMENT_REPLIES, RETAILER + ":" + po).size() == 2);
  }

  @Test
  void anUnreadableCommandGoesToDeadLetters() {
    String otherType = codec.write(book(2)).replace("BookShipment", "SetReservation");
    send("this is not a command");
    send(otherType);
    send(codec.write(book(2)));

    await("the answer to the good command after the bad ones").atMost(LONG).until(() -> answers().size() == 1);

    assertThat(new TopicReader(broker.getBootstrapServers())
        .withKey(Topics.deadLetters(Topics.SHIPMENT_COMMANDS, "shipment"), RETAILER + ":" + po))
        .extracting(ConsumerRecord::value).containsExactly("this is not a command", otherType);
  }

  @Test
  void aFullBatchOfSlowAnswersFits() {
    var consumer = settings.getConsumer();

    assertThat(answerWithin.multipliedBy(consumer.getMaxPollRecords()).multipliedBy(2))
        .isLessThan(consumer.getMaxPollInterval());
  }
}
