package dev.owenlee.edisaga.contracts;

import java.util.List;

/** Asks for a transport of these pieces to the retailer of the message. One line per SKU, sorted. */
public record BookShipment(List<StockLine> pieces) {}
