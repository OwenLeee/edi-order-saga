package dev.owenlee.edisaga.order;

/** The first four wait for a reply. The others are ends: nothing leads out of them. */
enum OrderState {
  RESERVING, BOOKING, CANCELLING, RELEASING, CONFIRMED, REJECTED, CANCELLED;

  boolean ended() {
    return this == CONFIRMED || this == REJECTED || this == CANCELLED;
  }
}
