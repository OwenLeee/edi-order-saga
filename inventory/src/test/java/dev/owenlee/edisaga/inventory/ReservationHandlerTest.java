package dev.owenlee.edisaga.inventory;

import static dev.owenlee.edisaga.contracts.ReservationStatus.REFUSED;
import static dev.owenlee.edisaga.contracts.ReservationStatus.RELEASED;
import static dev.owenlee.edisaga.contracts.ReservationStatus.RESERVED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.ReservationResult;
import dev.owenlee.edisaga.contracts.SetReservation;
import dev.owenlee.edisaga.contracts.StockLine;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer.OrderAnnotation;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;

/**
 * The rules for a reservation, from easy to hard. These tests call the handler directly; Kafka comes in
 * {@link ReservationListenerTest}.
 *
 * <p>A command does not say "take 10 more", it says "the reservation of this order is now 10". So it can safely
 * arrive twice.
 */
@TestMethodOrder(OrderAnnotation.class)
class ReservationHandlerTest extends InventoryFixture {

  @Autowired ReservationHandler handler;
  @Autowired KafkaListenerEndpointRegistry listeners;

  @BeforeEach
  void onlyThisTestCallsTheHandler() {
    listeners.stop();
  }

  @Test
  @Order(1)
  void reservesWhenThereIsEnough() {
    Envelope<SetReservation> command = command(1, pieces(10, "HA-1001"), pieces(5, "HA-1002"));

    handler.handle(command);

    assertThat(available("HA-1001")).as("10 pieces of HA-1001 are no longer available").isEqualTo(PLENTY - 10);
    assertThat(available("HA-1002")).as("5 pieces of HA-1002 are no longer available").isEqualTo(PLENTY - 5);
    assertThat(reserved()).as("the order has one reservation line per SKU")
        .containsExactly(pieces(10, "HA-1001"), pieces(5, "HA-1002"));
    assertThat(replies()).as("a command gets exactly one answer").hasSize(1);
    Envelope<ReservationResult> reply = replies().getFirst();
    assertThat(reply.body()).as("the answer says RESERVED, without a reason")
        .isEqualTo(new ReservationResult(RESERVED, null));
    assertThat(reply.version()).as("the answer carries the version of the command it answers").isEqualTo(1);
    assertThat(reply.retailer()).as("the answer is about the same retailer").isEqualTo(command.retailer());
    assertThat(reply.poNumber()).as("the answer is about the same PO").isEqualTo(command.poNumber());
    assertThat(reply.ediMessageId()).as("the answer goes back to the same EDI message")
        .isEqualTo(command.ediMessageId());
  }

  @Test
  @Order(2)
  void refusesTheWholeOrderWhenOneLineIsShort() {
    handler.handle(command(1, pieces(10, "HA-1001"), pieces(FEW + 1, "HA-1020")));

    assertThat(replies()).as("a refusal is an answer too").extracting(Envelope::body)
        .containsExactly(new ReservationResult(REFUSED, "not enough stock for HA-1020"));
    assertThat(available("HA-1001")).as("all or nothing: the line that was possible is not reserved either")
        .isEqualTo(PLENTY);
    assertThat(available("HA-1020")).as("a refused order takes no stock").isEqualTo(FEW);
    assertThat(reserved()).as("a refused order has no reservation lines").isEmpty();
  }

  @Test
  @Order(3)
  void refusesAnUnknownSku() {
    handler.handle(command(1, pieces(10, "HA-1001"), pieces(1, "HA-9999")));

    assertThat(replies()).as("a SKU we do not have is refused with a reason, it is not an error of the program")
        .extracting(Envelope::body).containsExactly(new ReservationResult(REFUSED, "unknown SKU HA-9999"));
    assertThat(available("HA-1001")).as("all or nothing: the known SKU is not reserved either").isEqualTo(PLENTY);
    assertThat(reserved()).as("a refused order has no reservation lines").isEmpty();
  }

  @Test
  @Order(4)
  void theSameMessageTwiceDoesNothingTheSecondTime() {
    Envelope<SetReservation> command = command(1, pieces(10, "HA-1001"));

    handler.handle(command);
    handler.handle(command);

    assertThat(available("HA-1001")).as("Kafka may deliver a message twice, the stock goes down once")
        .isEqualTo(PLENTY - 10);
    assertThat(replies()).as("a message id that was handled before gets no second answer").hasSize(1);
  }

  @Test
  @Order(5)
  void theSameVersionAgainRepeatsTheAnswer() {
    handler.handle(command(1, pieces(10, "HA-1001")));
    handler.handle(command(1, pieces(10, "HA-1001")));

    assertThat(available("HA-1001")).as("the same version is the same command, the stock goes down once")
        .isEqualTo(PLENTY - 10);
    assertThat(reserved()).as("the reservation stays as it was").containsExactly(pieces(10, "HA-1001"));
    assertThat(replies()).as("the order service sends a command again (with a new message id) when it misses the"
        + " answer, so it must get the answer again").hasSize(2);
    assertThat(replies().get(1).body()).as("the second answer is the same as the first")
        .isEqualTo(replies().get(0).body());
    assertThat(replies()).as("both answers carry the version of the command").extracting(Envelope::version)
        .containsExactly(1, 1);
  }

  @Test
  @Order(6)
  void aRefusalIsRepeatedEvenWhenStockCameBack() {
    handler.handle(command(1, pieces(FEW + 1, "HA-1020")));
    jdbc.sql("update stock set starting_quantity = 1000, available = 1000 where sku = 'HA-1020'").update();

    handler.handle(command(1, pieces(FEW + 1, "HA-1020")));

    assertThat(replies()).as("a command that has its answer keeps it: the order service may have told the retailer"
            + " no already").extracting(Envelope::body)
        .containsExactly(new ReservationResult(REFUSED, "not enough stock for HA-1020"),
            new ReservationResult(REFUSED, "not enough stock for HA-1020"));
    assertThat(available("HA-1020")).as("repeating a refusal takes no stock").isEqualTo(1000);
    assertThat(reserved()).as("repeating a refusal reserves nothing").isEmpty();
  }

  @Test
  @Order(7)
  void aSmallerVersionIsIgnored() {
    handler.handle(command(2, pieces(4, "HA-1001")));
    handler.handle(command(1, pieces(10, "HA-1001")));

    assertThat(available("HA-1001")).as("version 1 is older than what we have done, it changes nothing")
        .isEqualTo(PLENTY - 4);
    assertThat(reserved()).as("the reservation of version 2 stays").containsExactly(pieces(4, "HA-1001"));
    assertThat(replies()).as("nobody waits for an answer to an old command").extracting(Envelope::version)
        .containsExactly(2);
  }

  @Test
  @Order(8)
  void aBiggerVersionReplacesTheReservation() {
    handler.handle(command(1, pieces(10, "HA-1001")));
    handler.handle(command(2, pieces(4, "HA-1001")));

    assertThat(available("HA-1001")).as("a command sets the reservation, it does not add to it: 4 in total, not 14")
        .isEqualTo(PLENTY - 4);
    assertThat(reserved()).as("the new line replaces the old one").containsExactly(pieces(4, "HA-1001"));
    assertThat(replies()).as("each version gets its own answer").extracting(r -> r.version() + " " + r.body().status())
        .containsExactly("1 RESERVED", "2 RESERVED");
  }

  @Test
  @Order(9)
  void settingEverythingToZeroPutsTheStockBack() {
    handler.handle(command(1, pieces(10, "HA-1001")));
    handler.handle(command(2, pieces(0, "HA-1001")));

    assertThat(available("HA-1001")).as("setting a reservation to 0 gives its pieces back").isEqualTo(PLENTY);
    assertThat(reserved()).as("a line of 0 pieces is no line").isEmpty();
    assertThat(replies().getLast().body()).as("when nothing is left reserved the answer is RELEASED")
        .isEqualTo(new ReservationResult(RELEASED, null));
  }

  @Test
  @Order(10)
  void aRefusedChangeKeepsTheOldReservation() {
    handler.handle(command(1, pieces(10, "HA-1020")));
    handler.handle(command(2, pieces(500, "HA-1020")));

    assertThat(replies().getLast().body()).as("there are not 500 pieces, not even with the 10 it already has")
        .isEqualTo(new ReservationResult(REFUSED, "not enough stock for HA-1020"));
    assertThat(reserved()).as("a change that is refused leaves the old reservation alone")
        .containsExactly(pieces(10, "HA-1020"));
    assertThat(available("HA-1020")).as("the 10 pieces are still set aside, and only those").isEqualTo(FEW - 10);
  }

  @Test
  @Order(11)
  void nothingIsLeftWhenItFailsHalfway() {
    Envelope<SetReservation> command = command(1, pieces(10, "HA-1001"));
    outbox.broken = true;

    assertThatThrownBy(() -> handler.handle(command))
        .as("an error must reach the caller, otherwise Kafka thinks the message was handled")
        .hasStackTraceContaining("the test broke the outbox");

    assertThat(available("HA-1001")).as("one transaction: without the answer there is no change of stock")
        .isEqualTo(PLENTY);
    assertThat(reserved()).as("one transaction: without the answer there is no reservation line").isEmpty();
    assertThat(jdbc.sql("select count(*) from processed_message").query(Integer.class).single())
        .as("one transaction: the message does not count as handled, or it would be skipped next time").isZero();

    outbox.broken = false;
    handler.handle(command);

    assertThat(replies()).as("the same message works when it comes again").extracting(Envelope::body)
        .containsExactly(new ReservationResult(RESERVED, null));
    assertThat(available("HA-1001")).as("and takes the stock once").isEqualTo(PLENTY - 10);
  }

  @Test
  @Order(12)
  void twoOrdersForTheLastPiecesCannotBothWin() throws Exception {
    try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
      for (int round = 1; round <= 20; round++) {
        freshStock();
        String one = po + "-A" + round;
        String two = po + "-B" + round;

        atTheSameTime(threads, commandFor(one, 1, pieces(150, "HA-1020")),
            commandFor(two, 1, pieces(150, "HA-1020")));

        List<ReservationResult> answers = new ArrayList<>();
        repliesFor(one).forEach(r -> answers.add(r.body()));
        repliesFor(two).forEach(r -> answers.add(r.body()));
        assertThat(answers).as("round %d: 200 pieces, two orders of 150 at the same moment: one gets them, the other"
                + " is refused", round)
            .containsExactlyInAnyOrder(new ReservationResult(RESERVED, null),
                new ReservationResult(REFUSED, "not enough stock for HA-1020"));
        assertThat(available("HA-1020")).as("round %d: only the winner's pieces are gone", round).isEqualTo(50);
      }
    }
  }

  @Test
  @Order(13)
  void oppositeSkuOrderDoesNotDeadlock() throws Exception {
    StockLine[] upwards = new StockLine[5];
    StockLine[] downwards = new StockLine[5];
    for (int i = 0; i < 5; i++) {
      upwards[i] = pieces(1, "HA-100" + (i + 1));
      downwards[4 - i] = upwards[i];
    }
    try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
      for (int round = 1; round <= 50; round++) {
        atTheSameTime(threads, commandFor(po + "-A" + round, 1, upwards),
            commandFor(po + "-B" + round, 1, downwards));
      }
    }
    assertThat(available("HA-1001")).as("all 100 orders got their piece").isEqualTo(PLENTY - 100);
    assertThat(available("HA-1005")).as("all 100 orders got their piece").isEqualTo(PLENTY - 100);
  }

  @Test
  @Order(14)
  void aSkuThatIsNoLongerNamedIsPutBack() {
    handler.handle(command(1, pieces(10, "HA-1001"), pieces(5, "HA-1002")));
    handler.handle(command(2, pieces(10, "HA-1001")));

    assertThat(available("HA-1002")).as("a command holds the whole reservation: a SKU it does not name is no longer"
        + " reserved").isEqualTo(PLENTY);
    assertThat(available("HA-1001")).as("the SKU that is still named stays reserved").isEqualTo(PLENTY - 10);
    assertThat(reserved()).as("the line of the SKU that is gone is gone too").containsExactly(pieces(10, "HA-1001"));
    assertThat(replies().getLast().body()).as("something is still reserved")
        .isEqualTo(new ReservationResult(RESERVED, null));
  }

  @Test
  @Order(15)
  void twoVersionsAtTheSameMomentLeaveTheBiggerOne() throws Exception {
    try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
      for (int round = 1; round <= 25; round++) {
        freshStock();

        // Nothing is known about the order yet.
        atTheSameTime(threads, command(1, pieces(10, "HA-1001"), pieces(5, "HA-1002")),
            command(2, pieces(4, "HA-1001")));
        assertThat(reserved()).as("round %d: version 2 stays, whoever came first", round)
            .containsExactly(pieces(4, "HA-1001"));
        assertThat(available("HA-1001")).as("round %d: the stock fits version 2", round).isEqualTo(PLENTY - 4);
        assertThat(available("HA-1002")).as("round %d: the stock fits version 2", round).isEqualTo(PLENTY);

        // Now there is a record of it. That is another case: the first time the insert alone makes one of them wait.
        atTheSameTime(threads, command(3, pieces(7, "HA-1001"), pieces(3, "HA-1002")),
            command(4, pieces(2, "HA-1001")));
        assertThat(reserved()).as("round %d: version 4 stays, whoever came first", round)
            .containsExactly(pieces(2, "HA-1001"));
        assertThat(available("HA-1001")).as("round %d: the stock fits version 4", round).isEqualTo(PLENTY - 2);
        assertThat(available("HA-1002")).as("round %d: the stock fits version 4", round).isEqualTo(PLENTY);
      }
    }
  }

  @Test
  @Order(16)
  void linesOfOneSkuThatAreTooManyTogetherChangeNothing() {
    // Pieces of another order, because without them the database itself would refuse more stock than there was.
    handler.handle(commandFor(po + "-other", 1, pieces(100, "HA-1001")));

    assertThatThrownBy(() -> handler.handle(
        command(1, pieces(Integer.MAX_VALUE, "HA-1001"), pieces(Integer.MAX_VALUE, "HA-1001"))))
        .as("the sum does not fit in an int; it must not turn into a small or negative number")
        .isInstanceOf(ArithmeticException.class);

    assertThat(available("HA-1001")).as("only the other order's pieces are gone").isEqualTo(PLENTY - 100);
    assertThat(reserved()).as("nothing is reserved").isEmpty();
    assertThat(replies()).as("it was not answered RESERVED").isEmpty();
  }

  private void atTheSameTime(ExecutorService threads, Envelope<SetReservation> one, Envelope<SetReservation> two)
      throws Exception {
    CyclicBarrier start = new CyclicBarrier(2);
    List<Future<?>> both = new ArrayList<>();
    for (Envelope<SetReservation> command : List.of(one, two)) {
      both.add(threads.submit(() -> {
        start.await();
        handler.handle(command);
        return null;
      }));
    }
    for (Future<?> done : both) {
      try {
        done.get();
      } catch (ExecutionException e) {
        throw new AssertionError("two commands at the same moment must both be handled, but one failed with: "
            + e.getCause(), e.getCause());
      }
    }
  }
}
