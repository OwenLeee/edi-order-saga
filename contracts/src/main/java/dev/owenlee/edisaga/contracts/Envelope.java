package dev.owenlee.edisaga.contracts;

import java.time.Instant;
import java.util.UUID;

/**
 * What every message on Kafka looks like.
 *
 * @param messageId    new for every send, so a consumer can recognise a repeat
 * @param version      number of the command this message is, or answers; 0 where there are no commands
 * @param ediMessageId the EDI message all of this goes back to, for example 000007-0041
 */
public record Envelope<T>(UUID messageId, String type, String retailer, String poNumber,
                          int version, String ediMessageId, Instant sentAt, T body) {

  /** New random id, type = the body's simple class name, sentAt = now. */
  public static <T> Envelope<T> of(String retailer, String poNumber, int version, String ediMessageId, T body) {
    return new Envelope<>(UUID.randomUUID(), body.getClass().getSimpleName(), retailer, poNumber, version,
        ediMessageId, Instant.now(), body);
  }

  /** The Kafka key: everything about one order lands on one partition and keeps its order. */
  public String key() {
    return retailer + ":" + poNumber;
  }
}
