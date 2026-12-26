package dev.owenlee.edisaga.contracts;

import java.time.Instant;

/**
 * Undoes the transport of an order, also when nobody knows whether it was booked.
 *
 * @param unlessBookedBy a booking that the carrier made by then is kept; null: undo it in any case
 */
public record CancelShipment(Instant unlessBookedBy) {}
