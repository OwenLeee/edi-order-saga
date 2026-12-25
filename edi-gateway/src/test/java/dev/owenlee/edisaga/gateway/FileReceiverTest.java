package dev.owenlee.edisaga.gateway;

import static dev.owenlee.edisaga.edi.RetailerProfile.NORTHLINE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.owenlee.edisaga.contracts.RawMessage;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.edi.EdiOrder;
import dev.owenlee.edisaga.edi.EdiOrderLine;
import dev.owenlee.edisaga.edi.InterchangeReader;
import dev.owenlee.edisaga.edi.OrdersWriter;
import dev.owenlee.edisaga.edi.RetailerProfile;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(OutputCaptureExtension.class)
class FileReceiverTest extends GatewayFixture {

  @Autowired PlatformTransactionManager transactions;

  /** Three orders, the second without its cancel date. */
  private String secondIsBroken() {
    String text = orders(NORTHLINE, "1", "2", "3");
    int second = text.indexOf("UNH+2+");
    int date = text.indexOf("DTM+61:", second);
    return (text.substring(0, date) + text.substring(text.indexOf('\n', date) + 1)).replace("UNT+11+2'", "UNT+10+2'");
  }

  @Test
  void aGoodFileIsTakenInOnce() throws Exception {
    drop("NORTHLINE", "a.edi", orders(NORTHLINE, "1", "2", "3"));

    assertThat(receiveWaiting()).isEqualTo(1);
    assertThat(replies.writeWaiting()).isEqualTo(1);

    assertThat(count("edi_message where status = 'ACCEPTED'")).isEqualTo(3);
    String receipt = "%06d".formatted(jdbc.sql("select receipt_no from received_file").query(Long.class).single());
    assertThat(jdbc.sql("select edi_message_id from edi_message order by 1").query(String.class).list())
        .containsExactly(receipt + "-0001", receipt + "-0002", receipt + "-0003");
    await().atMost(SOON).until(() -> raw().size() == 3);
    assertThat(raw()).extracting(ConsumerRecord::key).containsExactlyInAnyOrder(
        "NORTHLINE:" + po("1"), "NORTHLINE:" + po("2"), "NORTHLINE:" + po("3"));
    assertThat(raw()).allSatisfy(r -> {
      var message = codec.read(r.value(), RawMessage.class);
      assertThat(message.version()).isZero();
      assertThat(message.body().text()).contains(message.poNumber());
    });
    assertThat(namesIn("outbox", "NORTHLINE")).containsExactly("CONTRL-" + receipt + ".edi");
    assertThat(reply("NORTHLINE", "CONTRL")).contains("UCI+REF1+NORTHLINE:ZZ+HARBOR:ZZ+7'", "+HBC" + receipt + "'");
    assertThat(namesIn("inbox", "NORTHLINE")).isEmpty();
    assertThat(namesIn("archive", "NORTHLINE")).containsExactly(receipt + "-a.edi");
    assertThat(receiveWaiting()).isZero();
  }

  @Test
  void onlyTheBrokenMessageIsRefused() throws Exception {
    drop("NORTHLINE", "a.edi", secondIsBroken());

    receiveWaiting();
    replies.writeWaiting();

    assertThat(jdbc.sql("select status from edi_message order by position").query(String.class).list())
        .containsExactly("ACCEPTED", "REFUSED", "ACCEPTED");
    assertThat(jdbc.sql("select errors -> 0 ->> 'code' from edi_message where position = 2")
        .query(String.class).single()).isEqualTo("13");
    await().atMost(SOON).until(() -> raw().size() == 2);
    assertThat(raw()).extracting(ConsumerRecord::key)
        .containsExactlyInAnyOrder("NORTHLINE:" + po("1"), "NORTHLINE:" + po("3"));
    assertThat(reply("NORTHLINE", "CONTRL")).contains(
        "UCM+1+ORDERS:D:01B:UN+7'\nUCM+2+ORDERS:D:01B:UN+4'\nUCS+3+13'\nUCM+3+ORDERS:D:01B:UN+7'\n");
  }

  @Test
  void theSameFileAgainOnlyRepeatsTheReplies() throws Exception {
    String text = orders(NORTHLINE, "1", "2");
    drop("NORTHLINE", "a.edi", text);
    receiveWaiting();
    replies.writeWaiting();
    String answer = reply("NORTHLINE", "CONTRL");
    Files.delete(DATA.resolve("outbox/NORTHLINE").resolve(namesIn("outbox", "NORTHLINE").getFirst()));

    drop("NORTHLINE", "another-name.edi", text);
    receiveWaiting();
    replies.writeWaiting();

    assertThat(count("received_file")).isEqualTo(1);
    assertThat(count("received_file where times_received = 2")).isEqualTo(1);
    assertThat(count("edi_message")).isEqualTo(2);
    assertThat(count("outbox where topic = 'edi.messages.raw' and message_key like '%" + run + "%'")).isEqualTo(2);
    assertThat(reply("NORTHLINE", "CONTRL")).isEqualTo(answer);
    assertThat(namesIn("inbox", "NORTHLINE")).isEmpty();
    assertThat(namesIn("archive", "NORTHLINE")).hasSize(1);
    assertThat(namesIn("archive", "NORTHLINE", "again")).hasSize(1).first().asString().endsWith("another-name.edi");
  }

  @Test
  void aCrashBeforeTheMoveChangesNothing() throws Exception {
    String text = orders(NORTHLINE, "1", "2");
    drop("NORTHLINE", "a.edi", text);
    receiveWaiting();
    replies.writeWaiting();
    String answer = reply("NORTHLINE", "CONTRL");
    Path archived = DATA.resolve("archive/NORTHLINE").resolve(namesIn("archive", "NORTHLINE").getFirst());
    Files.move(archived, DATA.resolve("inbox/NORTHLINE/a.edi"));

    receiveWaiting();
    replies.writeWaiting();

    assertThat(count("received_file where times_received = 2")).isEqualTo(1);
    assertThat(count("edi_message")).isEqualTo(2);
    assertThat(count("outbox where topic = 'edi.messages.raw' and message_key like '%" + run + "%'")).isEqualTo(2);
    assertThat(reply("NORTHLINE", "CONTRL")).isEqualTo(answer);
    assertThat(namesIn("inbox", "NORTHLINE")).isEmpty();
    // The archive is what reconcile counts, so the file must end up where it would have been without the crash.
    assertThat(archived).exists();
  }

  @Test
  void aFileStillBeingWrittenIsLeftAlone() throws Exception {
    String text = orders(NORTHLINE, "1");
    drop("NORTHLINE", "a.edi", text.substring(0, 100), Instant.now());
    drop("NORTHLINE", "b.edi.tmp", text);

    assertThat(receiveWaiting()).isZero();
    assertThat(count("received_file")).isZero();

    drop("NORTHLINE", "a.edi", text, Instant.now());
    await().atMost(SOON).until(() -> receiveWaiting() == 1);
    assertThat(count("edi_message where status = 'ACCEPTED'")).isEqualTo(1);
    assertThat(namesIn("inbox", "NORTHLINE")).containsExactly("b.edi.tmp");
  }

  @Test
  void filesOfOneRetailerKeepTheirOrder() throws Exception {
    Instant start = Instant.now().minusSeconds(100);
    drop("NORTHLINE", "a.edi", orders(NORTHLINE, "third"), start.plusSeconds(20));
    drop("NORTHLINE", "b.edi", orders(NORTHLINE, "second"), start.plusSeconds(10));
    drop("NORTHLINE", "c.edi", orders(NORTHLINE, "first"), start);

    assertThat(receiveWaiting()).isEqualTo(3);

    assertThat(jdbc.sql("select file_name from received_file order by receipt_no").query(String.class).list())
        .containsExactly("c.edi", "b.edi", "a.edi");
  }

  @Test
  void anUnreadableFileIsRefusedAndTheNextIsRead() throws Exception {
    Instant start = Instant.now().minusSeconds(100);
    String good = orders(NORTHLINE, "1");
    drop("NORTHLINE", "1-empty.edi", "", start);
    drop("NORTHLINE", "2-text.edi", "hello", start.plusSeconds(1));
    drop("NORTHLINE", "3-cut.edi", orders(NORTHLINE, "8", "9").substring(0, 400), start.plusSeconds(2));
    drop("NORTHLINE", "4-good.edi", good, start.plusSeconds(3));

    assertThat(receiveWaiting()).isEqualTo(4);
    replies.writeWaiting();

    assertThat(jdbc.sql("select status from received_file order by receipt_no").query(String.class).list())
        .containsExactly("REFUSED", "REFUSED", "REFUSED", "TAKEN_IN");
    assertThat(jdbc.sql("select control_reference from received_file order by receipt_no").query(String.class).list())
        .containsExactly("UNREADABLE", "UNREADABLE", "REF1", "REF1");
    assertThat(count("received_file where error_code = '18' and error_text <> ''")).isEqualTo(3);
    assertThat(count("edi_message")).as("nothing of the cut-off file is taken in").isEqualTo(1);
    assertThat(count("outbox where topic = 'edi.messages.raw' and message_key like '%" + run + "%'")).isEqualTo(1);
    assertThat(namesIn("outbox", "NORTHLINE")).hasSize(4);
    for (String name : namesIn("outbox", "NORTHLINE").subList(0, 2)) {
      assertThat(Files.readString(DATA.resolve("outbox/NORTHLINE").resolve(name)))
          .contains("UCI+UNREADABLE+NORTHLINE:ZZ+HARBOR:ZZ+4+18'");
    }
    assertThat(namesIn("inbox", "NORTHLINE")).isEmpty();
  }

  @Test
  void aFileFromAnotherRetailerIsRefused() throws Exception {
    drop("BAYSIDE", "a.edi", orders(NORTHLINE, "1"));

    receiveWaiting();
    replies.writeWaiting();

    assertThat(count("received_file where status = 'REFUSED' and error_code = '23'")).isEqualTo(1);
    assertThat(count("edi_message")).isZero();
    assertThat(reply("BAYSIDE", "CONTRL")).contains("UNB+UNOC:3+HARBOR:ZZ+BAYSIDE:ZZ+",
        "UCI+REF1+BAYSIDE:ZZ+HARBOR:ZZ+4+23'");
  }

  @Test
  void signsThatADatabaseCannotStoreDoNotBlockTheFolder() throws Exception {
    drop("NORTHLINE", "a.edi", orders(NORTHLINE, "1", "2").replaceAll("(UNH|UNT\\+11)\\+2", "$1+2\u0000")
        .replaceFirst("QTY\\+21:2:PCE", "QTY+21:2:P\u0000E"));
    drop("NORTHLINE", "b.edi", orders(NORTHLINE, "3"));

    receiveWaiting();

    assertThat(namesIn("inbox", "NORTHLINE")).isEmpty();
    assertThat(count("received_file")).isEqualTo(2);
    assertThat(count("edi_message where po_number = '" + po("3") + "' and status = 'ACCEPTED'")).isEqualTo(1);
  }

  @Test
  void aFileWithAVeryLongNameIsArchivedToo() throws Exception {
    String name = "a".repeat(246) + ".edi";
    String text = orders(NORTHLINE, "1");
    drop("NORTHLINE", name, text);
    receiveWaiting();
    drop("NORTHLINE", name, text);
    receiveWaiting();

    assertThat(namesIn("inbox", "NORTHLINE")).isEmpty();
    assertThat(count("received_file where times_received = 2")).isEqualTo(1);
    assertThat(namesIn("archive", "NORTHLINE")).hasSize(1).first().asString().endsWith("a.edi");
    assertThat(namesIn("archive", "NORTHLINE", "again")).hasSize(1).first().asString().endsWith("a.edi");
  }

  @Test
  void threeThousandOrdersInOneFile() throws Exception {
    drop("NORTHLINE", "a.edi", orders(NORTHLINE,
        IntStream.range(0, 3000).mapToObj(String::valueOf).toArray(String[]::new)));
    Instant start = Instant.now();

    receiveWaiting();
    await().atMost(Duration.ofSeconds(90))
        .until(() -> count("outbox where topic = 'edi.messages.raw' and message_key like '%" + run + "%' and sent_at is not null") == 3000);

    assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(90));
    assertThat(count("edi_message where status = 'ACCEPTED'")).isEqualTo(3000);
    assertThat(raw()).hasSize(3000);
  }

  @Test
  void anOversizedMessageIsRefusedAndTheRestGoesOn() throws Exception {
    EdiOrder huge = new EdiOrder(po("huge"), CANCEL_AT, IntStream.rangeClosed(1, 20_000)
        .mapToObj(line -> new EdiOrderLine(line, "HA-1001", 1, "PCE", 1)).toList());
    drop("NORTHLINE", "a.edi", OrdersWriter.write(NORTHLINE, "REF1", Instant.now(),
        List.of(order(NORTHLINE, "1"), huge, order(NORTHLINE, "3"))));

    receiveWaiting();
    replies.writeWaiting();

    assertThat(jdbc.sql("select status from edi_message order by position").query(String.class).list())
        .containsExactly("ACCEPTED", "REFUSED", "ACCEPTED");
    assertThat(jdbc.sql("select jsonb_array_length(errors) from edi_message where position = 2")
        .query(Integer.class).single()).as("the rest was not read, so nothing else is said about it").isEqualTo(1);
    assertThat(reply("NORTHLINE", "CONTRL")).contains("UCM+2+ORDERS:D:01B:UN+4+18'");
    await().atMost(SOON).until(() -> raw().size() == 2);
  }

  /** Order lines with nothing in them, three mistakes in each. */
  private String emptyLines(int message, int lines) {
    return "UNH+%d+ORDERS:D:01B:UN'BGM+220+%s+9'%sUNT+%d+%d'".formatted(message, po("" + message),
        "LIN'".repeat(lines), lines + 3, message);
  }

  @Test
  void onlyTheFirstThousandMistakesOfAMessageAreNamed() throws Exception {
    drop("NORTHLINE", "a.edi",
        "UNB+UNOC:3+NORTHLINE:ZZ+HARBOR:ZZ+261225:1020+REF1'" + emptyLines(1, 98_000) + "UNZ+1+REF1'");

    receiveWaiting();

    assertThat(count("edi_message where status = 'REFUSED'")).isEqualTo(1);
    assertThat(jdbc.sql("select jsonb_array_length(errors) from edi_message").query(Integer.class).single())
        .isEqualTo(1000);
  }

  @Test
  void aFileWithTooManyMistakesIsRefusedAsAWhole() throws Exception {
    drop("NORTHLINE", "a.edi", "UNB+UNOC:3+NORTHLINE:ZZ+HARBOR:ZZ+261225:1020+REF1'"
        + IntStream.rangeClosed(1, 201).mapToObj(i -> emptyLines(i, 400)).collect(Collectors.joining())
        + "UNZ+201+REF1'");

    receiveWaiting();
    replies.writeWaiting();

    assertThat(count("received_file where status = 'REFUSED'")).isEqualTo(1);
    assertThat(count("edi_message")).isZero();
    assertThat(reply("NORTHLINE", "CONTRL")).contains("UCI+REF1+NORTHLINE:ZZ+HARBOR:ZZ+4+18'");
  }

  @Test
  void aFileThatIsTooLargeIsRefusedAsAWhole() throws Exception {
    drop("NORTHLINE", "a.edi", orders(NORTHLINE, "1") + "\n".repeat(25_000_000));

    receiveWaiting();
    replies.writeWaiting();

    assertThat(count("received_file where status = 'REFUSED' and error_text like '%25 MB%'")).isEqualTo(1);
    assertThat(reply("NORTHLINE", "CONTRL")).contains("+4+18'");
  }

  @Test
  void aReplyThatCannotBeWrittenIsTriedAgain() throws Exception {
    Path outbox = DATA.resolve("outbox/NORTHLINE");
    drop("NORTHLINE", "a.edi", orders(NORTHLINE, "1"));
    drop("ORCHARD", "a.edi", orders(RetailerProfile.ORCHARD, "1"));
    receiveWaiting();
    Files.setPosixFilePermissions(outbox, PosixFilePermissions.fromString("r-xr-xr-x"));
    try {
      assertThat(replies.writeWaiting()).as("the other retailer still gets its answer").isEqualTo(1);
      assertThat(count("reply_file where written_at is null and retailer = 'NORTHLINE'")).isEqualTo(1);
    } finally {
      Files.setPosixFilePermissions(outbox, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    assertThat(replies.writeWaiting()).isEqualTo(1);

    assertThat(count("reply_file where written_at is null")).isZero();
    InterchangeReader.read(reply("NORTHLINE", "CONTRL"), m -> assertThat(m.type()).startsWith("CONTRL"));
    assertThat(namesIn("outbox", "NORTHLINE")).hasSize(1);
  }

  @Test
  void manyLargeAnswersThatWaitDoNotFillTheMemory() throws Exception {
    Path outbox = DATA.resolve("outbox/NORTHLINE");
    drop("NORTHLINE", "a.edi", orders(NORTHLINE, "1"));
    drop("ORCHARD", "a.edi", orders(RetailerProfile.ORCHARD, "1"));
    Files.setPosixFilePermissions(outbox, PosixFilePermissions.fromString("r-xr-xr-x"));
    try {
      receiveWaiting();
      // 400 MB, more than the whole heap, and all of it before the answer for the other retailer
      jdbc.sql("""
          insert into reply_file (retailer, file_name, kind, receipt_no, content)
          select 'NORTHLINE', 'LARGE-' || i, 'CONTRL', receipt_no, repeat('x', 4000000)
          from received_file, generate_series(1, 100) i where retailer = 'NORTHLINE'""").update();
      jdbc.sql("update reply_file set id = default where retailer = 'ORCHARD'").update();

      assertThat(replies.writeWaiting()).as("the other retailer gets its answer").isEqualTo(1);
    } finally {
      Files.setPosixFilePermissions(outbox, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    assertThat(replies.writeWaiting()).isEqualTo(101);
    assertThat(Files.size(outbox.resolve("LARGE-100"))).isEqualTo(4_000_000);
  }

  private static String sha256(Path file) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
  }

  /** Runs {@code meanwhile} when the gateway has looked at this file but has not read its messages yet. */
  private int receiveAnd(String text, Action meanwhile) throws Exception {
    try (var threads = Executors.newSingleThreadExecutor()) {
      // A row with the same retailer and hash, not committed: the gateway must wait until we take it back.
      Future<Integer> received = new TransactionTemplate(transactions).execute(t -> {
        t.setRollbackOnly();
        jdbc.sql("""
                insert into received_file (retailer, file_name, sha256, control_reference, status, message_count)
                values ('NORTHLINE', 'x', encode(sha256(?), 'hex'), 'x', 'TAKEN_IN', 0)""")
            .param(text.getBytes(StandardCharsets.ISO_8859_1)).update();
        Future<Integer> running = threads.submit(this::receiveWaiting);
        await().atMost(SOON).until(() -> count("pg_locks where not granted") > 0);
        try {
          meanwhile.run();
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
        return running;
      });
      return received.get();
    }
  }

  private interface Action {
    void run() throws IOException;
  }

  @Test
  void aFileReplacedUnderTheSameNameIsAnotherFile() throws Exception {
    String first = orders(NORTHLINE, "1");
    drop("NORTHLINE", "orders.edi", first);

    int received = receiveAnd(first, () -> drop("NORTHLINE", "orders.edi", orders(NORTHLINE, "2")));
    received += receiveWaiting();

    assertThat(received).isEqualTo(2);
    assertThat(jdbc.sql("select po_number from edi_message order by 1").query(String.class).list())
        .containsExactly(po("1"), po("2"));
    assertThat(jdbc.sql("select distinct file_name from received_file").query(String.class).list())
        .as("the name that the retailer used").containsExactly("orders.edi");
    assertThat(namesIn("archive", "NORTHLINE")).hasSize(2).allSatisfy(name ->
        assertThat(sha256(DATA.resolve("archive/NORTHLINE").resolve(name))).as("%s is what was read", name)
            .isEqualTo(jdbc.sql("select sha256 from received_file where receipt_no = ?")
                .param(Long.parseLong(name.substring(0, 6))).query(String.class).single()));
  }

  @Test
  void aFileThatGrowsWhileItIsReadIsReadAgain() throws Exception {
    String text = orders(NORTHLINE, "1", "2");
    String more = text.replace("REF1", "REF2");
    drop("NORTHLINE", "a.edi", text);

    int received = receiveAnd(text, () -> {
      Path moved = DATA.resolve("working/NORTHLINE").resolve(namesIn("working", "NORTHLINE").getFirst());
      Files.writeString(moved, more + "\n", StandardCharsets.ISO_8859_1);
      Files.setLastModifiedTime(moved, FileTime.from(Instant.now().minusSeconds(5)));
    });

    assertThat(received).isZero();
    assertThat(count("received_file")).as("nothing of the first try is left").isZero();
    assertThat(receiveWaiting()).isEqualTo(1);
    assertThat(jdbc.sql("select control_reference from received_file").query(String.class).single())
        .isEqualTo("REF2");
  }

  @Test
  void afterACrashFilesThatWereMovedAreDoneFirst() throws Exception {
    String moved = orders(NORTHLINE, "first");
    drop("NORTHLINE", "orders.edi", moved);
    drop("NORTHLINE", "blocked.edi", orders(NORTHLINE, "x"), Instant.now().minusSeconds(100));
    Path archive = DATA.resolve("archive/NORTHLINE");
    Files.setPosixFilePermissions(archive, PosixFilePermissions.fromString("r-xr-xr-x"));
    try {
      assertThat(receiveWaiting()).as("neither can be archived").isZero();
    } finally {
      Files.setPosixFilePermissions(archive, PosixFilePermissions.fromString("rwxr-xr-x"));
    }
    assertThat(namesIn("inbox", "NORTHLINE")).isEmpty();
    assertThat(namesIn("working", "NORTHLINE")).hasSize(2);
    drop("NORTHLINE", "orders.edi", orders(NORTHLINE, "second"), Instant.now().minusSeconds(1000));

    assertThat(receiveWaiting()).isEqualTo(3);

    assertThat(jdbc.sql("select po_number from edi_message order by receipt_no").query(String.class).list())
        .containsExactly(po("x"), po("first"), po("second"));
    assertThat(namesIn("working", "NORTHLINE")).isEmpty();
    assertThat(namesIn("archive", "NORTHLINE")).hasSize(3);
  }

  @Test
  void whenOnlyTheArchiveIsLockedTheFileIsNotReadAgain(CapturedOutput output) throws Exception {
    drop("NORTHLINE", "a.edi", orders(NORTHLINE, "1"));
    Path archive = DATA.resolve("archive/NORTHLINE");
    Files.setPosixFilePermissions(archive, PosixFilePermissions.fromString("r-xr-xr-x"));
    try {
      assertThat(receiveWaiting()).isZero();
      assertThat(replies.writeWaiting()).isEqualTo(1);
      assertThat(receiveWaiting()).isZero();
      assertThat(receiveWaiting()).isZero();
    } finally {
      Files.setPosixFilePermissions(archive, PosixFilePermissions.fromString("rwxr-xr-x"));
    }
    assertThat(replies.writeWaiting()).as("the retailer gets its answer once").isZero();
    assertThat(receiveWaiting()).isEqualTo(1);

    assertThat(count("received_file where times_received = 1")).isEqualTo(1);
    assertThat(namesIn("archive", "NORTHLINE")).hasSize(1);
    assertThat(namesIn("archive", "NORTHLINE", "again")).isEmpty();
    assertThat(output.getOut().lines().filter(l -> l.contains("ERROR") && l.contains("a.edi"))).hasSize(1);
  }

  @Test
  void aFileThatCannotBeFinishedDoesNotStopTheNext(CapturedOutput output) throws Exception {
    Path unreadable = drop("NORTHLINE", "1-locked.edi", orders(NORTHLINE, "1"), Instant.now().minusSeconds(100));
    Files.setPosixFilePermissions(unreadable, PosixFilePermissions.fromString("-wx------"));
    drop("NORTHLINE", "2-good.edi", orders(NORTHLINE, "2"));

    assertThat(receiveWaiting()).isEqualTo(1);
    assertThat(receiveWaiting()).isZero();

    assertThat(count("edi_message where po_number = '" + po("2") + "'")).isEqualTo(1);
    assertThat(output.getOut().lines().filter(l -> l.contains("ERROR") && l.contains("1-locked.edi"))).hasSize(1);
  }

  @Test
  void theEndOfTheNameMayBeWrittenInCapitals(CapturedOutput output) throws Exception {
    drop("NORTHLINE", "A.EDI", orders(NORTHLINE, "1"));
    drop("NORTHLINE", "b.Edi", orders(NORTHLINE, "2"));
    drop("NORTHLINE", "orders.txt", orders(NORTHLINE, "3"));
    drop("NORTHLINE", "c.edi.tmp", orders(NORTHLINE, "4"));
    drop("NORTHLINE", ".hidden", "x");

    assertThat(receiveWaiting()).isEqualTo(2);
    receiveWaiting();

    assertThat(namesIn("inbox", "NORTHLINE")).containsExactly(".hidden", "c.edi.tmp", "orders.txt");
    assertThat(output.getOut().lines().filter(l -> l.contains("orders.txt"))).hasSize(1);
    assertThat(output.getOut()).doesNotContain("c.edi.tmp", ".hidden");
  }

  @Test
  void aFolderInTheInboxIsNamedOnce(CapturedOutput output) throws Exception {
    Path inbox = DATA.resolve("inbox/NORTHLINE");
    Files.createDirectories(inbox.resolve("folder.edi"));
    Files.createDirectories(inbox.resolve(".hidden-folder"));
    try {
      receiveWaiting();
      Files.createFile(inbox.resolve("folder.edi/x"));      // this changes the time of the folder
      receiveWaiting();
    } finally {
      Files.deleteIfExists(inbox.resolve("folder.edi/x"));
      Files.delete(inbox.resolve("folder.edi"));
      Files.delete(inbox.resolve(".hidden-folder"));
    }

    assertThat(output.getOut().lines().filter(l -> l.contains("WARN") && l.contains("folder.edi"))).hasSize(1);
    assertThat(output.getOut()).doesNotContain(".hidden-folder");
  }

  @Test
  void aNewlineCanEndASegment() throws Exception {
    drop("NORTHLINE", "a.edi", orders(NORTHLINE, "1").replace("'\n", "\n"));

    receiveWaiting();

    assertThat(count("edi_message where status = 'ACCEPTED'")).isEqualTo(1);
    await().atMost(SOON).until(() -> onTopic(Topics.ORDERS_INBOUND).size() == 1);
  }

  @Test
  void whatWeCouldNotReadAgainIsRefused(CapturedOutput output) throws Exception {
    // A newline between the elements. We write one after each segment, and there it would be one element too many.
    drop("NORTHLINE", "a.edi", orders(NORTHLINE, "1").replace("'\n", "'").replace('+', '\n'));

    receiveWaiting();
    replies.writeWaiting();

    assertThat(count("edi_message where status = 'REFUSED'")).isEqualTo(1);
    assertThat(reply("NORTHLINE", "CONTRL")).contains("UCM+1+ORDERS:D:01B:UN+4+18'");
    assertThat(count("outbox where topic = 'edi.messages.raw' and message_key like '%" + run + "%'")).isZero();
    assertThat(output.getOut()).contains("ERROR").contains("our mistake");
  }

  @Test
  void aRetailerNeverReadsHalfAnAnswer() throws Exception {
    drop("NORTHLINE", "a.edi", orders(NORTHLINE, "1"));
    receiveWaiting();
    replies.writeWaiting();
    String before = reply("NORTHLINE", "CONTRL");
    Path answer = DATA.resolve("outbox/NORTHLINE").resolve(namesIn("outbox", "NORTHLINE").getFirst());

    try (InputStream retailer = Files.newInputStream(answer)) {
      String read = new String(retailer.readNBytes(10), StandardCharsets.ISO_8859_1);
      jdbc.sql("update reply_file set content = 'another answer', written_at = null").update();
      assertThat(replies.writeWaiting()).isEqualTo(1);
      read += new String(retailer.readAllBytes(), StandardCharsets.ISO_8859_1);

      assertThat(read).as("who has begun to read an answer reads it to its end").isEqualTo(before);
    }
    assertThat(Files.readString(answer)).isEqualTo("another answer");
  }
}
