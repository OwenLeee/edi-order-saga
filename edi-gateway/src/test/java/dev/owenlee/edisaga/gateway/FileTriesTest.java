package dev.owenlee.edisaga.gateway;

import static dev.owenlee.edisaga.edi.RetailerProfile.NORTHLINE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.TransactionSystemException;

/** What happens to a file after the gateway has stopped while it read it. */
@ExtendWith(OutputCaptureExtension.class)
class FileTriesTest extends GatewayFixture {

  @Autowired FileTries tries;

  /** A file that was moved out of the inbox, and the gateway stopped so often while it read it. */
  private String stopped(String name, String po, int tries, Duration ago) throws Exception {
    String moved = "0000000000000001_aaaaaaaa_" + name;
    Path file = DATA.resolve("working/NORTHLINE").resolve(moved);
    Files.writeString(file, orders(NORTHLINE, po), StandardCharsets.ISO_8859_1);
    Files.setLastModifiedTime(file, FileTime.from(Instant.now().minusSeconds(3600)));
    jdbc.sql("insert into file_try values (?, ?, ?)")
        .params(moved, tries, Instant.now().minus(ago).atOffset(ZoneOffset.UTC)).update();
    return moved;
  }

  private List<String> readSoFar() {
    return jdbc.sql("select po_number from edi_message order by receipt_no").query(String.class).list();
  }

  @Test
  void afterOneStopItIsReadAtOnceAndInItsPlace() throws Exception {
    stopped("large.edi", "1", 1, Duration.ZERO);
    drop("NORTHLINE", "next.edi", orders(NORTHLINE, "2"));

    assertThat(receiveWaiting()).isEqualTo(2);

    assertThat(readSoFar()).containsExactly(po("1"), po("2"));
    assertThat(count("file_try")).isZero();
  }

  @Test
  void afterTwoStopsItWaitsAndTheNextGoesFirst(CapturedOutput output) throws Exception {
    String file = stopped("large.edi", "1", 2, Duration.ofSeconds(45));
    drop("NORTHLINE", "next.edi", orders(NORTHLINE, "2"));

    assertThat(receiveWaiting()).isEqualTo(1);
    assertThat(receiveWaiting()).isZero();

    assertThat(readSoFar()).containsExactly(po("2"));
    assertThat(namesIn("working", "NORTHLINE")).containsExactly(file);
    assertThat(output.getOut().lines().filter(l -> l.contains("ERROR") && l.contains(file))).singleElement()
        .asString().contains("2 times", "next try");

    jdbc.sql("update file_try set last_try_at = last_try_at - interval '17 seconds'").update();
    drop("NORTHLINE", "another.edi", orders(NORTHLINE, "3"));

    assertThat(receiveWaiting()).isEqualTo(2);
    assertThat(readSoFar()).as("files with less trouble still go first").containsExactly(po("2"), po("3"), po("1"));
    assertThat(count("file_try")).isZero();
  }

  @Test
  void thePausesGrowUntilOneHour() {
    assertThat(IntStream.rangeClosed(2, 10).mapToObj(FileTries::pauseAfter).map(Duration::toMinutes))
        .containsExactly(1L, 2L, 4L, 8L, 16L, 32L, 60L, 60L, 60L);
    assertThat(FileTries.pauseAfter(1000)).isEqualTo(Duration.ofHours(1));
  }

  @Test
  void anOrdinaryErrorIsNotAStop() throws Exception {
    Path unreadable = drop("NORTHLINE", "a.edi", orders(NORTHLINE, "1"));
    Files.setPosixFilePermissions(unreadable, PosixFilePermissions.fromString("-wx------"));

    assertThat(receiveWaiting()).isZero();

    assertThat(count("file_try")).isZero();
  }

  /** PostgreSQL is back a moment after a crash, so the row could be taken away. But the file may be the reason. */
  @Test
  void aTryThatTheDatabaseEndedIsRemembered() {
    for (RuntimeException gone : List.of(new DataAccessResourceFailureException("the connection was closed"),
        new TransactionSystemException("the rollback failed"))) {
      String file = gone.getClass().getSimpleName();

      assertThatThrownBy(() -> tries.read(file, false, () -> {
        throw gone;
      })).isSameAs(gone);

      assertThat(tries.stopped()).containsKey(file);
      assertThat(tries.stopped().get(file).tries()).isEqualTo(1);
    }
  }

  @Test
  void everyTryIsCountedBeforeItBegins() throws Exception {
    for (int stops = 1; stops <= 2; stops++) {
      stopsWhileReading("a.edi");
      assertThat(count("file_try where file = 'a.edi' and tries = " + stops)).isEqualTo(1);
    }
    assertThat(tries.stopped().get("a.edi").tries()).isEqualTo(2);
  }

  /** The row that a try leaves when nobody is there any more to take it away. */
  private void stopsWhileReading(String file) throws Exception {
    tries.read(file, false, () -> {
      jdbc.sql("create table if not exists left_over as select * from file_try where false").update();
      jdbc.sql("insert into left_over select * from file_try").update();
      return null;
    });
    jdbc.sql("insert into file_try select * from left_over").update();
    jdbc.sql("drop table left_over").update();
  }

  @Test
  void aFileThatIsReadAloneWaitsForTheOthersAndTheyForIt() throws Exception {
    var firstMayEnd = new CountDownLatch(1);
    var aloneMayEnd = new CountDownLatch(1);
    try (var threads = Executors.newFixedThreadPool(3)) {
      try {
        var firstBegan = new CountDownLatch(1);
        var aloneBegan = new CountDownLatch(1);
        Future<String> first = threads.submit(() -> tries.read("1", false, () -> pass(firstBegan, firstMayEnd)));
        firstBegan.await();
        Future<String> alone = threads.submit(() -> tries.read("2", true, () -> pass(aloneBegan, aloneMayEnd)));
        await().during(Duration.ofMillis(500)).atMost(SOON).until(() -> aloneBegan.getCount() == 1);

        firstMayEnd.countDown();
        aloneBegan.await();
        assertThat(first.get()).isEqualTo("read");
        Future<String> next = threads.submit(() -> tries.read("3", false, () -> "read"));
        await().during(Duration.ofMillis(500)).atMost(SOON).until(() -> !next.isDone());

        aloneMayEnd.countDown();
        assertThat(alone.get()).isEqualTo("read");
        assertThat(next.get()).isEqualTo("read");
      } finally {      // before the pool is closed, which waits for its threads
        firstMayEnd.countDown();
        aloneMayEnd.countDown();
      }
    }
  }

  private static String pass(CountDownLatch began, CountDownLatch mayEnd) {
    began.countDown();
    try {
      mayEnd.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return "read";
  }
}
