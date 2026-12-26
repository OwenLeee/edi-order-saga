package dev.owenlee.edisaga.messaging;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import org.apache.kafka.common.errors.ApiException;
import org.apache.kafka.common.errors.RetriableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sends the waiting messages of the outbox to Kafka.
 *
 * <p>A message is marked as sent after the broker has confirmed it. If the program stops in between, the message
 * is sent again, which is why every consumer remembers the ids it has handled.
 *
 * <p>The messages of one order stay in the order in which they were written: a message is sent only after the one
 * before it with the same key was confirmed.
 */
public class OutboxRelay {

  private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
  private static final long LOCK = 4_207_001;
  private static final int BATCH = 500;
  /** Bytes. One message may have 1 MB, and all messages of a batch are in memory together. */
  private static final int LARGEST_BATCH = 10_000_000;
  private static final Duration PAUSE_AFTER_REFUSAL = Duration.ofSeconds(30);

  private final JdbcClient jdbc;
  private final TransactionTemplate transaction;
  private final KafkaOperations<String, String> kafka;
  /**
   * Keys whose next message the broker refused, and when to try again. It has no limit on purpose: one entry is a short
   * key, and the oldest messages always come first, so with a limit the good ones would wait behind the refused ones.
   */
  private final Map<String, Instant> heldBack = new ConcurrentHashMap<>();

  public OutboxRelay(JdbcClient jdbc, PlatformTransactionManager transactions,
                     KafkaOperations<String, String> kafka) {
    this.jdbc = jdbc;
    this.transaction = new TransactionTemplate(transactions);
    this.kafka = kafka;
  }

  private record Waiting(long id, String topic, String key, String payload) {}

  private record Batch(int found, int sent, boolean kafkaAnswers) {}

  /** Sends waiting messages in id order, marks each one sent after the broker confirms it. Returns how many. */
  public int sendWaiting() {
    int sent = 0;
    Batch batch;
    do {
      batch = transaction.execute(t -> sendBatch());
      sent += batch.sent();
    } while (batch.found() > 0 && batch.kafkaAnswers());
    return sent;
  }

  private Batch sendBatch() {
    // Held until this transaction ends. Another relay on the same database finds it taken and does nothing.
    boolean mine = jdbc.sql("select pg_try_advisory_xact_lock(?)").param(LOCK).query(Boolean.class).single();
    if (!mine) {
      return new Batch(0, 0, true);
    }
    heldBack.values().removeIf(until -> until.isBefore(Instant.now()));
    List<Waiting> waiting = jdbc.sql("""
            select id, topic, key, payload from (
              select *, sum(size) over (order by id) - size as size_before from (
                select id, topic, message_key as key, payload, octet_length(payload) as size from outbox
                where sent_at is null and message_key <> all (?)
                order by id limit ?) as next) as sized
            where size_before < ? order by id""")
        .params(heldBack.keySet().toArray(String[]::new), BATCH, LARGEST_BATCH)
        .query(Waiting.class).list();

    Map<String, Deque<Waiting>> perKey = new LinkedHashMap<>();
    waiting.forEach(m -> perKey.computeIfAbsent(m.key(), k -> new ArrayDeque<>()).add(m));
    List<Long> confirmed = new ArrayList<>();
    boolean kafkaAnswers = true;
    while (kafkaAnswers && !perKey.isEmpty()) {
      kafkaAnswers = sendTheFirstOfEachKey(perKey, confirmed);
    }
    if (!confirmed.isEmpty()) {
      jdbc.sql("update outbox set sent_at = now() where id = any (?)")
          .param(confirmed.toArray(Long[]::new)).update();
    }
    return new Batch(waiting.size(), confirmed.size(), kafkaAnswers);
  }

  /** False when Kafka cannot be reached. */
  private boolean sendTheFirstOfEachKey(Map<String, Deque<Waiting>> perKey, List<Long> confirmed) {
    Map<Waiting, CompletableFuture<?>> onTheWay = new LinkedHashMap<>();
    boolean kafkaAnswers = true;
    for (Deque<Waiting> queue : perKey.values()) {
      Waiting message = queue.peek();
      try {
        onTheWay.put(message, kafka.send(message.topic(), message.key(), message.payload()));
      } catch (RuntimeException e) {
        onTheWay.put(message, CompletableFuture.failedFuture(e));
        if (!isRefusal(e)) {
          break;      // each further send would wait just as long for a broker that is not there
        }
      }
    }
    kafka.flush();
    for (var entry : onTheWay.entrySet()) {
      Waiting message = entry.getKey();
      Deque<Waiting> queue = perKey.get(message.key());
      try {
        entry.getValue().get();
        confirmed.add(message.id());
        queue.remove();
        if (queue.isEmpty()) {
          perKey.remove(message.key());
        }
      } catch (ExecutionException e) {
        if (isRefusal(e)) {
          log.error("The broker refused message {} for {} ({}). It stays in the outbox, and so do later messages"
              + " of the same order", message.id(), message.topic(), message.key(), e.getCause());
          heldBack.put(message.key(), Instant.now().plus(PAUSE_AFTER_REFUSAL));
          perKey.remove(message.key());
        } else {
          if (kafkaAnswers) {
            log.error("Kafka cannot be reached, the messages wait in the outbox: {}", e.getCause().toString());
          }
          kafkaAnswers = false;
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return kafkaAnswers;
  }

  /** True when Kafka answered and will never take this message as it is. */
  private static boolean isRefusal(Throwable error) {
    for (Throwable e = error; e != null; e = e.getCause()) {
      if (e instanceof RetriableException) {
        return false;
      }
      if (e instanceof ApiException) {
        return true;
      }
    }
    return false;
  }
}
