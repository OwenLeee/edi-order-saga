package dev.owenlee.edisaga.gateway;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/**
 * Remembers which files were being read when the program stopped, or when the database went away. One of them may be
 * the reason, and without this it would stop the gateway again after every start, for all retailers.
 *
 * <p>We cannot know which one it is, or whether it was a file at all. So a file is never refused for this. It is read
 * alone, and from the second stop on after pauses that grow. When the real reason is gone, it goes through.
 */
@Component
class FileTries {

  private static final Duration LONGEST_WAIT = Duration.ofMinutes(10);
  /** Bytes. Three files of almost 25 MB at once can fill the memory, so only one file above this size is read at a time. */
  static final long LARGE = 5_000_000;

  private final JdbcClient jdbc;
  private final Turn large;
  private final Turn alone;
  private final Turn nextToOthers;

  @Autowired
  FileTries(JdbcClient jdbc) {
    this(jdbc, LONGEST_WAIT);
  }

  FileTries(JdbcClient jdbc, Duration longestWait) {
    this.jdbc = jdbc;
    // Fair, so that a file that must be read alone gets its turn.
    var files = new ReentrantReadWriteLock(true);
    large = new Turn(new ReentrantLock(true), longestWait);
    alone = new Turn(files.writeLock(), longestWait);
    nextToOthers = new Turn(files.readLock(), longestWait);
  }

  /** @param tries how often the program or the database has stopped while this file was read */
  record Stopped(String file, int tries, Instant lastTryAt) {

    /** From the third try on it is no longer read at once. */
    boolean mustWait() {
      return tries >= 2;
    }

    /** Counted from the start of the last try, because nobody could write down when it stopped. */
    Instant nextTryAt() {
      return lastTryAt.plus(pauseAfter(tries));
    }
  }

  interface Reading<T> {
    T read() throws IOException;
  }

  /** 1 minute after the second stop, then 2, 4 and so on, at most 60. */
  static Duration pauseAfter(int stops) {
    return Duration.ofMinutes(Math.min(60, 1L << Math.min(stops - 2, 6)));
  }

  /** By file name. The files that are being read at this moment are in it too. */
  Map<String, Stopped> stopped() {
    return jdbc.sql("select file, tries, last_try_at from file_try")
        .query((row, i) -> new Stopped(row.getString("file"), row.getInt("tries"),
            row.getObject("last_try_at", OffsetDateTime.class).toInstant()))
        .list().stream().collect(Collectors.toMap(Stopped::file, Function.identity()));
  }

  /**
   * Reads a file. The try is saved before it begins and forgotten when it ends, also when it ends with an ordinary
   * error. It stays when the program stops, and when the database went away: PostgreSQL is back a moment after a crash.
   *
   * <p>A large file waits while another large one is being read. While a file waits for its turn it has no try yet,
   * because it is not being read if the program stops then.
   *
   * @param bytes how large the file is
   * @param onItsOwn while no other file is being read
   */
  <T> T read(String file, long bytes, boolean onItsOwn, Reading<T> reading) throws IOException {
    // Always in this order, so that two files never wait for each other.
    if (bytes > LARGE) {
      return large.take(() -> readInTurn(file, onItsOwn, reading));
    }
    return readInTurn(file, onItsOwn, reading);
  }

  private <T> T readInTurn(String file, boolean onItsOwn, Reading<T> reading) throws IOException {
    return (onItsOwn ? alone : nextToOthers).take(() -> readAndRemember(file, reading));
  }

  private <T> T readAndRemember(String file, Reading<T> reading) throws IOException {
    jdbc.sql("""
            insert into file_try (file, tries, last_try_at) values (?, 1, ?)
            on conflict (file) do update set tries = file_try.tries + 1, last_try_at = excluded.last_try_at""")
        .params(file, Instant.now().atOffset(ZoneOffset.UTC)).update();
    T result;
    try {
      result = reading.read();
    } catch (Throwable e) {
      if (!databaseDoesNotWork(e)) {
        forget(file);
      }
      throw e;
    }
    forget(file);
    return result;
  }

  private void forget(String file) {
    jdbc.sql("delete from file_try where file = ?").param(file).update();
  }

  /** Then the file has to wait, and it may even be the reason. Every other error is about this file only. */
  static boolean databaseDoesNotWork(Throwable e) {
    return e instanceof DataAccessResourceFailureException || e instanceof TransientDataAccessException
        || e instanceof RecoverableDataAccessException || e instanceof TransactionException;
  }

  /**
   * A lock that nobody waits for for ever. A file that never ends must not hold up the others, so after one long wait
   * they go on without the lock, and those that come later do not wait at all, until one of them gets it again.
   */
  private static final class Turn {

    private final Lock lock;
    private final Duration longestWait;
    private volatile boolean waitedInVain;

    Turn(Lock lock, Duration longestWait) {
      this.lock = lock;
      this.longestWait = longestWait;
    }

    <T> T take(Reading<T> reading) throws IOException {
      boolean locked = lockFor(waitedInVain ? Duration.ZERO : longestWait);
      waitedInVain = !locked;
      try {
        return reading.read();
      } finally {
        if (locked) {
          lock.unlock();
        }
      }
    }

    private boolean lockFor(Duration wait) {
      try {
        return lock.tryLock(wait.toMillis(), TimeUnit.MILLISECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("the gateway is stopping", e);
      }
    }
  }
}
