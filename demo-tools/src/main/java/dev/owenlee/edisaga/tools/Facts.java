package dev.owenlee.edisaga.tools;

import dev.owenlee.edisaga.carrier.Booking;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Everything reconcile compares, from independent places: the archived files, the answer files, the databases of the
 * services, and the carrier itself.
 *
 * @param waiting         files in the inbox, and files that were moved out of it but are not finished
 * @param confirmedPieces pieces per SKU in CONFIRMED orders, from the order database
 * @param confirmedOrders pieces per SKU of each CONFIRMED order, by {@link Order#po()}
 * @param heldPieces      pieces per SKU that inventory has set aside for each order, by {@link Order#po()}
 * @param bookings        what the carrier says it has
 * @param contrls         receipt numbers of the CONTRL files in the outbox folders
 */
record Facts(int waiting, List<ArchivedFile> archive, List<ReceivedFile> files,
             List<Message> messages, List<Order> orders, Map<String, Long> confirmedPieces,
             Map<String, Map<String, Long>> confirmedOrders, Map<String, Map<String, Long>> heldPieces,
             List<Booking> bookings, List<Stock> stock, List<Long> contrls, List<Answer> answers, long deadLetters) {

  private static final Set<String> ENDS = Set.of("CONFIRMED", "REJECTED", "CANCELLED");

  /**
   * @param cameAgain a file that we had already, kept in a folder of its own
   * @param messages  counted in the file itself
   */
  record ArchivedFile(long receiptNo, boolean cameAgain, String sha256, int messages) {}

  /** @param sha256 of what was read */
  record ReceivedFile(long receiptNo, String retailer, boolean takenIn, String sha256) {}

  /** @param content what the message was translated to; null when it was refused */
  record Message(String id, String retailer, String poNumber, boolean accepted, String content) {

    String po() {
      return retailer + " " + poNumber;
    }
  }

  record Order(String retailer, String poNumber, String state, String content) {

    String po() {
      return retailer + " " + poNumber;
    }

    boolean ended() {
      return ENDS.contains(state);
    }
  }

  record Stock(String sku, int startingQuantity, int available) {}

  /** An ORDRSP file. */
  record Answer(String retailer, String ediMessageId, boolean accepted) {}
}
