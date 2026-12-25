package dev.owenlee.edisaga.messaging;

import dev.owenlee.edisaga.contracts.Envelope;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Messages leave a service only through here, so a change and its messages are saved together or not at all. */
public class Outbox {

  private final JdbcClient jdbc;
  private final MessageCodec codec;

  public Outbox(JdbcClient jdbc, MessageCodec codec) {
    this.jdbc = jdbc;
    this.codec = codec;
  }

  /** Saves the message in the caller's transaction; IllegalStateException without one. */
  public void add(String topic, Envelope<?> message) {
    CallersTransaction.require("Outbox.add");
    jdbc.sql("insert into outbox (topic, message_key, message_id, payload) values (?, ?, ?, ?)")
        .params(topic, message.key(), message.messageId(), codec.write(message))
        .update();
  }
}
