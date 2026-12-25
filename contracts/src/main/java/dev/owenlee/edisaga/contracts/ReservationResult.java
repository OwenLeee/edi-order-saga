package dev.owenlee.edisaga.contracts;

/** Inventory's answer to a {@link SetReservation}. The reason is null unless the status is REFUSED. */
public record ReservationResult(ReservationStatus status, String reason) {}
