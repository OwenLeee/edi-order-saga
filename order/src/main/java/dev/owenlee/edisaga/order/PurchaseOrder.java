package dev.owenlee.edisaga.order;

/** What {@link OrderFlow} needs to know about an order to decide. */
record PurchaseOrder(long id, OrderState state, String contentHash, int version, String reason) {}
