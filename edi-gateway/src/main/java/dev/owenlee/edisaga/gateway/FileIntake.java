package dev.owenlee.edisaga.gateway;

import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.RawMessage;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.edi.ContrlWriter;
import dev.owenlee.edisaga.edi.FormatError;
import dev.owenlee.edisaga.edi.InboundMessage;
import dev.owenlee.edisaga.edi.Interchange;
import dev.owenlee.edisaga.edi.InterchangeReader;
import dev.owenlee.edisaga.edi.MessageVerdict;
import dev.owenlee.edisaga.edi.OrdersReader;
import dev.owenlee.edisaga.edi.OrdersResult;
import dev.owenlee.edisaga.edi.RetailerProfile;
import dev.owenlee.edisaga.edi.UnreadableFileException;
import dev.owenlee.edisaga.messaging.MessageCodec;
import dev.owenlee.edisaga.messaging.Outbox;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import tools.jackson.databind.json.JsonMapper;

/**
 * Takes one file in, in one database transaction: the file, its messages, what goes to Kafka and the CONTRL. If the
 * program stops before the commit nothing has happened; if it stops after it, the file is recognised next time.
 */
@Component
class FileIntake {

  private static final Logger log = LoggerFactory.getLogger(FileIntake.class);

  private static final String UNREADABLE = "UNREADABLE";
  private static final String UNKNOWN_SENDER = "23";
  private static final int LARGEST_TEXT = InterchangeReader.LARGEST_MESSAGE;
  /** Kafka takes 1 MiB. Signs that JSON must escape can double the text. */
  private static final int LARGEST_PAYLOAD = 1_000_000;
  /** Bytes. About 125,000 orders with one line. */
  private static final long LARGEST_FILE = 25_000_000;
  /** Of one message. Whoever makes more has one mistake in a program, not a thousand in an order. */
  private static final int MOST_MISTAKES = 1_000;
  /** Messages and mistakes of one file. They are in memory together until the CONTRL is written. */
  private static final int MOST_FINDINGS = 200_000;

  private final JdbcClient jdbc;
  private final Outbox outbox;
  private final MessageCodec codec;
  private final JsonMapper json;

  FileIntake(JdbcClient jdbc, Outbox outbox, MessageCodec codec, JsonMapper json) {
    this.jdbc = jdbc;
    this.outbox = outbox;
    this.codec = codec;
    this.json = json;
  }

  /** @param fileName the name the file had when we first saw it */
  record Receipt(long number, int timesReceived, String fileName) {}

  /** @param fileName the name that the retailer gave the file */
  @Transactional(rollbackFor = Exception.class)
  Receipt takeIn(RetailerProfile retailer, Path file, String fileName) throws IOException {
    BasicFileAttributes before = Files.readAttributes(file, BasicFileAttributes.class);
    Receipt receipt = jdbc.sql("""
            insert into received_file (retailer, file_name, sha256, control_reference, status, message_count)
            values (?, ?, ?, ?, 'TAKEN_IN', 0)
            on conflict (retailer, sha256) do update set times_received = received_file.times_received + 1
            returning receipt_no as number, times_received, file_name""")
        .params(retailer.name(), fileName, sha256(file), UNREADABLE)
        .query(Receipt.class).single();
    if (receipt.timesReceived() > 1) {
      jdbc.sql("update reply_file set written_at = null where receipt_no = ?").param(receipt.number()).update();
      log.info("{} from {} is file {} again, its answers are written again", fileName, retailer,
          receipt.number());
      return receipt;
    }
    readAndSave(retailer, file, receipt);

    BasicFileAttributes after = Files.readAttributes(file, BasicFileAttributes.class);
    if (after.size() != before.size() || !after.lastModifiedTime().equals(before.lastModifiedTime())) {
      throw new IOException(file + " changed while it was read");
    }
    return receipt;
  }

  private void readAndSave(RetailerProfile retailer, Path file, Receipt receipt) throws IOException {
    if (Files.size(file) > LARGEST_FILE) {
      refuse(retailer, receipt, Optional.empty(), FormatError.UNSPECIFIED, "the file is larger than 25 MB");
      return;
    }
    var transaction = TransactionAspectSupport.currentTransactionStatus();
    Object beforeTheMessages = transaction.createSavepoint();
    List<MessageVerdict> verdicts = new ArrayList<>();
    var findings = new AtomicInteger();
    try (InputStream content = Files.newInputStream(file)) {
      Interchange interchange = InterchangeReader.read(content,
          message -> {
            if (findings.get() <= MOST_FINDINGS) {
              MessageVerdict verdict = save(retailer, receipt, message);
              verdicts.add(verdict);
              findings.addAndGet(1 + verdict.errors().size());
            }
          });
      if (findings.get() > MOST_FINDINGS) {
        transaction.rollbackToSavepoint(beforeTheMessages);
        refuse(retailer, receipt, Optional.of(interchange), FormatError.UNSPECIFIED,
            "the file has more than " + MOST_FINDINGS + " messages and mistakes");
      } else if (interchange.sender().equals(retailer.name())) {
        takenIn(retailer, receipt, interchange, verdicts);
      } else {
        transaction.rollbackToSavepoint(beforeTheMessages);
        refuse(retailer, receipt, Optional.of(interchange), UNKNOWN_SENDER,
            "the sender is " + interchange.sender() + ", the folder belongs to " + retailer);
      }
    } catch (UnreadableFileException e) {
      transaction.rollbackToSavepoint(beforeTheMessages);
      refuse(retailer, receipt, e.interchange(), e.code(), e.getMessage());
    }
  }

  private MessageVerdict save(RetailerProfile retailer, Receipt receipt, InboundMessage message) {
    String ediMessageId = "%06d-%04d".formatted(receipt.number(), message.position());
    OrdersResult result = OrdersReader.read(message, retailer);
    List<FormatError> errors = result.errors().stream().limit(MOST_MISTAKES).toList();
    Envelope<RawMessage> raw = Envelope.of(retailer.name(), result.poNumber().orElse(""), 0, ediMessageId,
        new RawMessage(message.type(), message.singleMessageText()));
    if (isTooLarge(raw)) {
      // Only the start of it may be here, so what else we found may not be true.
      errors = List.of(wholeMessage("the message is larger than 500 KB"));
    } else if (errors.isEmpty() && !OrdersReader.readAgain(raw.body().text(), retailer).equals(result.order())) {
      // The translator would read something else than we did, or nothing. Better a clear no now than no answer later.
      log.error("Message {} is refused although it looks right, because we cannot pass it on unchanged. That is our"
          + " mistake", ediMessageId);
      errors = List.of(wholeMessage("we cannot pass this message on"));
    }

    jdbc.sql("""
            insert into edi_message
              (edi_message_id, receipt_no, position, reference, message_type, po_number, status, errors)
            values (?, ?, ?, ?, ?, ?, ?, ?::jsonb)""")
        .params(ediMessageId, receipt.number(), message.position(), storable(message.reference()),
            storable(message.type()), result.poNumber().orElse(null), errors.isEmpty() ? "ACCEPTED" : "REFUSED",
            json.writeValueAsString(errors.stream().map(FileIntake::storable).toList()))
        .update();
    if (errors.isEmpty()) {
      outbox.add(Topics.EDI_RAW, raw);
    }
    return new MessageVerdict(message.reference(), message.type(), errors);
  }

  private static FormatError wholeMessage(String text) {
    return new FormatError(FormatError.UNSPECIFIED, 0, 0, 0, text);
  }

  private boolean isTooLarge(Envelope<RawMessage> raw) {
    return raw.body().text().getBytes(StandardCharsets.UTF_8).length > LARGEST_TEXT
        || codec.write(raw).getBytes(StandardCharsets.UTF_8).length > LARGEST_PAYLOAD;
  }

  private void takenIn(RetailerProfile retailer, Receipt receipt, Interchange interchange,
                       List<MessageVerdict> verdicts) {
    jdbc.sql("update received_file set control_reference = ?, message_count = ? where receipt_no = ?")
        .params(storable(interchange.controlReference()), verdicts.size(), receipt.number()).update();
    answer(retailer, receipt, interchange, Optional.empty(), verdicts);
    log.info("File {} from {} taken in as {}: {} messages, {} refused", receipt.fileName(), retailer,
        receipt.number(), verdicts.size(), verdicts.stream().filter(v -> !v.errors().isEmpty()).count());
  }

  private void refuse(RetailerProfile retailer, Receipt receipt, Optional<Interchange> found, String code,
                      String text) {
    String reference = found.map(Interchange::controlReference).filter(r -> !r.isBlank()).orElse(UNREADABLE);
    String recipient = found.map(Interchange::recipient).filter(r -> !r.isBlank()).orElse("HARBOR");
    jdbc.sql("""
            update received_file set status = 'REFUSED', error_code = ?, error_text = ?, control_reference = ?
            where receipt_no = ?""")
        .params(code, storable(text), storable(reference), receipt.number()).update();
    answer(retailer, receipt, new Interchange(retailer.name(), recipient, reference), Optional.of(code), List.of());
    log.warn("File {} from {} refused as {}: {} ({})", receipt.fileName(), retailer, receipt.number(), text, code);
  }

  private void answer(RetailerProfile retailer, Receipt receipt, Interchange answered, Optional<String> fileError,
                      List<MessageVerdict> verdicts) {
    String content = ContrlWriter.write(answered, "HBC%06d".formatted(receipt.number()), Instant.now(), fileError,
        verdicts);
    jdbc.sql("insert into reply_file (retailer, file_name, kind, receipt_no, content) values (?, ?, 'CONTRL', ?, ?)")
        .params(retailer.name(), "CONTRL-%06d.edi".formatted(receipt.number()), receipt.number(), content)
        .update();
  }

  private static FormatError storable(FormatError error) {
    return new FormatError(error.code(), error.segment(), error.element(), error.component(),
        storable(error.text()));
  }

  /** PostgreSQL has no place for the sign 0, and one such sign must not keep the file in the inbox for ever. */
  private static String storable(String text) {
    return text.replace('\0', '_');
  }

  private static String sha256(Path file) throws IOException {
    try (var in = new DigestInputStream(Files.newInputStream(file), MessageDigest.getInstance("SHA-256"))) {
      in.transferTo(OutputStream.nullOutputStream());
      return HexFormat.of().formatHex(in.getMessageDigest().digest());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
