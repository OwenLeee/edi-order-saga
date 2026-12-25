package dev.owenlee.edisaga.inventory;

import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.ReservationResult;
import dev.owenlee.edisaga.contracts.SetReservation;
import dev.owenlee.edisaga.contracts.StockLine;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.messaging.MessageCodec;
import dev.owenlee.edisaga.testing.Containers;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

/** What the tests of this service share: the running service, fresh stock, and short ways to ask and to look. */
@SpringBootTest
@ActiveProfiles("test")
@Import({Containers.class, BreakableOutbox.Config.class})
abstract class InventoryFixture {

  static final String RETAILER = "NORTHLINE";
  static final int PLENTY = 1_000_000;
  static final int FEW = 200;

  @Autowired JdbcClient jdbc;
  @Autowired BreakableOutbox outbox;

  final MessageCodec codec = new MessageCodec();
  /** A new order number for each test. */
  final String po = "PO-" + UUID.randomUUID().toString().substring(0, 8);

  @BeforeEach
  void freshStock() {
    outbox.broken = false;
    jdbc.sql("truncate reservation, reservation_line, outbox, processed_message").update();
    jdbc.sql("""
        update stock set starting_quantity = case sku when 'HA-1020' then 200 else 1000000 end,
                         available = case sku when 'HA-1020' then 200 else 1000000 end""").update();
  }

  static StockLine pieces(int quantity, String sku) {
    return new StockLine(sku, quantity);
  }

  /** "Set the reservation of this test's order to these lines." Every call makes a message with a new id. */
  Envelope<SetReservation> command(int version, StockLine... lines) {
    return commandFor(po, version, lines);
  }

  static Envelope<SetReservation> commandFor(String poNumber, int version, StockLine... lines) {
    return Envelope.of(RETAILER, poNumber, version, "000007-0041", new SetReservation(List.of(lines)));
  }

  int available(String sku) {
    return jdbc.sql("select available from stock where sku = ?").param(sku).query(Integer.class).single();
  }

  /** What is set aside for this test's order, sorted by SKU. */
  List<StockLine> reserved() {
    return jdbc.sql("select sku, quantity from reservation_line where retailer = ? and po_number = ? order by sku")
        .params(RETAILER, po).query(StockLine.class).list();
  }

  /** Every answer about this test's order, oldest first. */
  List<Envelope<ReservationResult>> replies() {
    return repliesFor(po);
  }

  List<Envelope<ReservationResult>> repliesFor(String poNumber) {
    return jdbc.sql("select payload from outbox where topic = ? and message_key = ? order by id")
        .params(Topics.INVENTORY_REPLIES, RETAILER + ":" + poNumber).query(String.class).list().stream()
        .map(json -> codec.read(json, ReservationResult.class)).toList();
  }
}
