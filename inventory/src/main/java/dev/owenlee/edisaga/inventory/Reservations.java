package dev.owenlee.edisaga.inventory;

import dev.owenlee.edisaga.contracts.ReservationResult;
import dev.owenlee.edisaga.contracts.StockLine;
import java.util.HashMap;
import java.util.Map;
import java.util.SortedSet;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The SQL of the inventory service. It decides nothing; that is what {@link ReservationHandler} is for. */
@Repository
class Reservations {

  private final JdbcClient jdbc;

  Reservations(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /** The order's record, locked until the transaction ends. Version 0 when we have never heard of the order. */
  Reservation lock(String retailer, String poNumber) {
    // A row that does not exist cannot be locked, so a new order gets one first.
    jdbc.sql("""
            insert into reservation (retailer, po_number, version, status) values (?, ?, 0, 'RELEASED')
            on conflict do nothing""")
        .params(retailer, poNumber).update();
    return jdbc.sql("""
            select version, status, reason from reservation
            where retailer = ? and po_number = ? for update""")
        .params(retailer, poNumber).query(Reservation.class).single();
  }

  /** Pieces per SKU that are set aside for the order now. */
  Map<String, Integer> held(String retailer, String poNumber) {
    return jdbc.sql("select sku, quantity from reservation_line where retailer = ? and po_number = ?")
        .params(retailer, poNumber).query(StockLine.class).list().stream()
        .collect(Collectors.toMap(StockLine::sku, StockLine::quantity));
  }

  /** Available pieces per SKU, locked one by one until the transaction ends. A SKU that we do not have is left out. */
  Map<String, Integer> lockStock(SortedSet<String> skus) {
    Map<String, Integer> available = new HashMap<>();
    for (String sku : skus) {
      jdbc.sql("select available from stock where sku = ? for update").param(sku)
          .query(Integer.class).optional().ifPresent(pieces -> available.put(sku, pieces));
    }
    return available;
  }

  void takeFromStock(String sku, int pieces) {
    jdbc.sql("update stock set available = available - ? where sku = ?").params(pieces, sku).update();
  }

  void replaceLines(String retailer, String poNumber, Map<String, Integer> pieces) {
    jdbc.sql("delete from reservation_line where retailer = ? and po_number = ?").params(retailer, poNumber).update();
    pieces.forEach((sku, quantity) -> {
      if (quantity > 0) {
        jdbc.sql("insert into reservation_line (retailer, po_number, sku, quantity) values (?, ?, ?, ?)")
            .params(retailer, poNumber, sku, quantity).update();
      }
    });
  }

  void save(String retailer, String poNumber, int version, ReservationResult result) {
    jdbc.sql("update reservation set version = ?, status = ?, reason = ? where retailer = ? and po_number = ?")
        .params(version, result.status().name(), result.reason(), retailer, poNumber).update();
  }
}
