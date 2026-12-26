package dev.owenlee.edisaga.shipment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import dev.owenlee.edisaga.carrier.Booking;
import dev.owenlee.edisaga.contracts.ShipmentStatus;
import dev.owenlee.edisaga.shipment.Carrier.Listed;
import dev.owenlee.edisaga.shipment.Carrier.Page;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@Timeout(180)
@ExtendWith(OutputCaptureExtension.class)
class CarrierCheckTest extends ShipmentFixture {

  /** The carrier has a booking, and this is what our records say about it. */
  private UUID booking(String number, String status) {
    UUID key = UUID.randomUUID();
    assertThat(carrier.book(key, RETAILER, "PO-" + number, PIECES).status()).isEqualTo(ShipmentStatus.BOOKED);
    if (status != null) {
      jdbc.sql("insert into shipment (retailer, po_number, version, status, booking_key) values (?, ?, 2, ?, ?)")
          .params(RETAILER, "PO-" + number, status, key).update();
    }
    return key;
  }

  private int recorded() {
    return jdbc.sql("select count(*) from carrier_check").query(Integer.class).single();
  }

  @Test
  void theCheckReadsEveryPage(CapturedOutput output) {
    for (int i = 1; i <= 1000; i++) {
      carrier.book(UUID.randomUUID(), RETAILER, "PO-" + i, PIECES);
    }
    UUID last = booking("last", "CANCELLED");

    assertThat(check.run()).hasValue(1);

    assertThat(sim.bookings()).hasSize(1000).extracting(Booking::key).doesNotContain(last.toString());
    assertThat(output.getOut().lines().filter(l -> l.contains("ERROR") && l.contains("know nothing about")))
        .as("one line for all of them").singleElement().asString().contains("1000 bookings").hasSizeLessThan(600);
  }

  @Test
  void theCheckCancelsALateBooking() {
    faults("delayMs=0", "bookLateEvery=1");
    handler.book(book(2));
    handler.cancel(cancel(3, Instant.now()));
    assertThat(answers()).containsExactly("UNAVAILABLE 2", "CANCELLED 3");
    assertThat(check.run()).as("the carrier has not finished it yet").hasValue(0);
    await().atMost(LONG).until(() -> sim.bookings().size() == 1);

    assertThat(check.run()).hasValue(1);

    assertThat(sim.bookings()).isEmpty();
    assertThat(jdbc.sql("select cancelled_again from carrier_check order by id").query(Integer.class).list())
        .containsExactly(0, 1);
    assertThat(answers()).as("the order has its answer already").hasSize(2);
  }

  @Test
  void theCheckLeavesOthersAlone(CapturedOutput output) {
    UUID unknown = booking("1", null);
    booking("2", "BOOKING");
    booking("3", "BOOKED");
    booking("4", "CANCELLING");
    booking("5", "REFUSED");

    assertThat(check.run()).hasValue(1);

    assertThat(sim.bookings()).extracting(Booking::poNumber).containsExactly("PO-1", "PO-2", "PO-3", "PO-4");
    assertThat(output.getOut()).contains("1 bookings that we know nothing about, the first are [" + unknown + "]");
  }

  @Test
  void aCheckThatDidNotGetThroughIsNotRecorded() {
    booking("1", "CANCELLED");
    booking("2", "CANCELLED");
    faults("failAll=true");
    assertThat(check.run()).isEmpty();

    faults("delayMs=0", "failCancels=1");
    assertThat(check.run()).as("a cancellation failed").isEmpty();
    assertThat(recorded()).isZero();

    assertThat(check.run()).hasValue(2);
    assertThat(recorded()).isEqualTo(1);
  }

  @Test
  void oneBookingThatCannotBeCancelledDoesNotHoldUpTheNext() {
    UUID first = booking("1", "CANCELLED");
    booking("2", "CANCELLED");
    carrier.around = call -> carrier.calls.getLast().endsWith(first.toString()) ? unavailable("answered 503")
        : call.get();

    assertThat(check.run()).isEmpty();

    assertThat(sim.bookings()).extracting(Booking::key).isEqualTo(List.of(first.toString()));
  }

  private static final Page UNREADABLE = Page.none("answered something we cannot read");

  @Autowired Shipments shipments;

  /** The lines that say that no comparison has got through for too long. */
  private static List<String> alarms(CapturedOutput output) {
    return output.getOut().lines().filter(l -> l.contains("ERROR") && l.contains("No comparison")).toList();
  }

  @Test
  void itIsAnErrorWhenNoComparisonGetsThroughForTooLong(CapturedOutput output) {
    assertThat(check.run()).hasValue(0);
    carrier.list = after -> UNREADABLE;
    assertThat(check.run()).isEmpty();
    assertThat(alarms(output)).as("the last one is not long ago").isEmpty();

    jdbc.sql("update carrier_check set finished_at = '2026-01-02T03:04:05Z'").update();
    check.run();
    check.run();
    assertThat(alarms(output)).as("at each try").hasSize(2).allSatisfy(line -> assertThat(line)
        .contains("since 2026-01-02T03:04:05Z", "the list: answered something we cannot read"));

    carrier.list = null;
    assertThat(check.run()).hasValue(0);
    carrier.list = after -> UNREADABLE;
    check.run();
    assertThat(alarms(output)).as("quiet after one that got through").hasSize(2);
  }

  @Test
  void beforeTheFirstComparisonTheStartOfTheServiceCounts(CapturedOutput output) throws Exception {
    carrier.list = after -> Page.none("no answer within 10 s");
    new CarrierCheck(carrier, shipments, Duration.ofMinutes(10)).run();
    assertThat(alarms(output)).isEmpty();

    var impatient = new CarrierCheck(carrier, shipments, Duration.ofSeconds(3));
    impatient.run();
    assertThat(alarms(output)).isEmpty();
    Thread.sleep(3_000);
    impatient.run();

    assertThat(alarms(output)).singleElement().asString().contains("the list: no answer within 10 s");
  }

  @Test
  void aCancellationThatDoesNotGetThroughIsNamed(CapturedOutput output) throws Exception {
    booking("1", "CANCELLED");
    carrier.around = call -> unavailable("answered 503");
    var impatient = new CarrierCheck(carrier, shipments, Duration.ofSeconds(1));
    Thread.sleep(1_000);

    assertThat(impatient.run()).isEmpty();

    assertThat(alarms(output)).singleElement().asString()
        .contains("the cancellation of CR-00000001: answered 503");
  }

  @Test
  void aListThatNeverEndsIsGivenUp(CapturedOutput output) {
    var pages = new AtomicInteger();
    carrier.list = after -> new Page(List.of(new Listed("not ours", "AA-%09d".formatted(pages.incrementAndGet()))),
        null);
    var impatient = new CarrierCheck(carrier, shipments, Duration.ofSeconds(1));

    assertTimeoutPreemptively(LONG, () -> assertThat(impatient.run()).isEmpty());

    assertThat(alarms(output)).singleElement().asString().contains("took too long and did not end");
    assertThat(recorded()).isZero();
  }

  @Test
  void cancellationsThatTakeTooLongAreGivenUp() {
    for (int i = 1; i <= 50; i++) {
      booking("" + i, "CANCELLED");
    }
    carrier.calls.clear();
    carrier.around = call -> {
      LockSupport.parkNanos(Duration.ofMillis(100).toNanos());
      return call.get();
    };

    assertThat(new CarrierCheck(carrier, shipments, Duration.ofSeconds(1)).run()).isEmpty();

    assertThat(carrier.calls).hasSizeBetween(1, 15);
  }

  @Test
  void aListThatGoesBackIsGivenUp(CapturedOutput output) throws Exception {
    var pages = new AtomicInteger();
    carrier.list = after -> {
      assertThat(pages.incrementAndGet()).as("pages").isLessThan(5);
      return new Page(List.of(new Listed("not ours", after.isEmpty() ? "CR-9" : "CR-5")), null);
    };
    var impatient = new CarrierCheck(carrier, shipments, Duration.ofSeconds(1));
    Thread.sleep(1_000);

    assertThat(impatient.run()).isEmpty();

    assertThat(pages).hasValue(2);
    assertThat(alarms(output)).singleElement().asString().contains("the list goes back from CR-9 to CR-5");
    assertThat(recorded()).isZero();
  }
}
