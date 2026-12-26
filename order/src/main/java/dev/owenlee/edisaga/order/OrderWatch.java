package dev.owenlee.edisaga.order;

import dev.owenlee.edisaga.messaging.ListenerErrorHandler;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Finds the orders for which it is time: the cancel date has passed, the next try is due, or a reply is overdue. */
@Component
class OrderWatch {

  private static final Logger log = LoggerFactory.getLogger(OrderWatch.class);
  private static final int BATCH = 500;
  private static final int NAMED = 5;
  private static final Duration PAUSE_AFTER_TROUBLE = Duration.ofMinutes(1);
  /** More are not remembered. They are only tried more often then, and still hold up nobody. */
  private static final int LEFT_ALONE_AT_MOST = 10_000;

  private final Orders orders;
  private final OrderFlow flow;
  /** Orders that cannot be handled, and when to try again. */
  private final Map<Long, Instant> leftAlone = new ConcurrentHashMap<>();

  OrderWatch(Orders orders, OrderFlow flow) {
    this.orders = orders;
    this.flow = flow;
  }

  /** Looks at every order that is due, each in a transaction of its own. Returns how many it acted on. */
  int check() {
    leftAlone.values().removeIf(until -> until.isBefore(Instant.now()));
    int acted = 0;
    int failed = 0;
    List<Long> firstFailed = new ArrayList<>();
    RuntimeException firstError = null;
    List<Long> due;
    // On to the last one, so that no number of orders that cannot be handled can hide a good one behind them.
    for (long after = 0; !(due = orders.due(after, BATCH)).isEmpty(); after = due.getLast()) {
      for (long id : due) {
        if (leftAlone.containsKey(id)) {
          continue;
        }
        try {
          acted += flow.lookAgain(id) ? 1 : 0;
        } catch (RuntimeException e) {
          if (ListenerErrorHandler.isOurFault(e)) {
            throw e;      // nothing is wrong with this order, and the next one would fail just the same
          }
          failed++;
          firstError = firstError == null ? e : firstError;
          if (firstFailed.size() < NAMED) {
            firstFailed.add(id);
          }
          if (leftAlone.size() < LEFT_ALONE_AT_MOST) {
            leftAlone.put(id, Instant.now().plus(PAUSE_AFTER_TROUBLE));
          }
        }
      }
    }
    if (failed > 0) {
      log.error("{} orders cannot be handled and are left alone for a minute, the first ids are {}. This is the first"
          + " error", failed, firstFailed, firstError);
    }
    return acted;
  }

  /** Orders that wait for a reply for too long are in the log until it comes. */
  void report() {
    Orders.Marked marked = orders.needAttention();
    if (marked.number() > 0) {
      log.error("{} orders need attention because a reply is overdue, waiting longest are {}", marked.number(),
          marked.longest());
    }
  }
}
