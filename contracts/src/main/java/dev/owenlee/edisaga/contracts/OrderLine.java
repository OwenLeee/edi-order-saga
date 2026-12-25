package dev.owenlee.edisaga.contracts;

/** One line of an order. The quantity is in pieces, whatever the retailer wrote. */
public record OrderLine(int lineNumber, String sku, int quantity) {}
