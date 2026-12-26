package dev.owenlee.edisaga.shipment;

import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.messaging.MessageCodec;
import dev.owenlee.edisaga.messaging.Outbox;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The real outbox, until a test tells it to fail a few times. */
class BreakableOutbox extends Outbox {

  volatile int failures;

  BreakableOutbox(JdbcClient jdbc, MessageCodec codec) {
    super(jdbc, codec);
  }

  @Override
  public void add(String topic, Envelope<?> message) {
    if (failures > 0) {
      failures--;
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
