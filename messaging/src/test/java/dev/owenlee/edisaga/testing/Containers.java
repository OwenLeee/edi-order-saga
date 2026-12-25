package dev.owenlee.edisaga.testing;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** One PostgreSQL and one Kafka for all tests of a module. */
@TestConfiguration(proxyBeanMethods = false)
public class Containers {

  private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17");

  // Like in compose.yaml: a topic that nobody created is a mistake, not something to make up.
  private static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0")
      .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false")
      .withEnv("KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS", "0")
      .withEnv("KAFKA_HEAP_OPTS", "-Xms256m -Xmx512m");

  @Bean
  @ServiceConnection
  PostgreSQLContainer postgres() {
    return POSTGRES;
  }

  @Bean
  @ServiceConnection
  KafkaContainer kafka() {
    return KAFKA;
  }
}
