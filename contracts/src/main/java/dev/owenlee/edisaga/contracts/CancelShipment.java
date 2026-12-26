package dev.owenlee.edisaga.contracts;

import java.time.Instant;

/**
 * Undoes the transport of an order, also when nobody knows whether it was booked.
 *
 * @param unlessBookedBy a booking that we know of is kept when the carrier made it by then; null: undo it in any case
 */
public record CancelShipment(Instant unlessBookedBy) {}
