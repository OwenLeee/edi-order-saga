package dev.owenlee.edisaga.order;

import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.OrderLine;
import dev.owenlee.edisaga.contracts.OrderReceived;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/** The SQL of the order service. It decides nothing; that is what {@link OrderFlow} is for. */
@Repository
class Orders {

  private static final String ORDER = """
      select id, retailer, po_number, state, cancel_at, content_hash, opened_by, version, reason, tries, retry_at,
        reply_due_at
      from purchase_order\s""";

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
    return jdbc.sql(ORDER + "where retailer = ? and po_number = ? for update").params(retailer, poNumber)
        .query(Orders::order).optional();
  }

  Optional<PurchaseOrder> lock(long id) {
    return jdbc.sql(ORDER + "where id = ? for update").param(id).query(Orders::order).optional();
  }

  private static PurchaseOrder order(ResultSet row, int number) throws SQLException {
    return new PurchaseOrder(row.getLong("id"), row.getString("retailer"), row.getString("po_number"),
        OrderState.valueOf(row.getString("state")), moment(row, "cancel_at"), row.getString("content_hash"),
        row.getString("opened_by"), row.getInt("version"), row.getString("reason"), row.getInt("tries"),
        moment(row, "retry_at"), moment(row, "reply_due_at"));
  }

  private static Instant moment(ResultSet row, String column) throws SQLException {
    OffsetDateTime moment = row.getObject(column, OffsetDateTime.class);
    return moment == null ? null : moment.toInstant();
  }

  List<OrderLine> lines(long id) {
    String lines = jdbc.sql("select lines from purchase_order where id = ?").param(id).query(String.class).single();
    return List.of(json.readValue(lines, OrderLine[].class));
  }

  /** A new state with a new command, or an end. Whatever we waited for before is over. */
  void enter(PurchaseOrder order, String reason, Instant replyDueAt) {
    jdbc.sql("""
            update purchase_order set state = ?, version = ?, reason = ?, tries = 0, retry_at = null,
              reply_due_at = ?, needs_attention_since = null, updated_at = now()
            where id = ?""")
        .params(order.state().name(), order.version(), reason, utc(replyDueAt), order.id()).update();
  }

  /** The carrier gave no answer. We heard that from our own service, so nobody has to look. */
  void retryLater(long id, int tries, Instant retryAt) {
    jdbc.sql("""
            update purchase_order set tries = ?, retry_at = ?, reply_due_at = null, needs_attention_since = null,
              updated_at = now()
            where id = ?""")
        .params(tries, utc(retryAt), id).update();
  }

  void askedAgain(long id, Instant replyDueAt, boolean needsAttention) {
    jdbc.sql("""
            update purchase_order set retry_at = null, reply_due_at = ?,
              needs_attention_since = case when ? then coalesce(needs_attention_since, now()) end, updated_at = now()
            where id = ?""")
        .params(utc(replyDueAt), needsAttention, id).update();
  }

  /** The next open orders after this id for which something is due, at most so many. */
  List<Long> due(long after, int most) {
    return jdbc.sql("""
            select id from purchase_order
            where state in ('RESERVING', 'BOOKING', 'CANCELLING', 'RELEASING') and id > ?
              and (retry_at <= now() or reply_due_at <= now() or (state = 'BOOKING' and cancel_at <= now()))
            order by id limit ?""")
        .params(after, most).query(Long.class).list();
  }

  /** @param longest the first few, those that wait longest first */
  record Marked(long number, List<String> longest) {}

  /** Orders that need attention. There may be very many. */
  Marked needAttention() {
    var number = new AtomicLong();
    List<String> longest = jdbc.sql("""
            select retailer || ' ' || po_number as po, count(*) over () as number from purchase_order
            where state in ('RESERVING', 'BOOKING', 'CANCELLING', 'RELEASING') and needs_attention_since is not null
            order by needs_attention_since, id limit 5""")
        .query((row, i) -> {
          number.set(row.getLong("number"));
          return row.getString("po");
        }).list();
    return new Marked(number.get(), longest);
  }

  private static OffsetDateTime utc(Instant moment) {
    return moment == null ? null : moment.atOffset(ZoneOffset.UTC);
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
