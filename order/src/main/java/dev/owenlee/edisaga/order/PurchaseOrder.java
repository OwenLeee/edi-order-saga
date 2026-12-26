package dev.owenlee.edisaga.order;

import java.time.Instant;

/**
 * What {@link OrderFlow} needs to know about an order to decide.
 *
 * @param openedBy   the EDI message that opened it
 * @param version    number of the last command sent for it
 * @param reason     why it was not accepted, or will not be
 * @param tries      how often the carrier gave no answer to that command
 * @param retryAt    when the command is sent again because of that; null while we wait for a reply
 * @param replyDueAt when the reply should be there at the latest; null while we wait for the next try
 */
record PurchaseOrder(long id, String retailer, String poNumber, OrderState state, Instant cancelAt,
                     String contentHash, String openedBy, int version, String reason, int tries, Instant retryAt,
                     Instant replyDueAt) {

  PurchaseOrder in(OrderState state, int version) {
    return new PurchaseOrder(id, retailer, poNumber, state, cancelAt, contentHash, openedBy, version, reason, tries,
        retryAt, replyDueAt);
  }
}
