package dev.owenlee.edisaga.order;

import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.OrderReceived;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/** The SQL of the order service. It decides nothing; that is what {@link OrderFlow} is for. */
@Repository
class Orders {

  private final JdbcClient jdbc;
  private final JsonMapper json;

  Orders(JdbcClient jdbc, JsonMapper json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  /** False when the retailer already has an order with this PO number. */
  boolean insertIfNew(Envelope<OrderReceived> message) {
    return jdbc.sql("""
            insert into purchase_order (retailer, po_number, state, cancel_at, lines, content_hash, opened_by)
            values (?, ?, 'RESERVING', ?, ?::jsonb, ?, ?)
            on conflict (retailer, po_number) do nothing""")
        .params(message.retailer(), message.poNumber(), message.body().cancelAt().atOffset(ZoneOffset.UTC),
            json.writeValueAsString(message.body().lines()), hash(message.body()), message.ediMessageId())
        .update() == 1;
  }

  /** The order, locked until the transaction ends, so that nobody else can change it in the meantime. */
  Optional<PurchaseOrder> lock(String retailer, String poNumber) {
    return jdbc.sql("""
            select id, state, content_hash, version, reason from purchase_order
            where retailer = ? and po_number = ? for update""")
        .params(retailer, poNumber).query(PurchaseOrder.class).optional();
  }

  void update(long id, OrderState state, int version, String reason) {
    jdbc.sql("update purchase_order set state = ?, version = ?, reason = ?, updated_at = now() where id = ?")
        .params(state.name(), version, reason, id).update();
  }

  void awaitAnswer(long id, String ediMessageId) {
    jdbc.sql("insert into awaiting_answer (edi_message_id, order_id) values (?, ?) on conflict do nothing")
        .params(ediMessageId, id).update();
  }

  /** The next messages that wait for this order's end, at most 1000. They no longer wait after this. */
  List<String> takeAwaitingAnswer(long id) {
    return jdbc.sql("""
            delete from awaiting_answer where edi_message_id in (
              select edi_message_id from awaiting_answer where order_id = ? order by edi_message_id limit 1000)
            returning edi_message_id""")
        .param(id).query(String.class).list().stream().sorted().toList();
  }

  void note(long id, String step, String detail) {
    jdbc.sql("insert into timeline (order_id, step, detail) values (?, ?, ?)").params(id, step, detail).update();
  }

  /** Two messages with the same content have the same hash. */
  String hash(OrderReceived body) {
    try {
      byte[] content = json.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
