package dev.owenlee.edisaga.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.owenlee.edisaga.edi.EdiOrder;
import dev.owenlee.edisaga.edi.EdiOrderLine;
import dev.owenlee.edisaga.edi.InboundMessage;
import dev.owenlee.edisaga.edi.InterchangeReader;
import dev.owenlee.edisaga.edi.OrdersReader;
import dev.owenlee.edisaga.edi.OrdersResult;
import dev.owenlee.edisaga.edi.RetailerProfile;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OrderGeneratorTest {

  private static final Instant NOW = Instant.parse("2026-12-24T18:02:11Z");

  private static List<OrderGenerator.OrderFile> generate(int orders, int bad, int perFile) {
    return new OrderGenerator(1, NOW).files(orders, bad, perFile, Optional.empty());
  }

  private static List<OrdersResult> read(List<OrderGenerator.OrderFile> files) throws Exception {
    List<OrdersResult> results = new ArrayList<>();
    for (var file : files) {
      List<InboundMessage> messages = new ArrayList<>();
      InterchangeReader.read(file.text(), messages::add);
      messages.forEach(m -> results.add(OrdersReader.read(m, file.retailer())));
    }
    return results;
  }

  @Test
  void theSameSeedGivesTheSameText() {
    assertThat(generate(200, 5, 50)).isEqualTo(generate(200, 5, 50));
    assertThat(new OrderGenerator(2, NOW).files(200, 5, 50, Optional.empty())).isNotEqualTo(generate(200, 5, 50));
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1, 3, 4, 17, 300})
  void exactlyTheAskedNumberIsBroken(int bad) throws Exception {
    List<OrdersResult> results = read(generate(300, bad, 50));

    assertThat(results).hasSize(300);
    assertThat(results.stream().filter(r -> !r.errors().isEmpty())).hasSize(bad)
        .allSatisfy(r -> assertThat(r.errors()).isNotEmpty());
  }

  @Test
  void theFourMistakesAreAllUsed() throws Exception {
    assertThat(read(generate(300, 12, 50)).stream().flatMap(r -> r.errors().stream()).map(e -> e.code()).distinct())
        .containsExactlyInAnyOrder("13", "14", "29");
  }

  @Test
  void ordersLookAsPromised() throws Exception {
    List<EdiOrder> orders = read(generate(500, 0, 50)).stream().map(r -> r.order().orElseThrow()).toList();

    assertThat(orders).extracting(EdiOrder::poNumber).doesNotHaveDuplicates().contains("PO-1-00001", "PO-1-00500");
    assertThat(orders).allSatisfy(order -> {
      assertThat(order.cancelAt()).isEqualTo("2026-12-26T00:00:00Z");
      List<EdiOrderLine> usual = order.lines().stream().filter(l -> !l.sku().equals("HA-1020")).toList();
      assertThat(usual).hasSizeBetween(1, 5)
          .allSatisfy(line -> assertThat(line.quantity() * line.piecesPerUnit()).isBetween(1, 24));
    });
    assertThat(orders.stream().flatMap(o -> o.lines().stream()).filter(l -> l.sku().equals("HA-1020"))
        .map(l -> l.quantity() * l.piecesPerUnit())).as("every 40th order wants 60 of the scarce one")
        .hasSize(12).containsOnly(60);
  }

  @Test
  void filesAreSplitPerRetailer() {
    assertThat(generate(500, 0, 50)).extracting(OrderGenerator.OrderFile::name).doesNotHaveDuplicates().hasSize(12);
    assertThat(new OrderGenerator(1, NOW).files(10, 0, 50, Optional.of(RetailerProfile.BAYSIDE)))
        .singleElement().satisfies(f -> assertThat(f.retailer()).isEqualTo(RetailerProfile.BAYSIDE));
  }

  @Test
  void theCancelDateIsTheFirstFullMinuteFarEnoughAway() throws Exception {
    for (RetailerProfile retailer : List.of(RetailerProfile.NORTHLINE, RetailerProfile.BAYSIDE)) {
      Instant date = OrderGenerator.cancelDateIn(60, NOW, Optional.of(retailer));
      assertThat(date).isEqualTo("2026-12-24T18:04:00Z");
      assertThat(OrderGenerator.cancelDateIn(49, NOW, Optional.of(retailer))).isEqualTo("2026-12-24T18:03:00Z");
      assertThat(OrderGenerator.cancelDateIn(50, NOW, Optional.of(retailer))).isEqualTo("2026-12-24T18:04:00Z");

      assertThat(read(new OrderGenerator(1, NOW, date).files(10, 0, 50, Optional.of(retailer))))
          .hasSize(10).allSatisfy(r -> assertThat(r.order().orElseThrow().cancelAt()).isEqualTo(date));
    }
  }

  @Test
  void aRetailerThatWritesWholeDaysCannotHaveACancelDateSoon() {
    for (Optional<RetailerProfile> retailer : List.of(Optional.of(RetailerProfile.ORCHARD),
        Optional.<RetailerProfile>empty())) {
      assertThatThrownBy(() -> OrderGenerator.cancelDateIn(60, NOW, retailer))
          .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("NORTHLINE or BAYSIDE");
    }
  }
}
