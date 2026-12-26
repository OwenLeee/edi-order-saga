package dev.owenlee.edisaga.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.owenlee.edisaga.contracts.BookShipment;
import dev.owenlee.edisaga.contracts.CancelShipment;
import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.OrderLine;
import dev.owenlee.edisaga.contracts.OrderOutcome;
import dev.owenlee.edisaga.contracts.OrderReceived;
import dev.owenlee.edisaga.contracts.OutcomeStatus;
import dev.owenlee.edisaga.contracts.RawMessage;
import dev.owenlee.edisaga.contracts.ReservationResult;
import dev.owenlee.edisaga.contracts.ReservationStatus;
import dev.owenlee.edisaga.contracts.SetReservation;
import dev.owenlee.edisaga.contracts.ShipmentResult;
import dev.owenlee.edisaga.contracts.ShipmentStatus;
import dev.owenlee.edisaga.contracts.StockLine;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class MessageCodecTest {

  private final MessageCodec codec = new MessageCodec();

  static List<Object> everyBodyType() {
    return List.of(
        new RawMessage("ORDERS:D:01B:UN", "UNH+1+ORDERS:D:01B:UN'\nBGM+220+PO?+77?'A+9'"),
        new OrderReceived(Instant.parse("2026-12-26T18:04:00Z"),
            List.of(new OrderLine(1, "HA-1001", 24), new OrderLine(2, "HA-1002", 5))),
        new SetReservation(List.of(new StockLine("HA-1001", 24))),
        new ReservationResult(ReservationStatus.REFUSED, "not enough stock for HA-1020"),
        new ReservationResult(ReservationStatus.RESERVED, null),
        new BookShipment(List.of(new StockLine("HA-1001", 24))),
        new CancelShipment(Instant.parse("2026-12-26T18:04:00Z")),
        new CancelShipment(null),
        new ShipmentResult(ShipmentStatus.BOOKED, "CR-00000001", Instant.parse("2026-12-26T18:03:59.123Z"), null),
        new ShipmentResult(ShipmentStatus.REFUSED, null, null, "no truck on that day"),
        new OrderOutcome(OutcomeStatus.ACCEPTED, null));
  }

  @ParameterizedTest
  @MethodSource("everyBodyType")
  void everyBodySurvivesWriteThenRead(Object body) {
    Envelope<Object> message = Envelope.of("NORTHLINE", "PO+77'A", 3, "000007-0041", body);

    Envelope<?> back = codec.read(codec.write(message), body.getClass());

    assertThat(back).isEqualTo(message);
    assertThat(back.type()).isEqualTo(body.getClass().getSimpleName());
    assertThat(back.key()).isEqualTo("NORTHLINE:PO+77'A");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "null", "not json", "{}", "[1]", "{\"type\":{}}"})
  void textThatIsNotAMessageHasNoType(String text) {
    assertThat(codec.typeOf(text)).isEmpty();
  }

  @Test
  void theTypeIsKnownWithoutReadingTheRest() {
    assertThat(codec.typeOf(codec.write(Envelope.of("BAYSIDE", "PO-1", 1, "000001-0001", new CancelShipment(null)))))
        .isEqualTo("CancelShipment");
  }

  @Test
  void anUnknownFieldIsIgnored() {
    Envelope<StockLine> message = Envelope.of("BAYSIDE", "PO-1", 1, "000001-0001", new StockLine("HA-1001", 2));
    String json = codec.write(message).replaceFirst("\\{", "{\"addedLater\":{\"x\":1},");

    assertThat(codec.read(json, StockLine.class)).isEqualTo(message);
  }

  @Test
  void readingTheWrongTypeNamesBothTypes() {
    String json = codec.write(Envelope.of("BAYSIDE", "PO-1", 1, "000001-0001", new SetReservation(List.of())));

    assertThatThrownBy(() -> codec.read(json, OrderReceived.class))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("SetReservation")
        .hasMessageContaining("OrderReceived");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "null", "not json", "{}", "{\"type\":\"StockLine\"}"})
  void textThatIsNotAMessageIsRefused(String text) {
    assertThatThrownBy(() -> codec.read(text, StockLine.class)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aNegativeQuantityIsNotAMessage() {
    String json = codec.write(Envelope.of("BAYSIDE", "PO-1", 1, "000001-0001",
        new SetReservation(List.of(new StockLine("HA-1001", 3))))).replace("\"quantity\":3", "\"quantity\":-3");

    assertThatThrownBy(() -> codec.read(json, SetReservation.class)).isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("-3 pieces of HA-1001");
  }
}
