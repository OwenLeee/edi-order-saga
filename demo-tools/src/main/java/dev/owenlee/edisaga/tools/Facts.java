package dev.owenlee.edisaga.tools;

import java.util.List;
import java.util.Map;

/**
 * Everything reconcile compares, from five independent places: the archived files, the answer files, and the
 * databases of the three services.
 *
 * @param messagesInArchive messages per receipt number, counted in the archived files
 * @param confirmedPieces   pieces per SKU in CONFIRMED orders, from the order database
 * @param contrls           receipt numbers of the CONTRL files in the outbox folders
 */
record Facts(int waitingInInbox, Map<Long, Integer> messagesInArchive, List<ReceivedFile> files,
             List<Message> messages, List<Order> orders, Map<String, Long> confirmedPieces, List<Stock> stock,
             List<Long> contrls, List<Answer> answers, long deadLetters) {

  record ReceivedFile(long receiptNo, String retailer, boolean takenIn) {}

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
  }

  record Stock(String sku, int startingQuantity, int available) {}

  /** An ORDRSP file. */
  record Answer(String retailer, String ediMessageId, boolean accepted) {}
}
