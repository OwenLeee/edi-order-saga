package dev.owenlee.edisaga.gateway;

import dev.owenlee.edisaga.edi.RetailerProfile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/**
 * Looks for files in the inbox. The files of one retailer are read one after the other, oldest first, because a later
 * file may be about an order in an earlier one. The retailers do not wait for each other.
 */
@Component
class FileReceiver {

  private static final Logger log = LoggerFactory.getLogger(FileReceiver.class);

  /** Bytes. A file name may have 255, and we put numbers in front of it. */
  private static final int LONGEST_NAME = 200;

  private final Folders folders;
  private final FileIntake intake;
  private final Duration quietTime;
  /** Files we could not read and have complained about, so that the log is not filled with the same line. */
  private final Set<Waiting> complained = ConcurrentHashMap.newKeySet();

  FileReceiver(Folders folders, FileIntake intake, @Value("${edisaga.quiet-time}") Duration quietTime) {
    this.folders = folders;
    this.intake = intake;
    this.quietTime = quietTime;
  }

  private record Waiting(Path path, Instant changed) {}

  /** Takes in every file that is ready. Returns how many. */
  int receiveWaiting() {
    try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      List<CompletableFuture<Integer>> perRetailer = Arrays.stream(RetailerProfile.values())
          .map(retailer -> CompletableFuture.supplyAsync(() -> receiveFrom(retailer), threads)).toList();
      return perRetailer.stream().mapToInt(CompletableFuture::join).sum();
    }
  }

  private int receiveFrom(RetailerProfile retailer) {
    int received = 0;
    for (Waiting file : ready(retailer)) {
      try {
        FileIntake.Receipt receipt = intake.takeIn(retailer, file.path());
        moveAway(retailer, file.path(), receipt);
        complained.remove(file);
        received++;
      } catch (DataAccessException | TransactionException e) {
        log.error("{} stays in the inbox because the database does not work: {}", file.path(), e.toString());
        break;
      } catch (IOException | RuntimeException e) {
        if (complained.add(file)) {
          log.error("{} cannot be taken in, it stays in the inbox and is tried again", file.path(), e);
        }
      }
    }
    return received;
  }

  private List<Waiting> ready(RetailerProfile retailer) {
    Instant now = Instant.now();
    try (Stream<Path> files = Files.list(folders.inbox(retailer))) {
      return files.filter(f -> f.getFileName().toString().endsWith(".edi")).filter(Files::isRegularFile)
          .map(FileReceiver::withTime)
          // A time in the future comes from a wrong clock. Such a file is not being written either.
          .filter(f -> Duration.between(f.changed(), now).abs().compareTo(quietTime) >= 0)
          .sorted(Comparator.comparing(Waiting::changed).thenComparing(Waiting::path))
          .toList();
    } catch (IOException | RuntimeException e) {
      log.error("The inbox of {} cannot be read: {}", retailer, e.toString());
      return List.of();
    }
  }

  private static Waiting withTime(Path file) {
    try {
      return new Waiting(file, Files.getLastModifiedTime(file).toInstant());
    } catch (IOException e) {
      return new Waiting(file, Instant.now());      // gone or changing: not ready
    }
  }

  private void moveAway(RetailerProfile retailer, Path file, FileIntake.Receipt receipt) throws IOException {
    Path archived = folders.archive(retailer).resolve(
        "%06d-%s".formatted(receipt.number(), shortened(receipt.fileName())));
    if (receipt.timesReceived() > 1 && Files.exists(archived)) {
      archived = folders.again(retailer).resolve(
          "%06d-%d-%s".formatted(receipt.number(), receipt.timesReceived(), shortened(file.getFileName().toString())));
    }
    Files.move(file, archived, StandardCopyOption.ATOMIC_MOVE);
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
