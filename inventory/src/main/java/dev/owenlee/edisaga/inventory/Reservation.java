package dev.owenlee.edisaga.inventory;

import dev.owenlee.edisaga.contracts.ReservationStatus;

/** The last command handled for an order, and what we answered. */
record Reservation(int version, ReservationStatus status, String reason) {}
