package dev.owenlee.edisaga.shipment;

import dev.owenlee.edisaga.contracts.ShipmentResult;
import dev.owenlee.edisaga.contracts.ShipmentStatus;
import dev.owenlee.edisaga.shipment.Carrier.Listed;
import dev.owenlee.edisaga.shipment.Carrier.Page;
import dev.owenlee.edisaga.shipment.Shipment.Status;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Compares the carrier's list of bookings with our records. A carrier can finish a request long after we gave up on it
 * and cancelled, and then it has a booking that nobody wants. Cancelling once more is always safe: a key is used for
 * one booking only and never again.
 */
@Component
class CarrierCheck {

  private static final Logger log = LoggerFactory.getLogger(CarrierCheck.class);
  private static final int NAMED = 5;

  private final Carrier carrier;
  private final Shipments shipments;
  private final Duration overdueAfter;
  private final Instant serviceStartedAt = Instant.now();

  CarrierCheck(Carrier carrier, Shipments shipments,
               @Value("${edisaga.carrier.check-overdue-after}") Duration overdueAfter) {
    this.carrier = carrier;
    this.shipments = shipments;
    this.overdueAfter = overdueAfter;
  }

  /** How many of something, and the first few. There may be very many. */
  private static final class Some {

    private int number;
    private final List<String> first = new ArrayList<>();

    void add(String one) {
      number++;
      if (first.size() < NAMED) {
        first.add(one);
      }
    }
  }

  /**
   * Cancels every booking that we have refused or cancelled in our records. Returns how many; empty when the list could
   * not be read to its end or a cancellation did not get through. One such try means little, because there is a next
   * one soon. But when none gets through for a long time somebody has to know, because nothing else finds a late
   * booking.
   */
  Optional<Integer> run() {
    var comparison = new Comparison();
    comparison.readTheList();
    Some cancelled = comparison.cancelled;
    Some unknown = comparison.unknown;
    if (cancelled.number > 0) {
      log.warn("The carrier had {} bookings that we had cancelled or that it had refused. They are cancelled again,"
          + " the first are {}", cancelled.number, cancelled.first);
    }
    if (unknown.number > 0) {
      log.error("The carrier has {} bookings that we know nothing about, the first are {}", unknown.number,
          unknown.first);
    }
    if (comparison.failure != null) {
      sayWhenOverdue(comparison.failure);
      return Optional.empty();
    }
    shipments.compared(comparison.startedAt, cancelled.number);
    return Optional.of(cancelled.number);
  }

  private void sayWhenOverdue(String failure) {
    Instant since = shipments.lastCompared().orElse(serviceStartedAt);
    if (!since.plus(overdueAfter).isAfter(Instant.now())) {
      log.error("No comparison with the carrier's list has got through since {}, so nobody would notice a booking that"
          + " it finished after we cancelled it. The last try failed: {}", since, failure);
    }
  }

  /**
   * Reads the list once. Only one page is in memory at a time: the list holds every booking there ever was, except for
   * the cancelled ones.
   */
  private final class Comparison {

    private final Instant startedAt = Instant.now();
    private final long startedNanos = System.nanoTime();
    private final Some cancelled = new Some();
    private final Some unknown = new Some();
    /** Null as long as everything gets through. */
    private String failure;

    void readTheList() {
      String after = "";
      while (!tookTooLong()) {
        Page page = carrier.bookingsAfter(after);
        if (page.failure() != null) {
          fail("the list: " + page.failure());
          return;
        }
        if (page.bookings().isEmpty()) {
          return;
        }
        String last = page.bookings().getLast().reference();
        if (last.compareTo(after) <= 0) {
          fail("the list goes back from " + after + " to " + last);
          return;
        }
        compare(page.bookings());
        after = last;
      }
    }

    /** A list can go on for ever, and so can the cancellations when each of them has to wait. */
    private boolean tookTooLong() {
      boolean tooLong = System.nanoTime() - startedNanos >= overdueAfter.toNanos();
      if (tooLong) {
        fail("it took too long and did not end");
      }
      return tooLong;
    }

    /** The first reason is the one to know. */
    private void fail(String why) {
      failure = failure == null ? why : failure;
    }

    private void compare(List<Listed> page) {
      Map<UUID, Listed> ours = new LinkedHashMap<>();
      for (Listed booking : page) {
        keyIn(booking).ifPresentOrElse(key -> ours.put(key, booking), () -> unknown.add(booking.key()));
      }
      Map<UUID, Status> known = shipments.statusOf(ours.keySet());
      for (var entry : ours.entrySet()) {
        Status status = known.get(entry.getKey());
        if (status == null) {
          unknown.add(entry.getValue().key());
        } else if (status == Status.REFUSED || status == Status.CANCELLED) {
          if (tookTooLong()) {
            return;
          }
          cancel(entry.getKey(), entry.getValue().reference());
        }
      }
    }

    private void cancel(UUID key, String reference) {
      ShipmentResult result = carrier.cancel(key);
      if (result.status() == ShipmentStatus.CANCELLED) {
        cancelled.add(reference);
      } else {
        fail("the cancellation of " + reference + ": " + result.reason());
      }
    }
  }

  private static Optional<UUID> keyIn(Listed booking) {
    try {
      UUID key = UUID.fromString(booking.key());
      return key.toString().equals(booking.key()) ? Optional.of(key) : Optional.empty();
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
  }
}
