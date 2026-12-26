package dev.owenlee.edisaga.messaging;

import dev.owenlee.edisaga.contracts.Topics;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.TopicConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin.NewTopics;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.support.KafkaUtils;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;

/** Everything a service needs to talk to Kafka safely. */
@AutoConfiguration
@EnableScheduling
public class MessagingAutoConfiguration {

  private static final Logger log = LoggerFactory.getLogger(MessagingAutoConfiguration.class);

  /** Which consumer groups read which topic. Each pair gets its own dead letters. */
  private static final Map<String, List<String>> GROUPS = Map.of(
      Topics.EDI_RAW, List.of("gateway-translator"),
      Topics.ORDERS_INBOUND, List.of("order-inbound"),
      Topics.INVENTORY_COMMANDS, List.of("inventory"),
      Topics.INVENTORY_REPLIES, List.of("order-inventory"),
      Topics.SHIPMENT_COMMANDS, List.of("shipment"),
      Topics.SHIPMENT_REPLIES, List.of("order-shipment"),
      Topics.ORDER_OUTCOMES, List.of("gateway-outcomes"));

  @Bean
  MessageCodec messageCodec() {
    return new MessageCodec();
  }

  @Bean
  Outbox outbox(JdbcClient jdbc, MessageCodec codec) {
    return new Outbox(jdbc, codec);
  }

  @Bean
  ProcessedMessages processedMessages(JdbcClient jdbc) {
    return new ProcessedMessages(jdbc);
  }

  @Bean
  OutboxRelay outboxRelay(JdbcClient jdbc, PlatformTransactionManager transactions,
                          KafkaTemplate<String, String> kafka) {
    return new OutboxRelay(jdbc, transactions, kafka);
  }

  @Bean
  @ConditionalOnBooleanProperty(name = "edisaga.outbox.scheduled", matchIfMissing = true)
  OutboxSchedule outboxSchedule(OutboxRelay relay) {
    return new OutboxSchedule(relay);
  }

  @Bean
  NewTopics topics() {
    List<NewTopic> topics = new ArrayList<>();
    GROUPS.forEach((topic, groups) -> {
      TopicBuilder builder = TopicBuilder.name(topic).partitions(Topics.PARTITIONS).replicas(1);
      if (topic.equals(Topics.EDI_RAW)) {
        builder.config(TopicConfig.RETENTION_MS_CONFIG, String.valueOf(Duration.ofDays(7).toMillis()));
      }
      topics.add(builder.build());
      // Without a time limit. With Kafka's own of 7 days a message that nobody has looked at would vanish.
      groups.forEach(group -> topics.add(TopicBuilder.name(Topics.deadLetters(topic, group))
          .partitions(Topics.PARTITIONS).replicas(1).config(TopicConfig.RETENTION_MS_CONFIG, "-1").build()));
    });
    return new NewTopics(topics.toArray(NewTopic[]::new));
  }

  /** Spring Boot gives this to every {@code @KafkaListener}. */
  @Bean
  ListenerErrorHandler listenerErrorHandler(KafkaTemplate<String, String> kafka,
      @Value("${edisaga.retry.our-fault-delay:2s}") Duration ourFaultDelay,
      @Value("${edisaga.retry.their-fault-delay:1s}") Duration theirFaultDelay) {
    var publisher = new DeadLetterPublishingRecoverer(kafka, (message, error) -> new TopicPartition(
        Topics.deadLetters(message.topic(), KafkaUtils.getConsumerGroupId()), message.partition()));
    return new ListenerErrorHandler((message, consumer, error) -> {
      publisher.accept(message, consumer, error);
      log.error("Message {} from {}-{} at offset {} cannot be handled and is now in the dead letters",
          message.key(), message.topic(), message.partition(), message.offset(), error);
    }, ourFaultDelay, theirFaultDelay);
  }
}
