package dev.owenlee.edisaga.contracts;

import java.util.List;

/** The whole reservation of an order after this command, one line per SKU. It sets, it does not add. */
public record SetReservation(List<StockLine> lines) {}
