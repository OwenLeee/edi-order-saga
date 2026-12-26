package dev.owenlee.edisaga.order;

import dev.owenlee.edisaga.contracts.BookShipment;
import dev.owenlee.edisaga.contracts.CancelShipment;
import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.OrderLine;
import dev.owenlee.edisaga.contracts.OrderOutcome;
import dev.owenlee.edisaga.contracts.OrderReceived;
import dev.owenlee.edisaga.contracts.OutcomeStatus;
import dev.owenlee.edisaga.contracts.ReservationResult;
import dev.owenlee.edisaga.contracts.SetReservation;
import dev.owenlee.edisaga.contracts.ShipmentResult;
import dev.owenlee.edisaga.contracts.StockLine;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.messaging.Outbox;
import dev.owenlee.edisaga.messaging.ProcessedMessages;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Every decision about the state of an order is made here and nowhere else. {@link Saga} says where an event leads;
 * this class finds out which event it is, and does what belongs to the new state.
 */
@Service
class OrderFlow {

  static final String INBOUND = "order-inbound";
  static final String INVENTORY = "order-inventory";
  static final String SHIPMENT = "order-shipment";

  private static final String NO_TRANSPORT_IN_TIME = "no transport could be booked before the cancel date";

  private final ProcessedMessages processed;
  private final Orders orders;
  private final Outbox outbox;
  private final Duration firstRetry;
  private final Duration longestRetry;
  private final Duration replyDue;

  OrderFlow(ProcessedMessages processed, Orders orders, Outbox outbox,
            @Value("${edisaga.saga.first-retry}") Duration firstRetry,
            @Value("${edisaga.saga.longest-retry}") Duration longestRetry,
            @Value("${edisaga.saga.reply-due}") Duration replyDue) {
    this.processed = processed;
    this.orders = orders;
    this.outbox = outbox;
    this.firstRetry = firstRetry;
    this.longestRetry = longestRetry;
    this.replyDue = replyDue;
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
      end(order, OrderState.REJECTED, "past its cancel date");
    } else {
      enter(order, OrderState.RESERVING, null);
    }
  }

  private void sameAgain(PurchaseOrder order, Envelope<OrderReceived> message) {
    if (!order.state().ended()) {
      orders.awaitAnswer(order.id(), message.ediMessageId());
      orders.note(order.id(), "SAME ORDER AGAIN",
          "message " + message.ediMessageId() + ", answered when the order ends");
    } else {
      answer(order, message.ediMessageId(), outcomeOf(order.state(), order.reason()));
      orders.note(order.id(), "SAME ORDER AGAIN", "message " + message.ediMessageId() + ", same answer again");
    }
  }

  private void otherContent(PurchaseOrder order, Envelope<OrderReceived> message) {
    answer(order, message.ediMessageId(), new OrderOutcome(OutcomeStatus.REJECTED,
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
    ReservationResult result = message.body();
    boolean asked = order.state() == OrderState.RESERVING || order.state() == OrderState.RELEASING;
    if (!asked || order.version() != message.version()) {
      ignoreLateReply(order, message, "inventory said " + result.status());
      return;
    }
    switch (result.status()) {
      case RESERVED -> {
        boolean inTime = Instant.now().isBefore(order.cancelAt());
        orders.note(order.id(), "STOCK RESERVED",
            "command " + message.version() + (inTime ? "" : ", but the cancel date has passed"));
        if (inTime) {
          go(order, SagaEvent.STOCK_RESERVED, null);
        } else {
          go(order, SagaEvent.STOCK_RESERVED_TOO_LATE, NO_TRANSPORT_IN_TIME);
        }
      }
      case REFUSED -> {
        orders.note(order.id(), "STOCK REFUSED", result.reason());
        go(order, SagaEvent.STOCK_REFUSED, result.reason());
      }
      case RELEASED -> {
        orders.note(order.id(), "STOCK RELEASED", "command " + message.version());
        go(order, SagaEvent.STOCK_RELEASED, order.reason());
      }
    }
  }

  @Transactional
  void shipmentReplied(Envelope<ShipmentResult> message) {
    if (!processed.firstTime(SHIPMENT, message.messageId())) {
      return;
    }
    PurchaseOrder order = orders.lock(message.retailer(), message.poNumber()).orElseThrow(() ->
        new IllegalArgumentException("shipment replied about an order that does not exist: " + message.key()));
    ShipmentResult result = message.body();
    boolean asked = order.state() == OrderState.BOOKING || order.state() == OrderState.CANCELLING;
    if (!asked || order.version() != message.version()) {
      ignoreLateReply(order, message, "shipment said " + result.status());
      return;
    }
    switch (result.status()) {
      case BOOKED -> {
        // The time of the booking counts, not ours: the reply may have waited in Kafka while this service was down.
        boolean inTime = !result.bookedAt().isAfter(order.cancelAt());
        orders.note(order.id(), inTime ? "BOOKED" : "BOOKED TOO LATE",
            result.carrierReference() + " at " + result.bookedAt());
        if (inTime) {
          go(order, SagaEvent.BOOKED, null);
        } else {
          go(order, SagaEvent.BOOKED_TOO_LATE, NO_TRANSPORT_IN_TIME);
        }
      }
      case REFUSED -> {
        orders.note(order.id(), "BOOKING REFUSED", result.reason());
        go(order, SagaEvent.BOOKING_REFUSED, "refused by the carrier: " + result.reason());
      }
      case CANCELLED -> {
        orders.note(order.id(), "BOOKING CANCELLED", "command " + message.version());
        go(order, SagaEvent.BOOKING_CANCELLED, order.reason());
      }
      case UNAVAILABLE -> tryLater(order, result.reason());
    }
  }

  private void ignoreLateReply(PurchaseOrder order, Envelope<?> message, String whatWasSaid) {
    orders.note(order.id(), "LATE REPLY IGNORED", whatWasSaid + " to command " + message.version()
        + ", the order is " + order.state() + " at command " + order.version());
  }

  /** No answer is not a no. The carrier may have booked it, so we ask again, for as long as it takes. */
  private void tryLater(PurchaseOrder order, String why) {
    mustStay(order, SagaEvent.CARRIER_UNAVAILABLE);
    Duration pause = pauseAfter(order.tries() + 1);
    orders.retryLater(order.id(), order.tries() + 1, Instant.now().plus(pause));
    orders.note(order.id(), "CARRIER UNAVAILABLE", why + ", next try in " + inWords(pause));
  }

  /** Twice as long each time, up to the longest. */
  private Duration pauseAfter(int tries) {
    Duration pause = firstRetry;
    for (int i = 1; i < tries && pause.compareTo(longestRetry) < 0; i++) {
      pause = pause.multipliedBy(2);
    }
    return pause.compareTo(longestRetry) < 0 ? pause : longestRetry;
  }

  /**
   * Looks at one order under its lock: cancel date, next try, reply overdue. True when it did something. Whoever found
   * the order may have looked before somebody else changed it, so everything is checked again here.
   */
  @Transactional
  boolean lookAgain(long orderId) {
    PurchaseOrder order = orders.lock(orderId).orElseThrow();
    Instant now = Instant.now();
    boolean stopsAtTheDate = Saga.next(order.state(), SagaEvent.CANCEL_DATE_PASSED).isPresent();
    if (stopsAtTheDate && !now.isBefore(order.cancelAt())) {
      orders.note(order.id(), "CANCEL DATE PASSED", "the carrier may have booked it or not");
      go(order, SagaEvent.CANCEL_DATE_PASSED, NO_TRANSPORT_IN_TIME);
      return true;
    }
    if (isDue(order.retryAt(), now)) {
      orders.askedAgain(order.id(), now.plus(replyDue), false);
      send(order);
      orders.note(order.id(), "ASKED AGAIN", "command " + order.version() + ", try " + (order.tries() + 1));
      return true;
    }
    if (isDue(order.replyDueAt(), now)) {
      // Not even our own service has answered. That says nothing about the order, so it never undoes anything.
      mustStay(order, SagaEvent.NO_REPLY);
      orders.askedAgain(order.id(), now.plus(replyDue), true);
      send(order);
      orders.note(order.id(), "NO REPLY", "none for " + inWords(replyDue) + ", asked again, needs a person");
      return true;
    }
    return false;
  }

  private static boolean isDue(Instant moment, Instant now) {
    return moment != null && !moment.isAfter(now);
  }

  private static String inWords(Duration time) {
    boolean minutes = time.toSeconds() >= 60 && time.toSeconds() % 60 == 0;
    return minutes ? time.toMinutes() + " min" : time.toSeconds() + " s";
  }

  private static OrderState next(PurchaseOrder order, SagaEvent event) {
    return Saga.next(order.state(), event).orElseThrow(() -> new IllegalArgumentException(
        "%s %s is %s at command %d, and %s makes no sense there".formatted(order.retailer(), order.poNumber(),
            order.state(), order.version(), event)));
  }

  private static void mustStay(PurchaseOrder order, SagaEvent event) {
    if (next(order, event) != order.state()) {
      throw new IllegalStateException(event + " should not change the state");
    }
  }

  private void go(PurchaseOrder order, SagaEvent event, String reason) {
    OrderState state = next(order, event);
    if (state.ended()) {
      end(order, state, reason);
    } else {
      enter(order, state, reason);
    }
  }

  /** Every open state has a command. Entering the state sends it, with a new version. */
  private void enter(PurchaseOrder before, OrderState state, String reason) {
    PurchaseOrder order = before.in(state, before.version() + 1);
    orders.enter(order, reason, Instant.now().plus(replyDue));
    String asked = send(order);
    String step = switch (state) {
      case RESERVING -> "STOCK REQUESTED";
      case BOOKING -> "BOOKING REQUESTED";
      case CANCELLING -> "CANCELLATION REQUESTED";
      case RELEASING -> "RELEASE REQUESTED";
      case CONFIRMED, REJECTED, CANCELLED -> throw new IllegalArgumentException(state + " has no command");
    };
    orders.note(order.id(), step, asked);
  }

  /**
   * Sends the command that belongs to the state, for the first time or again: the version stays the same, the message
   * id is new. Returns in words what we asked for.
   */
  private String send(PurchaseOrder order) {
    return switch (order.state()) {
      case RESERVING -> {
        List<StockLine> pieces = piecesPerSku(orders.lines(order.id()));
        send(order, Topics.INVENTORY_COMMANDS, new SetReservation(pieces));
        yield inWords(pieces);
      }
      case BOOKING -> {
        List<StockLine> pieces = piecesPerSku(orders.lines(order.id()));
        send(order, Topics.SHIPMENT_COMMANDS, new BookShipment(pieces));
        yield inWords(pieces);
      }
      case CANCELLING -> {
        send(order, Topics.SHIPMENT_COMMANDS, new CancelShipment(order.cancelAt()));
        yield "undo step 2";
      }
      case RELEASING -> {
        send(order, Topics.INVENTORY_COMMANDS, new SetReservation(List.of()));
        yield "undo step 1";
      }
      case CONFIRMED, REJECTED, CANCELLED ->
          throw new IllegalArgumentException(order.state() + " has no command");
    };
  }

  private void send(PurchaseOrder order, String topic, Object command) {
    outbox.add(topic, Envelope.of(order.retailer(), order.poNumber(), order.version(), order.openedBy(), command));
  }

  private static String inWords(List<StockLine> pieces) {
    return pieces.stream().map(line -> line.quantity() + " x " + line.sku()).collect(Collectors.joining(", "));
  }

  /** The order has its final state; everyone who asked for it gets the same answer. */
  private void end(PurchaseOrder order, OrderState state, String reason) {
    orders.enter(order.in(state, order.version()), reason, null);
    OrderOutcome outcome = outcomeOf(state, reason);
    // A retailer can send the same order any number of times while inventory is down.
    List<String> first = List.of();
    int answered = 0;
    for (List<String> waiting = orders.takeAwaitingAnswer(order.id()); !waiting.isEmpty();
         waiting = orders.takeAwaitingAnswer(order.id())) {
      waiting.forEach(ediMessageId -> answer(order, ediMessageId, outcome));
      first = answered == 0 ? waiting.subList(0, Math.min(5, waiting.size())) : first;
      answered += waiting.size();
    }
    orders.note(order.id(), state.name(), (reason == null ? "" : reason + ", ") + "answered "
        + String.join(", ", first) + (answered > first.size() ? " and " + (answered - first.size()) + " more" : ""));
  }

  private void answer(PurchaseOrder order, String ediMessageId, OrderOutcome outcome) {
    outbox.add(Topics.ORDER_OUTCOMES,
        Envelope.of(order.retailer(), order.poNumber(), order.version(), ediMessageId, outcome));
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
