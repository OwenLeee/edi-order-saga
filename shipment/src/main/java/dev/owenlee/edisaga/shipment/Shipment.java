package dev.owenlee.edisaga.shipment;

import dev.owenlee.edisaga.contracts.ShipmentResult;
import dev.owenlee.edisaga.contracts.ShipmentStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * The last command handled for an order, and what came out of it.
 *
 * @param bookingKey null when the carrier was never asked for a booking
 */
record Shipment(int version, Status status, UUID bookingKey, String carrierReference, Instant bookedAt, String reason) {

  /** BOOKING and CANCELLING: the carrier was asked, or is about to be, and we do not know the end of it. */
  enum Status {
    BOOKING, BOOKED, REFUSED, CANCELLING, CANCELLED;

    boolean isFinal() {
      return this != BOOKING && this != CANCELLING;
    }
  }

  /** The answer that belongs to a final status. */
  ShipmentResult result() {
    return switch (status) {
      case BOOKED -> new ShipmentResult(ShipmentStatus.BOOKED, carrierReference, bookedAt, null);
      case REFUSED -> new ShipmentResult(ShipmentStatus.REFUSED, null, null, reason);
      case CANCELLED -> new ShipmentResult(ShipmentStatus.CANCELLED, null, null, null);
      case BOOKING, CANCELLING -> throw new IllegalStateException(status + " is not an answer");
    };
  }
}
