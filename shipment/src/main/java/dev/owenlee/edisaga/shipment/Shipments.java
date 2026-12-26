package dev.owenlee.edisaga.shipment;

import dev.owenlee.edisaga.contracts.ShipmentResult;
import dev.owenlee.edisaga.shipment.Shipment.Status;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The SQL of the shipment service. It decides nothing. */
@Repository
class Shipments {

  private final JdbcClient jdbc;

  Shipments(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  /** The order's record, locked until the transaction ends. Version 0 when we have never heard of the order. */
  Shipment lock(String retailer, String poNumber) {
    // A row that does not exist cannot be locked, so a new order gets one first.
    jdbc.sql("""
            insert into shipment (retailer, po_number, version, status) values (?, ?, 0, 'CANCELLED')
            on conflict do nothing""")
        .params(retailer, poNumber).update();
    return jdbc.sql("""
            select version, status, booking_key, carrier_reference, booked_at, reason from shipment
            where retailer = ? and po_number = ? for update""")
        .params(retailer, poNumber).query((row, i) -> {
          OffsetDateTime bookedAt = row.getObject("booked_at", OffsetDateTime.class);
          return new Shipment(row.getInt("version"), Status.valueOf(row.getString("status")),
              row.getObject("booking_key", UUID.class), row.getString("carrier_reference"),
              bookedAt == null ? null : bookedAt.toInstant(), row.getString("reason"));
        }).single();
  }

  /** A new command has this status now. What is known about the booking stays. */
  void update(String retailer, String poNumber, int version, Status status, UUID bookingKey) {
    jdbc.sql("""
            update shipment set version = ?, status = ?, booking_key = ?, updated_at = now()
            where retailer = ? and po_number = ?""")
        .params(version, status.name(), bookingKey, retailer, poNumber).update();
  }

  /** What the carrier said. A cancelled booking keeps its reference and its time, for people. */
  void save(String retailer, String poNumber, ShipmentResult result) {
    jdbc.sql("""
            update shipment set status = ?, carrier_reference = coalesce(?, carrier_reference),
              booked_at = coalesce(?, booked_at), reason = ?, updated_at = now()
            where retailer = ? and po_number = ?""")
        .params(result.status().name(), result.carrierReference(), utc(result.bookedAt()), result.reason(), retailer,
            poNumber).update();
  }

  /** What we know about these bookings. A key that is not ours is left out. */
  Map<UUID, Status> statusOf(Collection<UUID> bookingKeys) {
    Map<UUID, Status> found = new HashMap<>();
    jdbc.sql("select booking_key, status from shipment where booking_key = any (?)")
        .param(bookingKeys.toArray(UUID[]::new))
        .query(row -> {
          found.put(row.getObject("booking_key", UUID.class), Status.valueOf(row.getString("status")));
        });
    return found;
  }

  void compared(Instant startedAt, int cancelledAgain) {
    jdbc.sql("insert into carrier_check (started_at, finished_at, cancelled_again) values (?, now(), ?)")
        .params(utc(startedAt), cancelledAgain).update();
  }

  /** When the last comparison that got through was finished; empty when there is none yet. */
  Optional<Instant> lastCompared() {
    return jdbc.sql("select finished_at from carrier_check order by id desc limit 1").query(OffsetDateTime.class)
        .optional().map(OffsetDateTime::toInstant);
  }

  private static OffsetDateTime utc(Instant moment) {
    return moment == null ? null : moment.atOffset(ZoneOffset.UTC);
  }
}
