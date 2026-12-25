package dev.owenlee.edisaga.gateway;

import dev.owenlee.edisaga.edi.RetailerProfile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/**
 * Looks for files in the inbox. The files of one retailer are read one after the other, oldest first, because a later
 * file may be about an order in an earlier one. Every retailer has rounds of its own, so none waits for another.
 *
 * <p>A file is first moved out of the inbox, then read, then moved to the archive. In the inbox the retailer could
 * replace it at any moment, and we would archive a file that nobody has read.
 */
@Component
class FileReceiver {

  private static final Logger log = LoggerFactory.getLogger(FileReceiver.class);

  /** Bytes. A file name may have 255, and we put numbers in front of it. */
  private static final int LONGEST_NAME = 200;

  private final Folders folders;
  private final FileIntake intake;
  private final FileTries tries;
  private final Duration quietTime;
  /** Files that we have complained about, so that the log is not filled with the same line. */
  private final Set<Waiting> complained = ConcurrentHashMap.newKeySet();
  /** Files that were read and could not be moved to the archive yet. */
  private final Map<Waiting, FileIntake.Receipt> read = new ConcurrentHashMap<>();
  /** Stops that are in the log already. Hardly ever more than a few, because most of them end this program. */
  private final Set<FileTries.Stopped> reported = ConcurrentHashMap.newKeySet();
  private final AtomicLong lastMoved = new AtomicLong();

  FileReceiver(Folders folders, FileIntake intake, FileTries tries,
               @Value("${edisaga.quiet-time}") Duration quietTime) {
    this.folders = folders;
    this.intake = intake;
    this.tries = tries;
    this.quietTime = quietTime;
  }

  private record Waiting(Path path, Instant changed) {

    String name() {
      return path.getFileName().toString();
    }
  }

  /** One round for one retailer: takes in every file that is ready. Returns how many. */
  int receiveFrom(RetailerProfile retailer) {
    List<Waiting> inbox = ready(folders.inbox(retailer), Comparator.comparing(Waiting::changed),
        path -> Files.isRegularFile(path) || Files.isDirectory(path));
    for (Waiting file : inbox) {
      if (isOrderFile(file)) {
        moveOutOfTheInbox(retailer, file);
      }
    }
    // Their names begin with the moment of the move, so what a crash has left behind comes first.
    List<Waiting> working = ready(folders.working(retailer), Comparator.comparing(Waiting::name),
        Files::isRegularFile);
    int received = working.isEmpty() ? 0 : read(retailer, working);
    forgetWhatIsGone(retailer, inbox, working);
    return received;
  }

  private int read(RetailerProfile retailer, List<Waiting> working) {
    int received = 0;
    try {
      Map<String, FileTries.Stopped> stopped = tries.stopped();
      for (Waiting file : inTurn(working, stopped)) {
        try {
          // Read before, when only the move failed? Then only the move is tried again.
          if (!read.containsKey(file)) {
            read.put(file, tries.read(file.name(), stopped.containsKey(file.name()),
                () -> intake.takeIn(retailer, file.path(), originalName(file))));
          }
          archive(retailer, file.path(), read.get(file));
          received++;
        } catch (DataAccessResourceFailureException | TransientDataAccessException | RecoverableDataAccessException
                 | TransactionException e) {
          throw e;
        } catch (Throwable e) {      // an Error too: whatever is wrong with this file, the next one may be fine
          complainOnce(file, "cannot be finished, it is tried again", e);
        }
      }
    } catch (DataAccessException | TransactionException e) {
      log.error("The files of {} wait because the database does not work: {}", retailer, e.toString());
    }
    return received;
  }

  /**
   * Without the files that have to wait, and with those that have waited at the end. So a file can overtake an earlier
   * one that is about the same order. The other way round one file could hold up all others.
   */
  private List<Waiting> inTurn(List<Waiting> working, Map<String, FileTries.Stopped> stopped) {
    List<Waiting> inTurn = new ArrayList<>();
    List<Waiting> last = new ArrayList<>();
    for (Waiting file : working) {
      FileTries.Stopped before = stopped.get(file.name());
      if (before == null || !before.mustWait()) {
        inTurn.add(file);
        continue;
      }
      if (reported.add(before)) {
        log.error("{} waits: the gateway has stopped {} times while it read this file, the next try is at {}. Somebody"
            + " should look at it", file.path(), before.tries(), before.nextTryAt());
      }
      if (!before.nextTryAt().isAfter(Instant.now())) {
        last.add(file);
      }
    }
    inTurn.addAll(last);
    return inTurn;
  }

  private void forgetWhatIsGone(RetailerProfile retailer, List<Waiting> inbox, List<Waiting> working) {
    Set<Waiting> there = new HashSet<>(inbox);
    there.addAll(working);
    Predicate<Waiting> gone = file -> !there.contains(file) && (
        file.path().startsWith(folders.inbox(retailer)) || file.path().startsWith(folders.working(retailer)));
    complained.removeIf(gone);
    read.keySet().removeIf(gone.or(file -> !Files.exists(file.path())));
  }

  /** Files that nobody has changed for a while. */
  private List<Waiting> ready(Path folder, Comparator<Waiting> order, Predicate<Path> kind) {
    Instant now = Instant.now();
    try (Stream<Path> files = Files.list(folder)) {
      return files.filter(kind).map(FileReceiver::withTime)
          // A time in the future comes from a wrong clock. Such a file is not being written either.
          .filter(f -> Duration.between(f.changed(), now).abs().compareTo(quietTime) >= 0)
          .sorted(order.thenComparing(Waiting::path))
          .toList();
    } catch (IOException | RuntimeException e) {
      log.error("The folder {} cannot be read: {}", folder, e.toString());
      return List.of();
    }
  }

  private static Waiting withTime(Path file) {
    if (Files.isDirectory(file)) {
      return new Waiting(file, Instant.EPOCH);      // its time says nothing: it changes with what is in it
    }
    try {
      return new Waiting(file, Files.getLastModifiedTime(file).toInstant());
    } catch (IOException e) {
      return new Waiting(file, Instant.now());      // gone or changing: not ready
    }
  }

  private boolean isOrderFile(Waiting file) {
    String name = file.name().toLowerCase(Locale.ROOT);
    boolean folder = Files.isDirectory(file.path());
    if (name.endsWith(".edi") && !folder) {
      return true;
    }
    boolean unfinished = name.endsWith(".tmp") || name.startsWith(".");
    if (!unfinished && complained.add(file)) {
      log.warn("{} is left alone because {}", file.path(),
          folder ? "it is a folder" : "its name does not end with .edi");
    }
    return false;
  }

  private void moveOutOfTheInbox(RetailerProfile retailer, Waiting file) {
    // The number only grows, also within one microsecond. The rest makes sure that no file is ever replaced.
    long number = lastMoved.accumulateAndGet(ChronoUnit.MICROS.between(Instant.EPOCH, Instant.now()),
        (last, now) -> Math.max(last + 1, now));
    String unique = "%016d_%s_".formatted(number, UUID.randomUUID().toString().substring(0, 8));
    try {
      Files.move(file.path(), folders.working(retailer).resolve(unique + shortened(file.name())),
          StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException | RuntimeException e) {
      complainOnce(file, "cannot be moved out of the inbox, it is tried again", e);
    }
  }

  private static String originalName(Waiting moved) {
    return moved.name().replaceFirst("^[^_]*_[^_]*_", "");
  }

  private void archive(RetailerProfile retailer, Path file, FileIntake.Receipt receipt) throws IOException {
    Path archived = folders.archive(retailer).resolve("%06d-%s".formatted(receipt.number(), receipt.fileName()));
    if (Files.exists(archived)) {
      archived = folders.again(retailer).resolve(
          "%06d-%d-%s".formatted(receipt.number(), receipt.timesReceived(), originalName(withTime(file))));
    }
    Files.move(file, archived, StandardCopyOption.ATOMIC_MOVE);
  }

  private void complainOnce(Waiting file, String what, Throwable e) {
    if (complained.add(file)) {
      log.error("{} {}", file.path(), what, e);
    }
  }

  /** Keeps the end, because of the .edi. The number in front of it makes the name unique. */
  private static String shortened(String name) {
    int start = 0;
    while (name.substring(start).getBytes(StandardCharsets.UTF_8).length > LONGEST_NAME) {
      start = name.offsetByCodePoints(start, 1);
    }
    return name.substring(start);
  }
}
