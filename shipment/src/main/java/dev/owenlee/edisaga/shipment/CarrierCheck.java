package dev.owenlee.edisaga.shipment;

import dev.owenlee.edisaga.contracts.ShipmentStatus;
import dev.owenlee.edisaga.shipment.Carrier.Listed;
import dev.owenlee.edisaga.shipment.Shipment.Status;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

  CarrierCheck(Carrier carrier, Shipments shipments) {
    this.carrier = carrier;
    this.shipments = shipments;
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
   * not be read to its end or a cancellation did not get through. Only one page is in memory at a time: the list holds
   * every booking there ever was, except for the cancelled ones.
   */
  Optional<Integer> run() {
    Instant start = Instant.now();
    Some cancelled = new Some();
    Some unknown = new Some();
    boolean complete = compare(cancelled, unknown);
    if (cancelled.number > 0) {
      log.warn("The carrier had {} bookings that we had cancelled or that it had refused. They are cancelled again,"
          + " the first are {}", cancelled.number, cancelled.first);
    }
    if (unknown.number > 0) {
      log.error("The carrier has {} bookings that we know nothing about, the first are {}", unknown.number,
          unknown.first);
    }
    if (!complete) {
      return Optional.empty();
    }
    shipments.compared(start, cancelled.number);
    return Optional.of(cancelled.number);
  }

  private boolean compare(Some cancelled, Some unknown) {
    boolean complete = true;
    String after = "";
    while (true) {
      Optional<List<Listed>> page = carrier.bookingsAfter(after);
      if (page.isEmpty()) {
        return false;
      }
      if (page.get().isEmpty()) {
        return complete;
      }
      String last = page.get().getLast().reference();
      if (last.compareTo(after) <= 0) {
        log.error("The carrier's list goes back from {} to {}, so it would never end", after, last);
        return false;
      }
      complete &= compare(page.get(), cancelled, unknown);
      after = last;
    }
  }

  private boolean compare(List<Listed> page, Some cancelled, Some unknown) {
    Map<UUID, Listed> ours = new LinkedHashMap<>();
    for (Listed booking : page) {
      keyIn(booking).ifPresentOrElse(key -> ours.put(key, booking), () -> unknown.add(booking.key()));
    }
    Map<UUID, Status> known = shipments.statusOf(ours.keySet());
    boolean complete = true;
    for (var entry : ours.entrySet()) {
      Status status = known.get(entry.getKey());
      if (status == null) {
        unknown.add(entry.getValue().key());
      } else if (status == Status.REFUSED || status == Status.CANCELLED) {
        if (carrier.cancel(entry.getKey()).status() == ShipmentStatus.CANCELLED) {
          cancelled.add(entry.getValue().reference());
        } else {
          complete = false;
        }
      }
    }
    return complete;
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
