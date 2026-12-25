package dev.owenlee.edisaga.inventory;

import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.messaging.MessageCodec;
import dev.owenlee.edisaga.messaging.Outbox;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The real outbox, until a test tells it to fail. */
class BreakableOutbox extends Outbox {

  volatile boolean broken;

  BreakableOutbox(JdbcClient jdbc, MessageCodec codec) {
    super(jdbc, codec);
  }

  @Override
  public void add(String topic, Envelope<?> message) {
    if (broken) {
      throw new IllegalStateException("the test broke the outbox");
    }
    super.add(topic, message);
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class Config {

    @Bean
    @Primary
    BreakableOutbox breakableOutbox(JdbcClient jdbc, MessageCodec codec) {
      return new BreakableOutbox(jdbc, codec);
    }
  }
}
