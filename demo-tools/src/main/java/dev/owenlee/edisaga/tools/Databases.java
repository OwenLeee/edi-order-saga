package dev.owenlee.edisaga.tools;

import dev.owenlee.edisaga.tools.Facts.Message;
import dev.owenlee.edisaga.tools.Facts.Order;
import dev.owenlee.edisaga.tools.Facts.ReceivedFile;
import dev.owenlee.edisaga.tools.Facts.Stock;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Looks into the databases of all services, with a user that can only read. The services themselves never do this. */
final class Databases implements AutoCloseable {

  /** Two orders have the same content when this text is the same: jsonb writes equal values in one way. */
  private static final String TRANSLATED_CONTENT =
      "(t.body -> 'lines')::text || ' until ' || extract(epoch from (t.body ->> 'cancelAt')::timestamptz)";
  private static final String ORDER_CONTENT = "lines::text || ' until ' || extract(epoch from cancel_at)";

  private final Connection gateway;
  private final Connection orders;
  private final Connection inventory;
  private final Connection shipment;

  Databases(String host) {
    gateway = connect(host, "gateway");
    orders = connect(host, "orders");
    inventory = connect(host, "inventory");
    shipment = connect(host, "shipment");
  }

  private static Connection connect(String host, String database) {
    try {
      return DriverManager.getConnection("jdbc:postgresql://" + host + "/" + database, "demo_reader", "");
    } catch (SQLException e) {
      throw new UnreachableException("The database " + database + " in PostgreSQL", e);
    }
  }

  private interface RowReader<T> {
    T read(ResultSet row) throws SQLException;
  }

  private static <T> List<T> query(Connection database, String sql, RowReader<T> reader, Object... parameters)
      throws SQLException {
    try (PreparedStatement statement = database.prepareStatement(sql)) {
      for (int i = 0; i < parameters.length; i++) {
        statement.setObject(i + 1, parameters[i]);
      }
      List<T> rows = new ArrayList<>();
      try (ResultSet result = statement.executeQuery()) {
        while (result.next()) {
          rows.add(reader.read(result));
        }
      }
      return rows;
    } catch (SQLException e) {
      if (e.getSQLState() != null && (e.getSQLState().startsWith("08") || e.getSQLState().startsWith("57P"))) {
        throw new UnreachableException("PostgreSQL", e);      // it stopped after we had connected
      }
      throw e;
    }
  }

  private static long count(Connection database, String sql, Object... parameters) throws SQLException {
    return query(database, "select count(*) from " + sql, row -> row.getLong(1), parameters).getFirst();
  }

  List<ReceivedFile> files() throws SQLException {
    return query(gateway, "select receipt_no, retailer, status, sha256 from received_file order by receipt_no",
        row -> new ReceivedFile(row.getLong(1), row.getString(2), row.getString(3).equals("TAKEN_IN"),
            row.getString(4)));
  }

  List<Message> messages() throws SQLException {
    return query(gateway, "select m.edi_message_id, f.retailer, m.po_number, m.status, " + TRANSLATED_CONTENT + """
             from edi_message m
             join received_file f using (receipt_no)
             left join translation t using (edi_message_id)
            order by m.edi_message_id""",
        row -> new Message(row.getString(1), row.getString(2), row.getString(3),
            row.getString(4).equals("ACCEPTED"), row.getString(5)));
  }

  List<Order> orders() throws SQLException {
    return query(orders, "select retailer, po_number, state, " + ORDER_CONTENT + " from purchase_order order by id",
        row -> new Order(row.getString(1), row.getString(2), row.getString(3), row.getString(4)));
  }

  Map<String, Long> confirmedPieces() throws SQLException {
    Map<String, Long> pieces = new HashMap<>();
    query(orders, """
            select line.sku, sum(line.quantity)
            from purchase_order, jsonb_to_recordset(lines) as line(sku text, quantity bigint)
            where state = 'CONFIRMED' group by line.sku""",
        row -> pieces.put(row.getString(1), row.getLong(2)));
    return pieces;
  }

  /** Pieces per SKU of each CONFIRMED order. */
  Map<String, Map<String, Long>> confirmedOrders() throws SQLException {
    Map<String, Map<String, Long>> confirmed = new HashMap<>();
    query(orders, """
            select retailer || ' ' || po_number, line.sku, sum(line.quantity)
            from purchase_order, jsonb_to_recordset(lines) as line(sku text, quantity bigint)
            where state = 'CONFIRMED' group by 1, 2""",
        row -> confirmed.computeIfAbsent(row.getString(1), po -> new HashMap<>())
            .put(row.getString(2), row.getLong(3)));
    return confirmed;
  }

  long needAttention() throws SQLException {
    return count(orders, "purchase_order where needs_attention_since is not null");
  }

  /** The first five, those that wait longest first. */
  List<String> firstThatNeedAttention() throws SQLException {
    return query(orders, """
            select retailer || ' ' || po_number || ' is ' || state from purchase_order
            where needs_attention_since is not null order by needs_attention_since, id limit 5""",
        row -> row.getString(1));
  }

  /** What our own shipment service believes. */
  long shipmentsBooked() throws SQLException {
    return count(shipment, "shipment where status = 'BOOKED'");
  }

  /** True when a comparison of our records with the carrier's list has got through that started after this moment. */
  boolean comparedWithTheCarrierAfter(Instant moment) throws SQLException {
    return count(shipment, "carrier_check where started_at > ?", moment.atOffset(ZoneOffset.UTC)) > 0;
  }

  /** Pieces per SKU that inventory has set aside for each order. */
  Map<String, Map<String, Long>> heldPieces() throws SQLException {
    Map<String, Map<String, Long>> held = new HashMap<>();
    query(inventory, "select retailer || ' ' || po_number, sku, quantity from reservation_line",
        row -> held.computeIfAbsent(row.getString(1), po -> new HashMap<>()).put(row.getString(2), row.getLong(3)));
    return held;
  }

  List<Stock> stock() throws SQLException {
    return query(inventory, "select sku, starting_quantity, available from stock order by sku",
        row -> new Stock(row.getString(1), row.getInt(2), row.getInt(3)));
  }

  /** Accepted messages that have waited too long for an answer file that was really written. */
  long overdue(Duration after) throws SQLException {
    return count(gateway, """
        edi_message m where status = 'ACCEPTED' and received_at < now() - make_interval(secs => ?)
        and not exists (select 1 from reply_file r where r.edi_message_id = m.edi_message_id
                        and r.kind = 'ORDRSP' and r.written_at is not null)""", (double) after.toSeconds());
  }

  /** Accepted messages without an answer, answers that are not written yet, and orders that have not ended. */
  long unfinished() throws SQLException {
    return overdue(Duration.ZERO)
        + count(gateway, "reply_file where written_at is null or write_again")
        + count(orders, "purchase_order where state not in ('CONFIRMED', 'REJECTED', 'CANCELLED')")
        + count(orders, "awaiting_answer");
  }

  record Event(Instant at, String step, String detail) {}

  /** What the gateway knows about a PO: which file and place each message came from, and when it was answered. */
  List<Event> gatewayEvents(String retailer, String poNumber) throws SQLException {
    List<Event> events = new ArrayList<>(query(gateway, """
            select m.received_at, m.edi_message_id, f.file_name, m.position, m.status,
                   (select string_agg(e ->> 'text' || ' (' || (e ->> 'code') || ')', '; ') from jsonb_array_elements(m.errors) e)
            from edi_message m join received_file f using (receipt_no)
            where f.retailer = ? and m.po_number = ?""",
        row -> new Event(time(row), "FILE RECEIVED", "message %s: %s, number %d in the file%s".formatted(
            row.getString(2), row.getString(3), row.getInt(4),
            row.getString(5).equals("ACCEPTED") ? "" : ", refused: " + row.getString(6))),
        retailer, poNumber));
    events.addAll(query(gateway, """
            select r.written_at, r.file_name from reply_file r join edi_message m using (edi_message_id)
            where r.retailer = ? and m.po_number = ? and r.written_at is not null""",
        row -> new Event(time(row), "ANSWER WRITTEN", row.getString(2)), retailer, poNumber));
    return events;
  }

  List<Event> orderEvents(String retailer, String poNumber) throws SQLException {
    return query(orders, """
            select t.at, t.step, t.detail from timeline t join purchase_order o on o.id = t.order_id
            where o.retailer = ? and o.po_number = ? order by t.id""",
        row -> new Event(time(row), row.getString(2), row.getString(3)), retailer, poNumber);
  }

  private static Instant time(ResultSet row) throws SQLException {
    return row.getObject(1, OffsetDateTime.class).toInstant();
  }

  @Override
  public void close() throws SQLException {
    try (gateway; orders; inventory; shipment) {
      // closes all of them, also when one of them fails
    }
  }
}
