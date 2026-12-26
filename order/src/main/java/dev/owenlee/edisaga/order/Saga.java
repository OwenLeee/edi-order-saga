package dev.owenlee.edisaga.order;

import static dev.owenlee.edisaga.order.OrderState.BOOKING;
import static dev.owenlee.edisaga.order.OrderState.CANCELLED;
import static dev.owenlee.edisaga.order.OrderState.CANCELLING;
import static dev.owenlee.edisaga.order.OrderState.CONFIRMED;
import static dev.owenlee.edisaga.order.OrderState.REJECTED;
import static dev.owenlee.edisaga.order.OrderState.RELEASING;
import static dev.owenlee.edisaga.order.OrderState.RESERVING;

import java.util.Map;
import java.util.Optional;

/**
 * Where an order goes from here. This table is the whole Saga: first the stock, then the transport, and back again in
 * the opposite order when something cannot be done.
 */
final class Saga {

  private static final Map<OrderState, Map<SagaEvent, OrderState>> TABLE = Map.of(
      RESERVING, Map.of(
          SagaEvent.STOCK_RESERVED, BOOKING,
          SagaEvent.STOCK_RESERVED_TOO_LATE, RELEASING,
          SagaEvent.STOCK_REFUSED, REJECTED,
          SagaEvent.NO_REPLY, RESERVING),
      BOOKING, Map.of(
          SagaEvent.BOOKED, CONFIRMED,
          SagaEvent.BOOKED_TOO_LATE, CANCELLING,
          SagaEvent.CANCEL_DATE_PASSED, CANCELLING,
          SagaEvent.BOOKING_REFUSED, RELEASING,
          SagaEvent.CARRIER_UNAVAILABLE, BOOKING,
          SagaEvent.NO_REPLY, BOOKING),
      CANCELLING, Map.of(
          SagaEvent.BOOKING_CANCELLED, RELEASING,
          SagaEvent.BOOKED, CONFIRMED,             // it was booked in time after all, so there is nothing to undo
          SagaEvent.CARRIER_UNAVAILABLE, CANCELLING,
          SagaEvent.NO_REPLY, CANCELLING),
      RELEASING, Map.of(
          SagaEvent.STOCK_RELEASED, CANCELLED,
          SagaEvent.NO_REPLY, RELEASING));

  private Saga() {}

  /** Empty when this cannot happen in this state. */
  static Optional<OrderState> next(OrderState state, SagaEvent event) {
    return Optional.ofNullable(TABLE.getOrDefault(state, Map.of()).get(event));
  }
}
