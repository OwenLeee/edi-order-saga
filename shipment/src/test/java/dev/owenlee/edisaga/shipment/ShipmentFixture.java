package dev.owenlee.edisaga.shipment;

import dev.owenlee.edisaga.carrier.CarrierSim;
import dev.owenlee.edisaga.carrier.Faults;
import dev.owenlee.edisaga.contracts.BookShipment;
import dev.owenlee.edisaga.contracts.CancelShipment;
import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.ShipmentResult;
import dev.owenlee.edisaga.contracts.ShipmentStatus;
import dev.owenlee.edisaga.contracts.StockLine;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.messaging.MessageCodec;
import dev.owenlee.edisaga.testing.Containers;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;

/** What the tests of this service share: the running service, a new carrier for each test, and short ways to ask. */
@SpringBootTest
@ActiveProfiles("test")
@Import({Containers.class, BreakableOutbox.Config.class, WatchedCarrier.Config.class})
abstract class ShipmentFixture {

  static final String RETAILER = "NORTHLINE";
  /** Only there to notice a hang. */
  static final Duration LONG = Duration.ofSeconds(60);
  static final List<StockLine> PIECES = List.of(new StockLine("HA-1001", 24), new StockLine("HA-1002", 5));

  @Autowired JdbcClient jdbc;
  @Autowired BreakableOutbox outbox;
  @Autowired WatchedCarrier carrier;
  @Autowired ShipmentHandler handler;
  @Autowired CarrierCheck check;

  @TempDir Path folder;
  CarrierSim sim;

  final MessageCodec codec = new MessageCodec();
  /** A new order number for each test. All its digits are at the end, so that "every 1" chooses it. */
  final String po = "PO-" + UUID.randomUUID().toString().substring(0, 8) + "-1";

  @BeforeEach
  void aNewCarrier() throws Exception {
    sim = CarrierSim.start(0, folder.resolve("journal"));
    faults("delayMs=0");
    carrier.reset(sim.port());
    outbox.failures = 0;
    jdbc.sql("truncate shipment, carrier_check, outbox, processed_message").update();
  }

  @AfterEach
  void closeIt() throws Exception {
    sim.close();
  }

  void faults(String... words) {
    sim.set(Faults.parse(List.of(words)));
  }

  /** Every call makes a message with a new id. */
  Envelope<BookShipment> book(int version) {
    return Envelope.of(RETAILER, po, version, "000007-0041", new BookShipment(PIECES));
  }

  Envelope<CancelShipment> cancel(int version, Instant unlessBookedBy) {
    return Envelope.of(RETAILER, po, version, "000007-0041", new CancelShipment(unlessBookedBy));
  }

  /** Every answer about this test's order, oldest first. */
  List<Envelope<ShipmentResult>> replies() {
    return jdbc.sql("select payload from outbox where topic = ? and message_key = ? order by id")
        .params(Topics.SHIPMENT_REPLIES, RETAILER + ":" + po).query(String.class).list().stream()
        .map(json -> codec.read(json, ShipmentResult.class)).toList();
  }

  /** For example "BOOKED 2". */
  List<String> answers() {
    return replies().stream().map(r -> r.body().status() + " " + r.version()).toList();
  }

  ShipmentResult lastAnswer() {
    return replies().getLast().body();
  }

  /** For example "BOOKED 2". */
  String record() {
    return jdbc.sql("select status || ' ' || version from shipment where po_number = ?").param(po)
        .query(String.class).single();
  }

  static ShipmentResult unavailable(String why) {
    return new ShipmentResult(ShipmentStatus.UNAVAILABLE, null, null, why);
  }
}
