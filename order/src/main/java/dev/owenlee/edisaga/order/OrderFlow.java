package dev.owenlee.edisaga.order;

import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.OrderLine;
import dev.owenlee.edisaga.contracts.OrderOutcome;
import dev.owenlee.edisaga.contracts.OrderReceived;
import dev.owenlee.edisaga.contracts.OutcomeStatus;
import dev.owenlee.edisaga.contracts.ReservationResult;
import dev.owenlee.edisaga.contracts.ReservationStatus;
import dev.owenlee.edisaga.contracts.SetReservation;
import dev.owenlee.edisaga.contracts.StockLine;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.messaging.Outbox;
import dev.owenlee.edisaga.messaging.ProcessedMessages;
import java.time.Instant;
import java.util.List;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Every decision about the state of an order is made here and nowhere else. */
@Service
class OrderFlow {

  static final String INBOUND = "order-inbound";
  static final String INVENTORY = "order-inventory";

  private final ProcessedMessages processed;
  private final Orders orders;
  private final Outbox outbox;

  OrderFlow(ProcessedMessages processed, Orders orders, Outbox outbox) {
    this.processed = processed;
    this.orders = orders;
    this.outbox = outbox;
  }

  @Transactional
  void orderReceived(Envelope<OrderReceived> message) {
    if (!processed.firstTime(INBOUND, message.messageId())) {
      return;
    }
    // The PO is looked up before anything else is checked. Otherwise an order that we accepted yesterday and that is
    // sent again today would be refused for its cancel date.
    boolean isNew = orders.insertIfNew(message);
    PurchaseOrder order = orders.lock(message.retailer(), message.poNumber()).orElseThrow();
    if (isNew) {
      open(order, message);
    } else if (order.contentHash().equals(orders.hash(message.body()))) {
      sameAgain(order, message);
    } else {
      otherContent(order, message);
    }
  }

  private void open(PurchaseOrder order, Envelope<OrderReceived> message) {
    orders.note(order.id(), "ORDER RECEIVED",
        "message " + message.ediMessageId() + ", cancel date " + message.body().cancelAt());
    orders.awaitAnswer(order.id(), message.ediMessageId());
    if (!message.body().cancelAt().isAfter(Instant.now())) {
      end(order, message, OrderState.REJECTED, "past its cancel date");
      return;
    }
    int version = order.version() + 1;
    SetReservation command = new SetReservation(piecesPerSku(message.body().lines()));
    orders.update(order.id(), OrderState.RESERVING, version, null);
    outbox.add(Topics.INVENTORY_COMMANDS, Envelope.of(message.retailer(), message.poNumber(), version,
        message.ediMessageId(), command));
    orders.note(order.id(), "STOCK REQUESTED", command.lines().stream()
        .map(line -> line.quantity() + " x " + line.sku()).collect(Collectors.joining(", ")));
  }

  private void sameAgain(PurchaseOrder order, Envelope<OrderReceived> message) {
    if (order.state() == OrderState.RESERVING) {
      orders.awaitAnswer(order.id(), message.ediMessageId());
      orders.note(order.id(), "SAME ORDER AGAIN",
          "message " + message.ediMessageId() + ", answered when the order ends");
    } else {
      answer(message, message.ediMessageId(), order.version(), outcomeOf(order.state(), order.reason()));
      orders.note(order.id(), "SAME ORDER AGAIN", "message " + message.ediMessageId() + ", same answer again");
    }
  }

  private void otherContent(PurchaseOrder order, Envelope<OrderReceived> message) {
    answer(message, message.ediMessageId(), order.version(), new OrderOutcome(OutcomeStatus.REJECTED,
        "PO " + message.poNumber() + " exists with other content, send a change order instead"));
    orders.note(order.id(), "OTHER CONTENT REFUSED",
        "message " + message.ediMessageId() + ", this order stays as it is");
  }

  @Transactional
  void inventoryReplied(Envelope<ReservationResult> message) {
    if (!processed.firstTime(INVENTORY, message.messageId())) {
      return;
    }
    PurchaseOrder order = orders.lock(message.retailer(), message.poNumber()).orElseThrow(() ->
        new IllegalArgumentException("inventory replied about an order that does not exist: " + message.key()));
    ReservationStatus status = message.body().status();
    boolean expected = order.state() == OrderState.RESERVING && order.version() == message.version();
    if (expected && status == ReservationStatus.RESERVED) {
      orders.note(order.id(), "STOCK RESERVED", "command " + message.version());
      end(order, message, OrderState.CONFIRMED, null);
    } else if (expected && status == ReservationStatus.REFUSED) {
      orders.note(order.id(), "STOCK REFUSED", message.body().reason());
      end(order, message, OrderState.REJECTED, message.body().reason());
    } else {
      orders.note(order.id(), "LATE REPLY IGNORED", "inventory said " + status + " to command " + message.version()
          + ", the order is " + order.state() + " at command " + order.version());
    }
  }

  /** The order has its final state; everyone who asked for it gets the same answer. */
  private void end(PurchaseOrder order, Envelope<?> cause, OrderState state, String reason) {
    orders.update(order.id(), state, order.version(), reason);
    OrderOutcome outcome = outcomeOf(state, reason);
    // A retailer can send the same order any number of times while inventory is down.
    List<String> first = List.of();
    int answered = 0;
    for (List<String> waiting = orders.takeAwaitingAnswer(order.id()); !waiting.isEmpty();
         waiting = orders.takeAwaitingAnswer(order.id())) {
      waiting.forEach(ediMessageId -> answer(cause, ediMessageId, order.version(), outcome));
      first = answered == 0 ? waiting.subList(0, Math.min(5, waiting.size())) : first;
      answered += waiting.size();
    }
    orders.note(order.id(), state.name(), (reason == null ? "" : reason + ", ") + "answered "
        + String.join(", ", first) + (answered > first.size() ? " and " + (answered - first.size()) + " more" : ""));
  }

  private void answer(Envelope<?> about, String ediMessageId, int version, OrderOutcome outcome) {
    outbox.add(Topics.ORDER_OUTCOMES,
        Envelope.of(about.retailer(), about.poNumber(), version, ediMessageId, outcome));
  }

  private static OrderOutcome outcomeOf(OrderState state, String reason) {
    return state == OrderState.CONFIRMED
        ? new OrderOutcome(OutcomeStatus.ACCEPTED, null) : new OrderOutcome(OutcomeStatus.REJECTED, reason);
  }

  /** One line per SKU, sorted by SKU. */
  private static List<StockLine> piecesPerSku(List<OrderLine> lines) {
    TreeMap<String, Long> pieces = new TreeMap<>();
    lines.forEach(line -> pieces.merge(line.sku(), (long) line.quantity(), Long::sum));
    // A sum too large for the message is more than there will ever be in stock, and so is the largest number.
    return pieces.entrySet().stream()
        .map(e -> new StockLine(e.getKey(), (int) Math.min(Integer.MAX_VALUE, e.getValue()))).toList();
  }
}
