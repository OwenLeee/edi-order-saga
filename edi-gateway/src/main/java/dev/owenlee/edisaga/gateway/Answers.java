package dev.owenlee.edisaga.gateway;

import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.OrderOutcome;
import dev.owenlee.edisaga.edi.OrdrspWriter;
import dev.owenlee.edisaga.messaging.ProcessedMessages;
import java.time.Instant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Turns the end of an order into the ORDRSP for the message that asked for it. */
@Service
class Answers {

  static final String CONSUMER = "gateway-outcomes";

  private final ProcessedMessages processed;
  private final JdbcClient jdbc;

  Answers(ProcessedMessages processed, JdbcClient jdbc) {
    this.processed = processed;
    this.jdbc = jdbc;
  }

  /** Only a number: the standard allows 14 signs, and the id of a message can be longer. */
  private String ourReference() {
    return "HBR" + jdbc.sql("select nextval('ordrsp_reference')").query(Long.class).single();
  }

  @Transactional
  void answer(Envelope<OrderOutcome> outcome) {
    if (!processed.firstTime(CONSUMER, outcome.messageId())) {
      return;
    }
    String id = outcome.ediMessageId();
    long receipt = jdbc.sql("select receipt_no from edi_message where edi_message_id = ?").param(id)
        .query(Long.class).optional()
        .orElseThrow(() -> new IllegalArgumentException("we never took in a message " + id));
    String content = OrdrspWriter.write(outcome.retailer(), ourReference(), Instant.now(), id,
        outcome.poNumber(), outcome.body().status(), outcome.body().reason());
    // The name holds the number of the message, not of the order: a later refusal must not replace an acceptance.
    jdbc.sql("""
            insert into reply_file (retailer, file_name, kind, receipt_no, edi_message_id, content)
            values (?, ?, 'ORDRSP', ?, ?, ?)
            on conflict (retailer, file_name) do nothing""")
        .params(outcome.retailer(), "ORDRSP-" + id + ".edi", receipt, id, content).update();
  }
}
