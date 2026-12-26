package dev.owenlee.edisaga.carrier;

import java.time.Instant;
import java.util.Map;

/**
 * A transport that the carrier has promised.
 *
 * @param key    the Idempotency-Key of the request
 * @param pieces per SKU
 */
public record Booking(String key, String reference, String shipTo, String poNumber, Map<String, Integer> pieces,
                      Instant bookedAt) {}
