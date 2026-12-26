package dev.owenlee.edisaga.tools;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.ConfigException;
import org.apache.kafka.common.errors.DisconnectException;
import org.apache.kafka.common.errors.GroupIdNotFoundException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;

/** The messages in all dead-letter topics that nobody has dealt with yet. */
final class DeadLetters {

  /** Whoever deals with dead letters reads them in this consumer group. */
  private static final String GROUP = "dead-letters";
  private static final int LONGEST_ERROR = 200;

  private final String bootstrapServers;

  DeadLetters(String bootstrapServers) {
    this.bootstrapServers = bootstrapServers;
  }

  record DeadLetter(String topic, String key, Instant at, String error) {}

  private record Range(long from, long to) {}

  private interface Question<T> {
    T ask() throws ExecutionException, InterruptedException;
  }

  private static <T> T kafka(Question<T> question) throws ExecutionException, InterruptedException {
    try {
      return question.ask();
    } catch (ExecutionException | KafkaException e) {
      for (Throwable cause = e; cause != null; cause = cause.getCause()) {
        // ConfigException: there is no computer of that name, because the container does not run.
        if (cause instanceof TimeoutException || cause instanceof DisconnectException
            || cause instanceof ConfigException) {
          throw new UnreachableException("Kafka", e);
        }
      }
      throw e;
    }
  }

  /** @param patience how long Kafka may take for one answer */
  long count(Duration patience) throws ExecutionException, InterruptedException {
    return kafka(() -> waiting(patience).values().stream().mapToLong(r -> r.to() - r.from()).sum());
  }

  private Map<TopicPartition, Range> waiting(Duration patience) throws ExecutionException, InterruptedException {
    int millis = (int) patience.toMillis();
    try (Admin kafka = Admin.create(Map.of("bootstrap.servers", bootstrapServers,
        "request.timeout.ms", millis, "default.api.timeout.ms", millis))) {
      List<String> topics = kafka.listTopics().names().get().stream().filter(t -> t.endsWith(".dlt")).toList();
      List<TopicPartition> partitions = kafka.describeTopics(topics).allTopicNames().get().values().stream()
          .flatMap(t -> t.partitions().stream().map(p -> new TopicPartition(t.name(), p.partition()))).toList();
      var starts = kafka.listOffsets(partitions.stream()
          .collect(Collectors.toMap(p -> p, p -> OffsetSpec.earliest()))).all().get();
      var ends = kafka.listOffsets(partitions.stream()
          .collect(Collectors.toMap(p -> p, p -> OffsetSpec.latest()))).all().get();
      Map<TopicPartition, OffsetAndMetadata> read = readSoFar(kafka);
      return partitions.stream().collect(Collectors.toMap(p -> p, p -> {
        OffsetAndMetadata done = read.get(p);
        return new Range(done == null ? starts.get(p).offset() : done.offset(), ends.get(p).offset());
      }));
    }
  }

  private static Map<TopicPartition, OffsetAndMetadata> readSoFar(Admin kafka)
      throws ExecutionException, InterruptedException {
    try {
      return kafka.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata().get();
    } catch (ExecutionException e) {
      if (e.getCause() instanceof GroupIdNotFoundException) {
        return Map.of();      // nobody has read any
      }
      throw e;
    }
  }

  /** Shows every one of them, and leaves them where they are. Returns how many. */
  long list(Consumer<DeadLetter> show) throws ExecutionException, InterruptedException {
    return kafka(() -> read((batch, consumer) -> batch.forEach(message -> show.accept(new DeadLetter(message.topic(),
        message.key() == null ? "" : text(message.key()), Instant.ofEpochMilli(message.timestamp()),
        error(message))))));
  }

  /**
   * Sends every one of them back to the topic it came from. If this stops in the middle, some are sent twice the next
   * time. That is harmless, because every consumer knows the ids of the messages it has finished.
   */
  long resend() throws ExecutionException, InterruptedException {
    return kafka(this::sendBack);
  }

  private long sendBack() throws ExecutionException, InterruptedException {
    try (var producer = new KafkaProducer<>(Map.of("bootstrap.servers", bootstrapServers, "acks", "all"),
        new ByteArraySerializer(), new ByteArraySerializer())) {
      return read((batch, consumer) -> {
        for (var message : batch) {
          producer.send(new ProducerRecord<>(header(message, "kafka_dlt-original-topic"), message.key(),
              message.value())).get();
        }
        Map<TopicPartition, OffsetAndMetadata> done = new HashMap<>();
        batch.forEach(m -> done.put(new TopicPartition(m.topic(), m.partition()),
            new OffsetAndMetadata(m.offset() + 1)));
        consumer.commitSync(done);
      });
    }
  }

  private interface Work {
    void on(List<ConsumerRecord<byte[], byte[]>> batch, KafkaConsumer<byte[], byte[]> consumer)
        throws ExecutionException, InterruptedException;
  }

  /** Up to what is there now: a message that fails again after it was sent back does not go round in circles. */
  private long read(Work work) throws ExecutionException, InterruptedException {
    Map<TopicPartition, Range> waiting = waiting(Duration.ofSeconds(30));
    waiting.values().removeIf(range -> range.from() >= range.to());
    long number = 0;
    try (var consumer = new KafkaConsumer<>(Map.of("bootstrap.servers", bootstrapServers, "group.id", GROUP,
        "enable.auto.commit", false, "auto.offset.reset", "none"), new ByteArrayDeserializer(),
        new ByteArrayDeserializer())) {
      consumer.assign(waiting.keySet());
      waiting.forEach((partition, range) -> consumer.seek(partition, range.from()));
      while (waiting.entrySet().stream().anyMatch(e -> consumer.position(e.getKey()) < e.getValue().to())) {
        ConsumerRecords<byte[], byte[]> found = consumer.poll(Duration.ofSeconds(1));
        List<ConsumerRecord<byte[], byte[]>> batch = new ArrayList<>();
        found.forEach(m -> {
          if (m.offset() < waiting.get(new TopicPartition(m.topic(), m.partition())).to()) {
            batch.add(m);
          }
        });
        if (!batch.isEmpty()) {
          work.on(batch, consumer);
          number += batch.size();
        }
      }
    }
    return number;
  }

  private static String header(ConsumerRecord<byte[], byte[]> message, String name) {
    Header header = message.headers().lastHeader(name);
    if (header == null) {
      throw new IllegalStateException("message %d of %s-%d has no header %s".formatted(message.offset(),
          message.topic(), message.partition(), name));
    }
    return text(header.value());
  }

  /** The first line of what the service said about it. */
  private static String error(ConsumerRecord<byte[], byte[]> message) {
    Header header = message.headers().lastHeader("kafka_dlt-exception-message");
    String error = header == null ? "" : text(header.value()).lines().findFirst().orElse("");
    return error.length() > LONGEST_ERROR ? error.substring(0, LONGEST_ERROR) + "..." : error;
  }

  private static String text(byte[] bytes) {
    return new String(bytes, StandardCharsets.UTF_8);
  }
}
