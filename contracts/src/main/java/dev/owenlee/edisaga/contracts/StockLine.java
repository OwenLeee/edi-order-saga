package dev.owenlee.edisaga.contracts;

/** A number of pieces of one SKU. */
public record StockLine(String sku, int quantity) {

  public StockLine {
    // Setting aside fewer than no pieces would make stock out of nothing.
    if (quantity < 0) {
      throw new IllegalArgumentException(quantity + " pieces of " + sku + " cannot be");
    }
  }
}
