package dev.owenlee.edisaga.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.owenlee.edisaga.contracts.BookShipment;
import dev.owenlee.edisaga.contracts.CancelShipment;
import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.OrderLine;
import dev.owenlee.edisaga.contracts.OrderReceived;
import dev.owenlee.edisaga.contracts.SetReservation;
import dev.owenlee.edisaga.contracts.StockLine;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

/** The way of an order from the stock to the transport and back. Time moves by changing the row, not by waiting. */
class SagaFlowTest extends OrderFixture {

  private static final String TOO_LATE = "no transport could be booked before the cancel date";
  private static final String DATE_HAS_PASSED = "cancel_at = now() - interval '1 minute'";

  private Instant cancelAt() {
    return jdbc.sql("select cancel_at from purchase_order").query((row, i) -> row.getTimestamp(1).toInstant()).single();
  }

  /** Brings the order to an open state on the usual way. */
  private void orderIn(OrderState state) {
    flow.orderReceived(order("000001-0001", ORDER));
    if (state != OrderState.RESERVING) {
      flow.inventoryReplied(reply(1, RESERVED));
    }
    if (state == OrderState.CANCELLING || state == OrderState.RELEASING) {
      flow.shipmentReplied(reply(2, booked(TOMORROW.plusSeconds(1))));
    }
    if (state == OrderState.RELEASING) {
      flow.shipmentReplied(reply(3, CANCELLED));
    }
    assertThat(orders()).singleElement().asString().startsWith(state.name());
  }

  @Test
  void aReservedOrderAsksForATransport() {
    flow.orderReceived(order("000001-0001", new OrderReceived(TOMORROW, List.of(
        new OrderLine(1, "HA-1002", 1), new OrderLine(2, "HA-1001", 10), new OrderLine(3, "HA-1001", 5)))));
    flow.inventoryReplied(reply(1, RESERVED));

    assertThat(orders()).containsExactly("BOOKING 2");
    assertThat(bookings()).singleElement().satisfies(command -> {
      assertThat(command.key()).isEqualTo("NORTHLINE:" + PO);
      assertThat(command.version()).isEqualTo(2);
      assertThat(command.ediMessageId()).isEqualTo("000001-0001");
      assertThat(command.body().pieces())
          .containsExactly(new StockLine("HA-1001", 15), new StockLine("HA-1002", 1));
    });
    assertThat(outcomes()).isEmpty();
  }

  @Test
  void bookedInTimeConfirms() {
    bookingOrder();
    flow.shipmentReplied(reply(2, booked(Instant.now())));

    assertThat(orders()).containsExactly("CONFIRMED 2");
    assertThat(outcomes()).singleElement().extracting(Envelope::body).isEqualTo(ACCEPTED);
    assertThat(nothingIsDue()).isTrue();
  }

  @Test
  void bookedExactlyOnTheCancelDateConfirms() {
    bookingOrder();
    flow.shipmentReplied(reply(2, booked(TOMORROW)));

    assertThat(orders()).containsExactly("CONFIRMED 2");
  }

  /** The reply waited in Kafka while this service was down. */
  @Test
  void bookedInTimeButHeardAfterTheDateConfirms() {
    bookingOrder();
    set(DATE_HAS_PASSED);
    flow.shipmentReplied(reply(2, booked(Instant.now().minusSeconds(3600))));

    assertThat(orders()).containsExactly("CONFIRMED 2");
    assertThat(cancellations()).isEmpty();
    assertThat(outcomes()).extracting(Envelope::body).containsExactly(ACCEPTED);
  }

  @Test
  void bookedTooLateUndoesBothSteps() {
    bookingOrder();
    flow.shipmentReplied(reply(2, booked(TOMORROW.plusMillis(1))));
    assertThat(orders()).containsExactly("CANCELLING 3");
    assertThat(cancellations()).singleElement().extracting(Envelope::body).isEqualTo(new CancelShipment(TOMORROW));

    flow.shipmentReplied(reply(3, CANCELLED));
    assertThat(orders()).containsExactly("RELEASING 4");
    assertThat(stockCommands().getLast().body()).isEqualTo(new SetReservation(List.of()));
    assertThat(outcomes()).as("nobody is answered before everything is undone").isEmpty();

    flow.inventoryReplied(reply(4, RELEASED));
    assertThat(orders()).containsExactly("CANCELLED 4");
    assertThat(commands())
        .containsExactly("SetReservation 1", "BookShipment 2", "CancelShipment 3", "SetReservation 4");
    assertThat(outcomes()).extracting(Envelope::body).containsExactly(notAccepted(TOO_LATE));
    assertThat(nothingIsDue()).isTrue();
    assertThat(timeline()).containsExactly(
        "ORDER RECEIVED: message 000001-0001, cancel date " + TOMORROW,
        "STOCK REQUESTED: 24 x HA-1001", "STOCK RESERVED: command 1",
        "BOOKING REQUESTED: 24 x HA-1001", "BOOKED TOO LATE: CR-00000001 at " + TOMORROW.plusMillis(1),
        "CANCELLATION REQUESTED: undo step 2", "BOOKING CANCELLED: command 3",
        "RELEASE REQUESTED: undo step 1", "STOCK RELEASED: command 4",
        "CANCELLED: " + TOO_LATE + ", answered 000001-0001");
  }

  @Test
  void refusedByTheCarrierReleasesTheStock() {
    bookingOrder();
    flow.shipmentReplied(reply(2, refused("no truck on that day")));
    assertThat(orders()).containsExactly("RELEASING 3");
    assertThat(stockCommands().getLast().body().lines()).isEmpty();
    assertThat(cancellations()).as("there is nothing to cancel").isEmpty();

    flow.inventoryReplied(reply(3, RELEASED));

    assertThat(orders()).containsExactly("CANCELLED 3");
    assertThat(outcomes()).extracting(Envelope::body)
        .containsExactly(notAccepted("refused by the carrier: no truck on that day"));
  }

  @Test
  void reservedAfterTheDateIsReleased() {
    flow.orderReceived(order("000001-0001", ORDER));
    set(DATE_HAS_PASSED);
    flow.inventoryReplied(reply(1, RESERVED));
    flow.inventoryReplied(reply(2, RELEASED));

    assertThat(orders()).containsExactly("CANCELLED 2");
    assertThat(commands()).containsExactly("SetReservation 1", "SetReservation 2");
    assertThat(outcomes()).extracting(Envelope::body).containsExactly(notAccepted(TOO_LATE));
  }

  @Test
  void unavailableAsksAgainLaterAndLater() {
    bookingOrder();
    List<Long> pauses = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      flow.shipmentReplied(reply(2, UNAVAILABLE));
      assertThat(lookAgain()).as("not before it is time").isFalse();
      pauses.add(jdbc.sql("select round(extract(epoch from retry_at - updated_at)) from purchase_order")
          .query(Long.class).single());
      set("retry_at = now() - interval '1 second'");
      assertThat(lookAgain()).isTrue();
      assertThat(lookAgain()).as("asked once").isFalse();
    }

    assertThat(pauses).containsExactly(30L, 60L, 120L, 240L, 300L, 300L);
    assertThat(orders()).containsExactly("BOOKING 2");
    assertThat(bookings()).hasSize(7).extracting(Envelope::version).containsOnly(2);
    assertThat(bookings()).extracting(Envelope::messageId).doesNotHaveDuplicates();
    assertThat(bookings()).extracting(Envelope::body).containsOnly(
        new BookShipment(List.of(new StockLine("HA-1001", 24))));
    assertThat(outcomes()).isEmpty();
    assertThat(needsAttention()).isFalse();
    assertThat(timeline()).contains("CARRIER UNAVAILABLE: no answer within 2 s, next try in 30 s",
        "CARRIER UNAVAILABLE: no answer within 2 s, next try in 1 min", "ASKED AGAIN: command 2, try 2");
  }

  @Test
  void eachCommandCountsItsTriesFromTheStart() {
    bookingOrder();
    for (int i = 0; i < 4; i++) {
      flow.shipmentReplied(reply(2, UNAVAILABLE));
    }
    set(DATE_HAS_PASSED);
    lookAgain();
    flow.shipmentReplied(reply(3, UNAVAILABLE));

    assertThat(timeline()).last().asString().endsWith("next try in 30 s");
  }

  @ParameterizedTest
  @CsvSource({"false", "true"})
  void pastTheDateWithoutAnAnswerIsCancelled(boolean waitingForARetry) {
    bookingOrder();
    if (waitingForARetry) {
      flow.shipmentReplied(reply(2, UNAVAILABLE));
      set("retry_at = now() - interval '1 second'");
    }
    assertThat(jdbc.sql("select retry_at is not null from purchase_order").query(Boolean.class).single())
        .isEqualTo(waitingForARetry);
    set(DATE_HAS_PASSED);

    assertThat(lookAgain()).isTrue();

    assertThat(orders()).containsExactly("CANCELLING 3");
    assertThat(commands()).as("the date goes before a try that is due")
        .containsExactly("SetReservation 1", "BookShipment 2", "CancelShipment 3");
    assertThat(timeline()).contains("CANCEL DATE PASSED: the carrier may have booked it or not");
    assertThat(lookAgain()).isFalse();

    flow.shipmentReplied(reply(3, CANCELLED));
    flow.inventoryReplied(reply(4, RELEASED));
    assertThat(outcomes()).extracting(Envelope::body).containsExactly(notAccepted(TOO_LATE));
  }

  @ParameterizedTest
  @EnumSource(value = OrderState.class, names = {"RESERVING", "CANCELLING", "RELEASING"})
  void theDateAloneChangesNothingInAnyOtherState(OrderState state) {
    orderIn(state);
    List<String> before = commands();
    set(DATE_HAS_PASSED);

    assertThat(lookAgain()).isFalse();

    assertThat(orders()).singleElement().asString().startsWith(state.name());
    assertThat(commands()).isEqualTo(before);
  }

  @Test
  void aBookingMadeInTimeSurvivesTheCancellation() {
    bookingOrder();
    set(DATE_HAS_PASSED);
    lookAgain();
    flow.shipmentReplied(reply(3, booked(cancelAt().minusSeconds(1))));

    assertThat(orders()).containsExactly("CONFIRMED 3");
    assertThat(outcomes()).extracting(Envelope::body).containsExactly(ACCEPTED);
    assertThat(jdbc.sql("select reason is null from purchase_order").query(Boolean.class).single()).isTrue();
    assertThat(stockCommands()).as("the stock stays").hasSize(1);
  }

  @Test
  void undoingIsNeverGivenUp() {
    orderIn(OrderState.CANCELLING);
    for (int i = 0; i < 20; i++) {
      flow.shipmentReplied(reply(3, UNAVAILABLE));
      set("retry_at = now() - interval '1 second'");
      assertThat(lookAgain()).isTrue();
    }
    assertThat(orders()).containsExactly("CANCELLING 3");
    assertThat(cancellations()).hasSize(21);

    flow.shipmentReplied(reply(3, CANCELLED));
    for (int i = 0; i < 20; i++) {
      set("reply_due_at = now() - interval '1 second'");
      assertThat(lookAgain()).isTrue();
    }
    assertThat(orders()).containsExactly("RELEASING 4");
    assertThat(stockCommands()).hasSize(22);
  }

  @ParameterizedTest
  @EnumSource(value = OrderState.class, names = {"RESERVING", "BOOKING", "CANCELLING", "RELEASING"})
  void noReplyAsksAgainAndCallsForAPerson(OrderState state) {
    orderIn(state);
    List<String> before = commands();
    List<String> waiting = orders();
    assertThat(lookAgain()).isFalse();
    set("reply_due_at = now() - interval '1 second'");

    assertThat(lookAgain()).isTrue();

    assertThat(orders()).as("this says nothing about the order").isEqualTo(waiting);
    assertThat(commands()).hasSize(before.size() + 1).last().isEqualTo(before.getLast());
    assertThat(needsAttention()).isTrue();
    assertThat(timeline()).last().isEqualTo("NO REPLY: none for 10 min, asked again, needs a person");
    assertThat(lookAgain()).as("the next one only after 10 more minutes").isFalse();

    int version = Integer.parseInt(waiting.getFirst().replaceAll("\\D", ""));
    switch (state) {
      case RESERVING -> flow.inventoryReplied(reply(version, RESERVED));
      case RELEASING -> flow.inventoryReplied(reply(version, RELEASED));
      default -> flow.shipmentReplied(reply(version, UNAVAILABLE));
    }
    assertThat(needsAttention()).as("a reply is a reply").isFalse();
  }

  @Test
  void theMarkSaysSinceWhen() {
    bookingOrder();
    set("reply_due_at = now() - interval '1 second'");
    lookAgain();
    set("reply_due_at = now() - interval '1 second', needs_attention_since = now() - interval '1 hour'");
    lookAgain();

    assertThat(jdbc.sql("select needs_attention_since < now() - interval '59 minutes' from purchase_order")
        .query(Boolean.class).single()).isTrue();
  }

  @Test
  void lateRepliesAreOnlyNoted() {
    flow.orderReceived(order("000001-0001", ORDER));
    flow.inventoryReplied(reply(0, REFUSED));
    flow.shipmentReplied(reply(1, CANCELLED));
    assertThat(orders()).as("an older version, and a reply for another step").containsExactly("RESERVING 1");
    flow.inventoryReplied(reply(1, RESERVED));
    flow.inventoryReplied(reply(1, REFUSED));
    flow.inventoryReplied(reply(2, REFUSED));
    assertThat(orders()).containsExactly("BOOKING 2");
    flow.shipmentReplied(reply(2, booked(Instant.now())));
    flow.shipmentReplied(reply(2, booked(TOMORROW.plusSeconds(60))));
    flow.shipmentReplied(reply(2, UNAVAILABLE));

    assertThat(orders()).containsExactly("CONFIRMED 2");
    assertThat(outcomes()).hasSize(1);
    assertThat(commands()).containsExactly("SetReservation 1", "BookShipment 2");
    assertThat(timeline().stream().filter(l -> l.startsWith("LATE REPLY IGNORED"))).hasSize(6)
        .last().isEqualTo("LATE REPLY IGNORED: shipment said UNAVAILABLE to command 2, the order is CONFIRMED at command 2");
    assertThat(nothingIsDue()).isTrue();
  }

  @Test
  void aReplyThatMakesNoSenseThrows() {
    orderIn(OrderState.RELEASING);
    var reply = reply(4, RESERVED);

    assertThatThrownBy(() -> flow.inventoryReplied(reply)).isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("NORTHLINE " + PO).hasMessageContaining("RELEASING");
    assertThat(orders()).containsExactly("RELEASING 4");
    assertThatThrownBy(() -> flow.inventoryReplied(reply)).as("it is not remembered as done")
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @EnumSource(value = OrderState.class, names = {"RESERVING", "BOOKING", "CANCELLING", "RELEASING"})
  void theSameOrderInEveryOpenStateIsAnsweredAtTheEnd(OrderState state) {
    orderIn(state);
    flow.orderReceived(order("000002-0001", ORDER));
    assertThat(outcomes()).isEmpty();

    int version = Integer.parseInt(orders().getFirst().replaceAll("\\D", ""));
    switch (state) {
      case RESERVING -> flow.inventoryReplied(reply(version, REFUSED));
      case BOOKING -> {
        flow.shipmentReplied(reply(version, refused("no truck on that day")));
        flow.inventoryReplied(reply(version + 1, RELEASED));
      }
      case CANCELLING -> {
        flow.shipmentReplied(reply(version, CANCELLED));
        flow.inventoryReplied(reply(version + 1, RELEASED));
      }
      default -> flow.inventoryReplied(reply(version, RELEASED));
    }

    assertThat(orders()).hasSize(1);
    assertThat(outcomes()).extracting(Envelope::ediMessageId).containsExactlyInAnyOrder("000001-0001", "000002-0001");
    assertThat(new HashSet<>(outcomes().stream().map(Envelope::body).toList())).hasSize(1);
    assertThat(outcomes().getFirst().body()).isNotEqualTo(ACCEPTED);
  }

  /** Runs both at the same moment, as well as that can be done. */
  private static void together(Callable<?> one, Callable<?> other) throws Exception {
    var start = new CyclicBarrier(2);
    try (var threads = Executors.newFixedThreadPool(2)) {
      for (var done : threads.invokeAll(List.<Callable<Object>>of(() -> {
        start.await();
        return one.call();
      }, () -> {
        start.await();
        return other.call();
      }))) {
        done.get();
      }
    }
  }

  @Test
  void theReplyAndTheDateAtTheSameMoment() throws Exception {
    for (int round = 0; round < 50; round++) {
      clean();
      bookingOrder();
      set(DATE_HAS_PASSED);
      Instant inTime = cancelAt().minusSeconds(1);
      long id = orderId();

      together(() -> {
        flow.shipmentReplied(reply(2, booked(inTime)));
        return null;
      }, () -> flow.lookAgain(id));

      if (orders().equals(List.of("CONFIRMED 2"))) {
        assertThat(cancellations()).isEmpty();
        assertThat(outcomes()).hasSize(1);
      } else {
        assertThat(orders()).containsExactly("CANCELLING 3");
        assertThat(cancellations()).hasSize(1);
        assertThat(outcomes()).isEmpty();
      }
    }
  }

  @Test
  void twoWatchesAskOnce() throws Exception {
    for (int round = 0; round < 20; round++) {
      clean();
      bookingOrder();
      flow.shipmentReplied(reply(2, UNAVAILABLE));
      set("retry_at = now() - interval '1 second'");
      long id = orderId();

      together(() -> flow.lookAgain(id), () -> flow.lookAgain(id));

      assertThat(bookings()).hasSize(2).extracting(Envelope::messageId).doesNotHaveDuplicates();
    }
  }
}
