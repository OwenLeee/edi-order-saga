package dev.owenlee.edisaga.gateway;

import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.OrderReceived;
import dev.owenlee.edisaga.contracts.RawMessage;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.edi.EdiOrder;
import dev.owenlee.edisaga.edi.InboundMessage;
import dev.owenlee.edisaga.edi.InterchangeReader;
import dev.owenlee.edisaga.edi.OrdersReader;
import dev.owenlee.edisaga.edi.OrdersResult;
import dev.owenlee.edisaga.edi.RetailerProfile;
import dev.owenlee.edisaga.edi.UnreadableFileException;
import dev.owenlee.edisaga.messaging.Outbox;
import dev.owenlee.edisaga.messaging.ProcessedMessages;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Translates accepted messages, keeps the result and passes it on. */
@Service
class Translation {

  static final String CONSUMER = "gateway-translator";

  private final ProcessedMessages processed;
  private final OrderTranslator translator;
  private final JdbcClient jdbc;
  private final JsonMapper json;
  private final Outbox outbox;

  Translation(ProcessedMessages processed, OrderTranslator translator, JdbcClient jdbc, JsonMapper json,
              Outbox outbox) {
    this.processed = processed;
    this.translator = translator;
    this.jdbc = jdbc;
    this.json = json;
    this.outbox = outbox;
  }

  @Transactional
  void translate(Envelope<RawMessage> raw) {
    if (!processed.firstTime(CONSUMER, raw.messageId())) {
      return;
    }
    OrderReceived order = translator.translate(read(raw));
    jdbc.sql("""
            insert into translation (edi_message_id, body) values (?, ?::jsonb)
            on conflict (edi_message_id) do update set body = excluded.body, translated_at = now()""")
        .params(raw.ediMessageId(), json.writeValueAsString(order)).update();
    outbox.add(Topics.ORDERS_INBOUND,
        Envelope.of(raw.retailer(), raw.poNumber(), 0, raw.ediMessageId(), order));
  }

  /** The message was checked when its file came in, so any error here is a mistake of ours. */
  private static EdiOrder read(Envelope<RawMessage> raw) {
    List<InboundMessage> messages = new ArrayList<>();
    try {
      InterchangeReader.read(raw.body().text(), messages::add);
    } catch (UnreadableFileException e) {
      throw new IllegalArgumentException("message " + raw.ediMessageId() + " cannot be read", e);
    }
    OrdersResult result = OrdersReader.read(messages.getFirst(), RetailerProfile.valueOf(raw.retailer()));
    return result.order().orElseThrow(() -> new IllegalArgumentException(
        "message " + raw.ediMessageId() + " was accepted but has errors: " + result.errors()));
  }
}
