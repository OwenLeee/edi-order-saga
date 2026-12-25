package dev.owenlee.edisaga.tools;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;

/** Counts the messages in all dead-letter topics that nobody has dealt with yet. */
final class DeadLetters {

  /** Whoever deals with dead letters reads them in this consumer group. */
  private static final String GROUP = "dead-letters";

  private DeadLetters() {}

  static long count(String bootstrapServers) throws ExecutionException, InterruptedException {
    try (Admin kafka = Admin.create(Map.of("bootstrap.servers", bootstrapServers))) {
      List<String> topics = kafka.listTopics().names().get().stream().filter(t -> t.endsWith(".dlt")).toList();
      List<TopicPartition> partitions = kafka.describeTopics(topics).allTopicNames().get().values().stream()
          .flatMap(t -> t.partitions().stream().map(p -> new TopicPartition(t.name(), p.partition()))).toList();
      var starts = kafka.listOffsets(partitions.stream()
          .collect(Collectors.toMap(p -> p, p -> OffsetSpec.earliest()))).all().get();
      var ends = kafka.listOffsets(partitions.stream()
          .collect(Collectors.toMap(p -> p, p -> OffsetSpec.latest()))).all().get();
      Map<TopicPartition, OffsetAndMetadata> read = readSoFar(kafka);
      return partitions.stream().mapToLong(p -> {
        OffsetAndMetadata done = read.get(p);
        return ends.get(p).offset() - (done == null ? starts.get(p).offset() : done.offset());
      }).sum();
    }
  }

  private static Map<TopicPartition, OffsetAndMetadata> readSoFar(Admin kafka) throws InterruptedException {
    try {
      return kafka.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata().get();
    } catch (ExecutionException e) {
      return Map.of();      // the group does not exist: nobody has read any
    }
  }
}
