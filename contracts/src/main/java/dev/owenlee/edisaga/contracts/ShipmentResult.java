package dev.owenlee.edisaga.contracts;

import java.time.Instant;

/**
 * The answer to a {@link BookShipment} or a {@link CancelShipment}.
 *
 * @param carrierReference null unless the status is BOOKED
 * @param bookedAt         by the carrier's clock; null unless the status is BOOKED
 * @param reason           null unless the status is REFUSED or UNAVAILABLE
 */
public record ShipmentResult(ShipmentStatus status, String carrierReference, Instant bookedAt, String reason) {}
