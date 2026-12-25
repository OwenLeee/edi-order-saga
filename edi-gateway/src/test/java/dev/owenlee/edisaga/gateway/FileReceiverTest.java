package dev.owenlee.edisaga.gateway;

import static dev.owenlee.edisaga.edi.RetailerProfile.NORTHLINE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.owenlee.edisaga.contracts.RawMessage;
import dev.owenlee.edisaga.edi.EdiOrder;
import dev.owenlee.edisaga.edi.EdiOrderLine;
import dev.owenlee.edisaga.edi.InterchangeReader;
import dev.owenlee.edisaga.edi.OrdersWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;

class FileReceiverTest extends GatewayFixture {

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

    assertThat(receiver.receiveWaiting()).isEqualTo(1);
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
    assertThat(receiver.receiveWaiting()).isZero();
  }

  @Test
  void onlyTheBrokenMessageIsRefused() throws Exception {
    drop("NORTHLINE", "a.edi", secondIsBroken());

    receiver.receiveWaiting();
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
    receiver.receiveWaiting();
    replies.writeWaiting();
    String answer = reply("NORTHLINE", "CONTRL");
    Files.delete(DATA.resolve("outbox/NORTHLINE").resolve(namesIn("outbox", "NORTHLINE").getFirst()));

    drop("NORTHLINE", "another-name.edi", text);
    receiver.receiveWaiting();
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
    receiver.receiveWaiting();
    replies.writeWaiting();
    String answer = reply("NORTHLINE", "CONTRL");
    Path archived = DATA.resolve("archive/NORTHLINE").resolve(namesIn("archive", "NORTHLINE").getFirst());
    Files.move(archived, DATA.resolve("inbox/NORTHLINE/a.edi"));

    receiver.receiveWaiting();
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

    assertThat(receiver.receiveWaiting()).isZero();
    assertThat(count("received_file")).isZero();

    drop("NORTHLINE", "a.edi", text, Instant.now());
    await().atMost(SOON).until(() -> receiver.receiveWaiting() == 1);
    assertThat(count("edi_message where status = 'ACCEPTED'")).isEqualTo(1);
    assertThat(namesIn("inbox", "NORTHLINE")).containsExactly("b.edi.tmp");
  }

  @Test
  void filesOfOneRetailerKeepTheirOrder() throws Exception {
    Instant start = Instant.now().minusSeconds(100);
    drop("NORTHLINE", "a.edi", orders(NORTHLINE, "third"), start.plusSeconds(20));
    drop("NORTHLINE", "b.edi", orders(NORTHLINE, "second"), start.plusSeconds(10));
    drop("NORTHLINE", "c.edi", orders(NORTHLINE, "first"), start);

    assertThat(receiver.receiveWaiting()).isEqualTo(3);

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

    assertThat(receiver.receiveWaiting()).isEqualTo(4);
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

    receiver.receiveWaiting();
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

    receiver.receiveWaiting();

    assertThat(namesIn("inbox", "NORTHLINE")).isEmpty();
    assertThat(count("received_file")).isEqualTo(2);
    assertThat(count("edi_message where po_number = '" + po("3") + "' and status = 'ACCEPTED'")).isEqualTo(1);
  }

  @Test
  void aFileWithAVeryLongNameIsArchivedToo() throws Exception {
    String name = "a".repeat(246) + ".edi";
    String text = orders(NORTHLINE, "1");
    drop("NORTHLINE", name, text);
    receiver.receiveWaiting();
    drop("NORTHLINE", name, text);
    receiver.receiveWaiting();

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

    receiver.receiveWaiting();
    await().atMost(Duration.ofSeconds(30))
        .until(() -> count("outbox where topic = 'edi.messages.raw' and message_key like '%" + run + "%' and sent_at is not null") == 3000);

    assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(30));
    assertThat(count("edi_message where status = 'ACCEPTED'")).isEqualTo(3000);
    assertThat(raw()).hasSize(3000);
  }

  @Test
  void anOversizedMessageIsRefusedAndTheRestGoesOn() throws Exception {
    EdiOrder huge = new EdiOrder(po("huge"), CANCEL_AT, IntStream.rangeClosed(1, 20_000)
        .mapToObj(line -> new EdiOrderLine(line, "HA-1001", 1, "PCE", 1)).toList());
    drop("NORTHLINE", "a.edi", OrdersWriter.write(NORTHLINE, "REF1", Instant.now(),
        List.of(order(NORTHLINE, "1"), huge, order(NORTHLINE, "3"))));

    receiver.receiveWaiting();
    replies.writeWaiting();

    assertThat(jdbc.sql("select status from edi_message order by position").query(String.class).list())
        .containsExactly("ACCEPTED", "REFUSED", "ACCEPTED");
    assertThat(jdbc.sql("select jsonb_array_length(errors) from edi_message where position = 2")
        .query(Integer.class).single()).as("the rest was not read, so nothing else is said about it").isEqualTo(1);
    assertThat(reply("NORTHLINE", "CONTRL")).contains("UCM+2+ORDERS:D:01B:UN+4+39'");
    await().atMost(SOON).until(() -> raw().size() == 2);
  }

  @Test
  void aReplyThatCannotBeWrittenIsTriedAgain() throws Exception {
    Path outbox = DATA.resolve("outbox/NORTHLINE");
    drop("NORTHLINE", "a.edi", orders(NORTHLINE, "1"));
    drop("ORCHARD", "a.edi", orders(dev.owenlee.edisaga.edi.RetailerProfile.ORCHARD, "1"));
    receiver.receiveWaiting();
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
}
