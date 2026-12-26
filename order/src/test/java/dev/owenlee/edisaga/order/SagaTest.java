package dev.owenlee.edisaga.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class SagaTest {

  /** Written down once more, and not taken from the class: what is not here must be empty. */
  private static final Map<String, OrderState> EXPECTED = Map.ofEntries(
      Map.entry("RESERVING STOCK_RESERVED", OrderState.BOOKING),
      Map.entry("RESERVING STOCK_RESERVED_TOO_LATE", OrderState.RELEASING),
      Map.entry("RESERVING STOCK_REFUSED", OrderState.REJECTED),
      Map.entry("BOOKING BOOKED", OrderState.CONFIRMED),
      Map.entry("BOOKING BOOKED_TOO_LATE", OrderState.CANCELLING),
      Map.entry("BOOKING CANCEL_DATE_PASSED", OrderState.CANCELLING),
      Map.entry("BOOKING BOOKING_REFUSED", OrderState.RELEASING),
      Map.entry("CANCELLING BOOKING_CANCELLED", OrderState.RELEASING),
      Map.entry("CANCELLING BOOKED", OrderState.CONFIRMED),
      Map.entry("RELEASING STOCK_RELEASED", OrderState.CANCELLED),
      Map.entry("BOOKING CARRIER_UNAVAILABLE", OrderState.BOOKING),
      Map.entry("CANCELLING CARRIER_UNAVAILABLE", OrderState.CANCELLING),
      Map.entry("RESERVING NO_REPLY", OrderState.RESERVING),
      Map.entry("BOOKING NO_REPLY", OrderState.BOOKING),
      Map.entry("CANCELLING NO_REPLY", OrderState.CANCELLING),
      Map.entry("RELEASING NO_REPLY", OrderState.RELEASING));

  @Test
  void everyPairOfStateAndEventLeadsWhereItShouldOrNowhere() {
    Map<String, OrderState> found = new TreeMap<>();
    for (OrderState state : OrderState.values()) {
      for (SagaEvent event : SagaEvent.values()) {
        Saga.next(state, event).ifPresent(next -> found.put(state + " " + event, next));
      }
    }
    assertThat(found).containsExactlyInAnyOrderEntriesOf(EXPECTED);
  }

  @ParameterizedTest
  @EnumSource
  void everyOpenStateCanEndAndNothingLeadsOutOfAnEnd(OrderState start) {
    Set<OrderState> reached = EnumSet.of(start);
    boolean more = true;
    while (more) {
      more = false;
      for (OrderState state : Set.copyOf(reached)) {
        for (SagaEvent event : SagaEvent.values()) {
          more |= Saga.next(state, event).map(reached::add).orElse(false);
        }
      }
    }
    if (start.ended()) {
      assertThat(reached).containsExactly(start);
    } else {
      assertThat(reached).anyMatch(OrderState::ended);
    }
  }

  @Test
  void theFourOpenStates() {
    assertThat(Arrays.stream(OrderState.values()).filter(state -> !state.ended())).containsExactly(
        OrderState.RESERVING, OrderState.BOOKING, OrderState.CANCELLING, OrderState.RELEASING);
  }
}
