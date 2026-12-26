package dev.owenlee.edisaga.order;

/** What can happen to an open order. "Too late" means after its cancel date. */
enum SagaEvent {
  STOCK_RESERVED, STOCK_RESERVED_TOO_LATE, STOCK_REFUSED, STOCK_RELEASED,
  BOOKED, BOOKED_TOO_LATE, BOOKING_REFUSED, BOOKING_CANCELLED,
  /** No answer from the carrier: it may have done what we asked or not. */
  CARRIER_UNAVAILABLE,
  CANCEL_DATE_PASSED,
  /** Nothing from our own services either. */
  NO_REPLY
}
