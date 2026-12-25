package dev.owenlee.edisaga.inventory;

import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.ReservationResult;
import dev.owenlee.edisaga.contracts.ReservationStatus;
import dev.owenlee.edisaga.contracts.SetReservation;
import dev.owenlee.edisaga.contracts.StockLine;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.messaging.Outbox;
import dev.owenlee.edisaga.messaging.ProcessedMessages;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeSet;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Every decision about stock is made here and nowhere else. */
@Service
class ReservationHandler {

  static final String CONSUMER = "inventory";

  private final ProcessedMessages processed;
  private final Reservations reservations;
  private final Outbox outbox;

  ReservationHandler(ProcessedMessages processed, Reservations reservations, Outbox outbox) {
    this.processed = processed;
    this.reservations = reservations;
    this.outbox = outbox;
  }

  /** Makes this order's reservation exactly what the command says, all or nothing, and answers on inventory.replies. */
  @Transactional
  void handle(Envelope<SetReservation> command) {
    String retailer = command.retailer();
    String po = command.poNumber();

    // 1. Kafka may deliver a message twice.
    if (!processed.firstTime(CONSUMER, command.messageId())) {
      return;
    }

    // 2. Another command for the same order waits here until this one is finished.
    Reservation last = reservations.lock(retailer, po);

    // 3. Nobody waits for the answer to an older command. The same version under a new message id means that the
    //    order service missed our answer: it gets the same one, even if we would decide otherwise today.
    if (command.version() < last.version()) {
      return;
    }
    if (command.version() == last.version()) {
      reply(command, new ReservationResult(last.status(), last.reason()));
      return;
    }

    // 4. What the order holds counts too: a SKU that the command no longer names goes back. Sorted, because two orders
    //    that lock the same SKUs in different order can wait for each other for ever.
    Map<String, Integer> wanted = piecesPerSku(command.body().lines());
    Map<String, Integer> held = reservations.held(retailer, po);
    SortedSet<String> skus = new TreeSet<>(wanted.keySet());
    skus.addAll(held.keySet());
    Map<String, Integer> available = reservations.lockStock(skus);

    // 5. One line that is not possible refuses the whole order.
    ReservationResult result = check(wanted, held, available);

    // 6. A refused change leaves the old reservation as it was.
    if (result.status() != ReservationStatus.REFUSED) {
      skus.forEach(sku -> reservations.takeFromStock(sku, wanted.getOrDefault(sku, 0) - held.getOrDefault(sku, 0)));
      reservations.replaceLines(retailer, po, wanted);
    }

    // 7. In the same transaction as the stock: either all of it happened or nothing.
    reservations.save(retailer, po, command.version(), result);
    reply(command, result);
  }

  private static Map<String, Integer> piecesPerSku(List<StockLine> lines) {
    Map<String, Integer> pieces = new LinkedHashMap<>();
    // addExact fails when the sum is too large for an int. A plain sum would become negative and add to the stock.
    lines.forEach(line -> pieces.merge(line.sku(), line.quantity(), Math::addExact));
    return pieces;
  }

  private static ReservationResult check(Map<String, Integer> wanted, Map<String, Integer> held,
                                         Map<String, Integer> available) {
    for (String sku : wanted.keySet()) {
      if (!available.containsKey(sku)) {
        return new ReservationResult(ReservationStatus.REFUSED, "unknown SKU " + sku);
      }
      // The order may keep what it has, so that counts as available to it.
      if (wanted.get(sku) > available.get(sku) + held.getOrDefault(sku, 0)) {
        return new ReservationResult(ReservationStatus.REFUSED, "not enough stock for " + sku);
      }
    }
    boolean nothingLeft = wanted.values().stream().allMatch(quantity -> quantity == 0);
    return new ReservationResult(nothingLeft ? ReservationStatus.RELEASED : ReservationStatus.RESERVED, null);
  }

  private void reply(Envelope<SetReservation> command, ReservationResult result) {
    outbox.add(Topics.INVENTORY_REPLIES, Envelope.of(command.retailer(), command.poNumber(), command.version(),
        command.ediMessageId(), result));
  }
}
