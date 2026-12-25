package dev.owenlee.edisaga.inventory;

import static dev.owenlee.edisaga.contracts.ReservationStatus.RESERVED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.ReservationResult;
import dev.owenlee.edisaga.contracts.SetReservation;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.testing.TopicReader;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.kafka.KafkaContainer;

/** The same reservations, now asked for and answered through Kafka. */
@TestMethodOrder(OrderAnnotation.class)
class ReservationListenerTest extends InventoryFixture {

  private static final String GROUP = "inventory";
  private static final Duration SOON = Duration.ofSeconds(15);

  @Autowired KafkaTemplate<String, String> kafka;
  @Autowired KafkaAdmin admin;
  @Autowired KafkaListenerEndpointRegistry listeners;
  @Autowired KafkaContainer broker;

  private TopicReader topics;

  @BeforeEach
  void theListenerRuns() {
    topics = new TopicReader(broker.getBootstrapServers());
    assertThat(listeners.getAllListenerContainers())
        .as("there is one @KafkaListener, on %s with group \"%s\"", Topics.INVENTORY_COMMANDS, GROUP)
        .singleElement().satisfies(listener -> {
          assertThat(listener.getGroupId()).as("its consumer group").isEqualTo(GROUP);
          assertThat(listener.getContainerProperties().getTopics()).as("its topic")
              .containsExactly(Topics.INVENTORY_COMMANDS);
        });
    listeners.start();
  }

  private void send(String text) {
    kafka.send(Topics.INVENTORY_COMMANDS, RETAILER + ":" + po, text).join();
  }

  private List<Envelope<ReservationResult>> answersOnTheTopic() {
    return topics.withKey(Topics.INVENTORY_REPLIES, RETAILER + ":" + po).stream()
        .map(r -> codec.read(r.value(), ReservationResult.class)).toList();
  }

  @Test
  @Order(1)
  void aCommandOnTheTopicGetsAnAnswer() {
    send(codec.write(command(1, pieces(10, "HA-1001"))));

    await("an answer on " + Topics.INVENTORY_REPLIES).atMost(SOON).until(() -> !answersOnTheTopic().isEmpty());

    assertThat(answersOnTheTopic()).as("one command, one answer").singleElement().satisfies(answer -> {
      assertThat(answer.body()).isEqualTo(new ReservationResult(RESERVED, null));
      assertThat(answer.version()).isEqualTo(1);
    });
    assertThat(reserved()).as("the pieces are set aside").containsExactly(pieces(10, "HA-1001"));
  }

  @Test
  @Order(2)
  void aRepeatedCommandGetsOneAnswer() {
    String command = codec.write(command(1, pieces(10, "HA-1001")));
    send(command);
    send(command);
    send(codec.write(command(2, pieces(4, "HA-1001"))));    // when this one is answered, both others were read

    await("the answer to version 2").atMost(SOON)
        .until(() -> answersOnTheTopic().stream().anyMatch(a -> a.version() == 2));

    assertThat(answersOnTheTopic()).as("the same message twice on the topic gets one answer")
        .extracting(Envelope::version).containsExactly(1, 2);
  }

  @Test
  @Order(3)
  void anUnreadableCommandGoesToDeadLettersAndTheNextIsHandled() {
    send("this is not a command");
    send(codec.write(command(1, pieces(10, "HA-1001"))));

    await("the answer to the good command after the bad one").atMost(SOON)
        .until(() -> !answersOnTheTopic().isEmpty());

    assertThat(topics.withKey(Topics.deadLetters(Topics.INVENTORY_COMMANDS, GROUP), RETAILER + ":" + po))
        .as("the message that cannot be read is kept in the dead letters: let the exception out of the listener,"
            + " do not catch it")
        .extracting(ConsumerRecord::value).containsExactly("this is not a command");
  }

  @Test
  @Order(4)
  void aNegativeQuantityGoesToDeadLetters() {
    // Pieces of another order, because without them the database itself would refuse more stock than there was.
    send(codec.write(commandFor(po + "-other", 1, pieces(100, "HA-1001"))));
    String negative = codec.write(command(1, pieces(3, "HA-1001"))).replace("\"quantity\":3", "\"quantity\":-3");
    send(negative);
    send(codec.write(command(2, pieces(10, "HA-1002"))));    // when this one is answered, the others were read

    await("the answer to version 2").atMost(SOON)
        .until(() -> answersOnTheTopic().stream().anyMatch(a -> a.version() == 2));

    assertThat(negative).contains("-3");
    assertThat(topics.withKey(Topics.deadLetters(Topics.INVENTORY_COMMANDS, GROUP), RETAILER + ":" + po))
        .as("fewer than no pieces is not a command").extracting(ConsumerRecord::value).containsExactly(negative);
    assertThat(available("HA-1001")).as("only the other order's pieces are gone").isEqualTo(PLENTY - 100);
    assertThat(answersOnTheTopic()).as("it was not answered RESERVED").extracting(Envelope::version)
        .containsExactly(2);
  }

  @Test
  @Order(5)
  void commandsSentBeforeTheServiceStartedAreHandled() {
    listeners.stop();
    forgetWhatTheGroupHasRead();
    Envelope<SetReservation> early = command(1, pieces(10, "HA-1001"));
    send(codec.write(early));

    listeners.start();

    await("the answer to a command that was sent before this group existed; a new group must start at the beginning"
        + " of the topic").atMost(SOON).until(() -> !answersOnTheTopic().isEmpty());
    assertThat(reserved()).as("the pieces are set aside").containsExactly(pieces(10, "HA-1001"));
  }

  /** As if the service had never run: Kafka no longer knows this consumer group. */
  private void forgetWhatTheGroupHasRead() {
    try (Admin client = Admin.create(admin.getConfigurationProperties())) {
      await("Kafka to forget the group").atMost(SOON).ignoreExceptionsInstanceOf(ExecutionException.class)
          .until(() -> {
            client.deleteConsumerGroups(List.of(GROUP)).all().get();
            return true;
          });
    }
  }
}
