package dev.owenlee.edisaga.messaging;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The ids of handled messages. Kafka may deliver a message more than once; this is how a consumer notices. */
public class ProcessedMessages {

  private final JdbcClient jdbc;

  public ProcessedMessages(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Remembers the id in the caller's transaction. False when this consumer has seen it.
   * IllegalStateException without a transaction.
   */
  public boolean firstTime(String consumer, UUID messageId) {
    CallersTransaction.require("ProcessedMessages.firstTime");
    return jdbc.sql("insert into processed_message (consumer, message_id) values (?, ?) on conflict do nothing")
        .params(consumer, messageId)
        .update() == 1;
  }
}
