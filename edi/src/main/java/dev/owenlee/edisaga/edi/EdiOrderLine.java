package dev.owenlee.edisaga.edi;

/** The quantity is in the retailer's unit. {@code piecesPerUnit} is 1 unless the unit is a carton. */
public record EdiOrderLine(int lineNumber, String sku, int quantity, String unit, int piecesPerUnit) {}
