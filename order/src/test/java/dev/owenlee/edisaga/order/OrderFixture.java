package dev.owenlee.edisaga.order;

import dev.owenlee.edisaga.contracts.BookShipment;
import dev.owenlee.edisaga.contracts.CancelShipment;
import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.OrderLine;
import dev.owenlee.edisaga.contracts.OrderOutcome;
import dev.owenlee.edisaga.contracts.OrderReceived;
import dev.owenlee.edisaga.contracts.OutcomeStatus;
import dev.owenlee.edisaga.contracts.ReservationResult;
import dev.owenlee.edisaga.contracts.ReservationStatus;
import dev.owenlee.edisaga.contracts.SetReservation;
import dev.owenlee.edisaga.contracts.ShipmentResult;
import dev.owenlee.edisaga.contracts.ShipmentStatus;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.messaging.MessageCodec;
import dev.owenlee.edisaga.testing.Containers;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

/** What the tests of this service share: the running service, the messages it gets, and short ways to look at it. */
@SpringBootTest
@ActiveProfiles("test")
@Import(Containers.class)
abstract class OrderFixture {

  static final String PO = "PO-1-00023";
  /** Only there to notice a hang. */
  static final Duration LONG = Duration.ofSeconds(60);
  static final Instant TOMORROW = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES);
  static final OrderReceived ORDER = new OrderReceived(TOMORROW, List.of(new OrderLine(1, "HA-1001", 24)));
  static final ReservationResult RESERVED = new ReservationResult(ReservationStatus.RESERVED, null);
  static final ReservationResult RELEASED = new ReservationResult(ReservationStatus.RELEASED, null);
  static final ReservationResult REFUSED =
      new ReservationResult(ReservationStatus.REFUSED, "not enough stock for HA-1020");
  static final ShipmentResult UNAVAILABLE =
      new ShipmentResult(ShipmentStatus.UNAVAILABLE, null, null, "no answer within 2 s");
  static final ShipmentResult CANCELLED = new ShipmentResult(ShipmentStatus.CANCELLED, null, null, null);
  static final OrderOutcome ACCEPTED = new OrderOutcome(OutcomeStatus.ACCEPTED, null);

  @Autowired OrderFlow flow;
  @Autowired JdbcClient jdbc;
  @Autowired KafkaTemplate<String, String> kafka;
  @Autowired PlatformTransactionManager transactions;

  final MessageCodec codec = new MessageCodec();

  @BeforeEach
  void clean() {
    jdbc.sql("truncate purchase_order, awaiting_answer, timeline, outbox, processed_message cascade").update();
  }

  static Envelope<OrderReceived> order(String ediMessageId, OrderReceived body) {
    return Envelope.of("NORTHLINE", PO, 0, ediMessageId, body);
  }

  static Envelope<ReservationResult> reply(int version, ReservationResult result) {
    return Envelope.of("NORTHLINE", PO, version, "000001-0001", result);
  }

  static Envelope<ShipmentResult> reply(int version, ShipmentResult result) {
    return Envelope.of("NORTHLINE", PO, version, "000001-0001", result);
  }

  static ShipmentResult booked(Instant at) {
    return new ShipmentResult(ShipmentStatus.BOOKED, "CR-00000001", at, null);
  }

  static ShipmentResult refused(String reason) {
    return new ShipmentResult(ShipmentStatus.REFUSED, null, null, reason);
  }

  static OrderOutcome notAccepted(String reason) {
    return new OrderOutcome(OutcomeStatus.REJECTED, reason);
  }

  <T> List<Envelope<T>> sent(String topic, Class<T> type) {
    return jdbc.sql("select payload from outbox where topic = ? order by id").param(topic).query(String.class).list()
        .stream().filter(json -> codec.typeOf(json).equals(type.getSimpleName()))
        .map(json -> codec.read(json, type)).toList();
  }

  List<Envelope<SetReservation>> stockCommands() {
    return sent(Topics.INVENTORY_COMMANDS, SetReservation.class);
  }

  List<Envelope<BookShipment>> bookings() {
    return sent(Topics.SHIPMENT_COMMANDS, BookShipment.class);
  }

  List<Envelope<CancelShipment>> cancellations() {
    return sent(Topics.SHIPMENT_COMMANDS, CancelShipment.class);
  }

  /** Type and version of every command, in the order in which they were sent, for example "BookShipment 2". */
  List<String> commands() {
    return jdbc.sql("select payload from outbox where topic in (?, ?) order by id")
        .params(Topics.INVENTORY_COMMANDS, Topics.SHIPMENT_COMMANDS).query(String.class).list().stream()
        .map(json -> codec.typeOf(json) + " " + json.replaceFirst("(?s).*\"version\":(\\d+).*", "$1")).toList();
  }

  List<Envelope<OrderOutcome>> outcomes() {
    return sent(Topics.ORDER_OUTCOMES, OrderOutcome.class);
  }

  /** State and version of each order, for example "CONFIRMED 2". */
  List<String> orders() {
    return jdbc.sql("select state || ' ' || version from purchase_order order by id").query(String.class).list();
  }

  long orderId() {
    return jdbc.sql("select id from purchase_order").query(Long.class).single();
  }

  /** The order waits for the carrier. */
  void bookingOrder() {
    flow.orderReceived(order("000001-0001", ORDER));
    flow.inventoryReplied(reply(1, RESERVED));
  }

  void set(String columns) {
    jdbc.sql("update purchase_order set " + columns).update();
  }

  /** The next look of the watch. */
  boolean lookAgain() {
    return flow.lookAgain(orderId());
  }

  boolean needsAttention() {
    return jdbc.sql("select needs_attention_since is not null from purchase_order").query(Boolean.class).single();
  }

  /** "STEP: detail", oldest first. */
  List<String> timeline() {
    return jdbc.sql("select step || ': ' || detail from timeline order by id").query(String.class).list();
  }

  /** The order has ended, and nothing is due for it any more. */
  boolean nothingIsDue() {
    return jdbc.sql("""
            select tries = 0 and retry_at is null and reply_due_at is null and needs_attention_since is null
            from purchase_order""").query(Boolean.class).single();
  }
}
