package dev.owenlee.edisaga.gateway;

import static dev.owenlee.edisaga.edi.RetailerProfile.BAYSIDE;
import static dev.owenlee.edisaga.edi.RetailerProfile.NORTHLINE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.OrderLine;
import dev.owenlee.edisaga.contracts.OrderOutcome;
import dev.owenlee.edisaga.contracts.OrderReceived;
import dev.owenlee.edisaga.contracts.OutcomeStatus;
import dev.owenlee.edisaga.contracts.RawMessage;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.edi.EdiOrder;
import dev.owenlee.edisaga.edi.EdiOrderLine;
import dev.owenlee.edisaga.edi.OrdersWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.kafka.core.KafkaTemplate;

@ExtendWith(OutputCaptureExtension.class)
class TranslationTest extends GatewayFixture {

  @Autowired OrderTranslator translator;
  @Autowired OverdueWatch watch;
  @Autowired KafkaTemplate<String, String> kafka;
  @Value("${local.server.port}") int port;

  private List<Envelope<OrderReceived>> translated() {
    return onTopic(Topics.ORDERS_INBOUND).stream().map(r -> codec.read(r.value(), OrderReceived.class)).toList();
  }

  /** Takes a file with these orders in and returns the ids of its messages. */
  private List<String> takeIn(String... numbers) throws Exception {
    drop("NORTHLINE", "a.edi", orders(NORTHLINE, numbers));
    receiveWaiting();
    replies.writeWaiting();
    return jdbc.sql("select edi_message_id from edi_message order by position").query(String.class).list();
  }

  private void send(String topic, Envelope<?> message) {
    kafka.send(topic, message.key(), codec.write(message)).join();
  }

  private void translator(String action) throws Exception {
    try (HttpClient http = HttpClient.newHttpClient()) {
      var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/admin/translator/" + action))
          .POST(HttpRequest.BodyPublishers.noBody()).build();
      assertThat(http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(204);
    }
  }

  @Test
  void cartonsBecomePieces() {
    OrderReceived order = translator.translate(new EdiOrder("PO-1", CANCEL_AT, List.of(
        new EdiOrderLine(2, "HA-1002", 5, "PCE", 1), new EdiOrderLine(1, "HA-1001", 2, "CT", 12))));

    assertThat(order).isEqualTo(new OrderReceived(CANCEL_AT,
        List.of(new OrderLine(1, "HA-1001", 24), new OrderLine(2, "HA-1002", 5))));
  }

  @Test
  void anOrderFileIsTranslated() throws Exception {
    drop("BAYSIDE", "a.edi", orders(BAYSIDE, "1"));
    receiveWaiting();
    String id = jdbc.sql("select edi_message_id from edi_message").query(String.class).single();

    await().atMost(SOON).until(() -> translated().size() == 1);

    Envelope<OrderReceived> message = translated().getFirst();
    assertThat(message.ediMessageId()).isEqualTo(id);
    assertThat(message.version()).isZero();
    assertThat(message.retailer()).isEqualTo("BAYSIDE");
    assertThat(message.body().lines()).containsExactly(new OrderLine(1, "HA-1001", 24));
    assertThat(jdbc.sql("select body -> 'lines' -> 0 ->> 'quantity' from translation where edi_message_id = ?")
        .param(id).query(String.class).single()).isEqualTo("24");
  }

  @Test
  void aRepeatedRawMessageIsTranslatedOnce() {
    Envelope<RawMessage> first = Envelope.of("NORTHLINE", po("1"), 0, run + "-0001",
        new RawMessage("ORDERS:D:01B:UN", orders(NORTHLINE, "1")));
    Envelope<RawMessage> after = Envelope.of("NORTHLINE", po("1"), 0, run + "-0002", first.body());
    send(Topics.EDI_RAW, first);
    send(Topics.EDI_RAW, first);
    send(Topics.EDI_RAW, after);

    await().atMost(SOON).until(() -> translated().stream()
        .anyMatch(m -> m.ediMessageId().equals(after.ediMessageId())));
    assertThat(translated()).extracting(Envelope::ediMessageId)
        .containsExactly(first.ediMessageId(), after.ediMessageId());
  }

  @Test
  void separatorsSurviveTranslation() throws Exception {
    String po = "PO+77'A" + run;
    drop("NORTHLINE", "a.edi", OrdersWriter.write(NORTHLINE, "REF1", Instant.now(),
        List.of(new EdiOrder(po, CANCEL_AT, order(NORTHLINE, "1").lines()))));
    receiveWaiting();

    await().atMost(SOON).until(() -> translated().size() == 1);
    assertThat(translated().getFirst().poNumber()).isEqualTo(po);
    assertThat(onTopic(Topics.ORDERS_INBOUND).getFirst().key()).isEqualTo("NORTHLINE:" + po);
  }

  @Test
  void anOutcomeBecomesOneAnswerFile() throws Exception {
    List<String> ids = takeIn("1", "2");
    var accepted = Envelope.of("NORTHLINE", po("1"), 0, ids.get(0), new OrderOutcome(OutcomeStatus.ACCEPTED, null));
    var rejected = Envelope.of("NORTHLINE", po("2"), 0, ids.get(1),
        new OrderOutcome(OutcomeStatus.REJECTED, "not enough stock for HA-1020"));
    send(Topics.ORDER_OUTCOMES, accepted);
    send(Topics.ORDER_OUTCOMES, accepted);
    send(Topics.ORDER_OUTCOMES, Envelope.of("NORTHLINE", po("1"), 0, ids.get(0), accepted.body()));
    send(Topics.ORDER_OUTCOMES, rejected);
    send(Topics.ORDER_OUTCOMES, rejected);

    await().atMost(SOON).until(() -> count("reply_file where kind = 'ORDRSP'") == 2);
    replies.writeWaiting();

    assertThat(reply("NORTHLINE", "ORDRSP-" + ids.get(0)))
        .contains("BGM+231+" + ids.get(0) + "+29'", "RFF+ON:" + po("1") + "'")
        .containsPattern("UNB.*\\+HBR\\d{1,11}'").doesNotContain("FTX");
    assertThat(reply("NORTHLINE", "ORDRSP-" + ids.get(1)))
        .contains("BGM+231+" + ids.get(1) + "+27'", "FTX+AAO+++NOT ENOUGH STOCK FOR HA-1020'");
    assertThat(namesIn("outbox", "NORTHLINE")).filteredOn(n -> n.startsWith("ORDRSP")).hasSize(2);
  }

  @Test
  void ourReferenceFitsEvenForAVeryLargeFile() throws Exception {
    long receipt = Long.parseLong(takeIn("1").getFirst().substring(0, 6));
    String id = "%06d-123456".formatted(receipt);
    jdbc.sql("update edi_message set edi_message_id = ?").param(id).update();
    send(Topics.ORDER_OUTCOMES,
        Envelope.of("NORTHLINE", po("1"), 0, id, new OrderOutcome(OutcomeStatus.ACCEPTED, null)));

    await().atMost(SOON).until(() -> count("reply_file where kind = 'ORDRSP'") == 1);
    replies.writeWaiting();

    String reference = reply("NORTHLINE", "ORDRSP").replaceFirst("(?s).*UNZ\\+1\\+([^']*)'.*", "$1");
    assertThat(reference).as("the standard allows 14 signs").hasSizeLessThanOrEqualTo(14);
  }

  @Test
  void anOutcomeForAnUnknownMessageGoesToDeadLetters() {
    send(Topics.ORDER_OUTCOMES, Envelope.of("NORTHLINE", po("x"), 0, "999999-0001",
        new OrderOutcome(OutcomeStatus.ACCEPTED, null)));

    await().atMost(SOON).until(() ->
        onTopic(Topics.deadLetters(Topics.ORDER_OUTCOMES, "gateway-outcomes")).size() == 1);
  }

  @Test
  void overdueUntilTheAnswerIsReallyWritten() throws Exception {
    List<String> ids = takeIn("1", "2");
    String old = ids.getFirst();
    assertThat(watch.overdue().number()).isZero();
    jdbc.sql("update edi_message set received_at = now() - interval '11 minutes' where edi_message_id = ?")
        .param(old).update();
    assertThat(watch.overdue().oldest()).containsExactly(old);

    send(Topics.ORDER_OUTCOMES, Envelope.of("NORTHLINE", po("1"), 0, old,
        new OrderOutcome(OutcomeStatus.ACCEPTED, null)));
    await().atMost(SOON).until(() -> count("reply_file where kind = 'ORDRSP'") == 1);
    assertThat(watch.overdue().oldest()).as("the answer is saved but its file is not there yet").containsExactly(old);

    replies.writeWaiting();
    assertThat(watch.overdue().number()).isZero();
  }

  @Test
  void anAnsweredOrderIsNotOverdueWhenItsFileComesAgain() throws Exception {
    String id = takeIn("1").getFirst();
    send(Topics.ORDER_OUTCOMES, Envelope.of("NORTHLINE", po("1"), 0, id,
        new OrderOutcome(OutcomeStatus.ACCEPTED, null)));
    await().atMost(SOON).until(() -> count("reply_file where kind = 'ORDRSP'") == 1);
    replies.writeWaiting();
    jdbc.sql("update edi_message set received_at = now() - interval '11 minutes'").update();
    Path archived = DATA.resolve("archive/NORTHLINE").resolve(namesIn("archive", "NORTHLINE").getFirst());

    drop("NORTHLINE", "again.edi", Files.readString(archived));
    receiveWaiting();

    assertThat(watch.overdue().number()).as("it was answered long ago").isZero();
    assertThat(replies.writeWaiting()).as("both answers are written once more").isEqualTo(2);
    assertThat(replies.writeWaiting()).isZero();
  }

  @Test
  void onlyTheOldestOverdueMessagesAreReadAndAllAreCounted(CapturedOutput output) throws Exception {
    List<String> ids = takeIn("1", "2", "3", "4", "5", "6", "7");
    jdbc.sql("update edi_message set received_at = now() - interval '1 hour' - position * interval '1 minute'").update();

    assertThat(watch.overdue().number()).isEqualTo(7);
    assertThat(watch.overdue().oldest()).containsExactlyElementsOf(ids.reversed().subList(0, 5));
    watch.check();
    assertThat(output.getOut()).contains("7 accepted messages have had no answer for more than 10 minutes, the oldest");
  }

  @Test
  void aStoppedTranslatorLosesNothing() throws Exception {
    translator("stop");
    try {
      takeIn("1", "2", "3", "4", "5");
      await().atMost(SOON).until(() -> raw().size() == 5);
      await().during(Duration.ofSeconds(1)).atMost(SOON).until(() -> count("translation") == 0);
    } finally {
      translator("start");
    }
    await().atMost(SOON).until(() -> translated().size() == 5);
    assertThat(count("translation")).isEqualTo(5);
  }
}
