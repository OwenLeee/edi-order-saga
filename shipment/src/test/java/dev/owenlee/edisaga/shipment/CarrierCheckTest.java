package dev.owenlee.edisaga.shipment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.owenlee.edisaga.carrier.Booking;
import dev.owenlee.edisaga.contracts.ShipmentStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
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
}
