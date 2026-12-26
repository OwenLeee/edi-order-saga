package dev.owenlee.edisaga.tools;

import dev.owenlee.edisaga.carrier.Booking;
import dev.owenlee.edisaga.tools.Facts.Answer;
import dev.owenlee.edisaga.tools.Facts.ArchivedFile;
import dev.owenlee.edisaga.tools.Facts.Message;
import dev.owenlee.edisaga.tools.Facts.Order;
import dev.owenlee.edisaga.tools.Facts.ReceivedFile;
import dev.owenlee.edisaga.tools.Facts.Stock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Proves that nothing was lost and nothing was done twice. */
final class Reconcile {

  private Reconcile() {}

  record Result(int number, String text, boolean passed, List<String> details) {}

  static List<Result> check(Facts facts) {
    return List.of(messagesInFiles(facts), ordersOpened(facts), everyOrderEnded(facts), stockAddsUp(facts),
        theCarrierAgrees(facts), everyoneIsAnswered(facts), noDeadLetters(facts));
  }

  private static Result messagesInFiles(Facts facts) {
    List<String> wrong = new ArrayList<>();
    if (facts.waiting() > 0) {
      wrong.add(facts.waiting() + " files are in the inbox or not finished yet");
    }
    Map<Long, Long> saved = facts.messages().stream()
        .collect(Collectors.groupingBy(m -> receiptOf(m.id()), Collectors.counting()));
    Map<Long, Integer> inArchive = facts.archive().stream().filter(f -> !f.cameAgain())
        .collect(Collectors.toMap(ArchivedFile::receiptNo, ArchivedFile::messages));
    Set<Long> unknown = new HashSet<>(inArchive.keySet());
    int inFiles = 0;
    for (ReceivedFile file : facts.files()) {
      unknown.remove(file.receiptNo());
      Integer counted = inArchive.get(file.receiptNo());
      if (counted == null) {
        wrong.add("file %06d is not in the archive".formatted(file.receiptNo()));
      } else if (file.takenIn()) {      // the messages of a file that is refused as a whole do not count
        inFiles += counted;
        long inDatabase = saved.getOrDefault(file.receiptNo(), 0L);
        if (counted != inDatabase) {
          wrong.add("file %06d holds %d messages, the database has %d".formatted(file.receiptNo(), counted,
              inDatabase));
        }
      }
    }
    Map<Long, String> read = facts.files().stream()
        .collect(Collectors.toMap(ReceivedFile::receiptNo, ReceivedFile::sha256));
    facts.archive().stream().filter(f -> !f.sha256().equals(read.getOrDefault(f.receiptNo(), f.sha256())))
        .forEach(f -> wrong.add("file %06d in the archive is not the one that was read".formatted(f.receiptNo())));
    unknown.forEach(receipt -> wrong.add("file %06d is in the archive but not in the database".formatted(receipt)));
    long accepted = facts.messages().stream().filter(Message::accepted).count();
    long refused = facts.messages().size() - accepted;
    return result(1, "messages in the files %d, accepted %d + refused %d = %d".formatted(inFiles, accepted, refused,
            accepted + refused),
        inFiles == accepted + refused, wrong);
  }

  private static Result ordersOpened(Facts facts) {
    List<Message> accepted = facts.messages().stream().filter(Message::accepted).toList();
    Set<String> sent = accepted.stream().map(Message::po).collect(Collectors.toSet());
    Set<String> opened = facts.orders().stream().map(Order::po).collect(Collectors.toSet());
    int repeats = accepted.size() - sent.size();
    List<String> wrong = new ArrayList<>();
    sent.stream().filter(po -> !opened.contains(po)).sorted()
        .forEach(po -> wrong.add(po + " was accepted but has no order"));
    opened.stream().filter(po -> !sent.contains(po)).sorted()
        .forEach(po -> wrong.add(po + " is an order that nobody sent"));
    return result(2, "accepted %d, orders opened %d + messages for an existing PO %d = %d".formatted(
        accepted.size(), facts.orders().size(), repeats, facts.orders().size() + repeats),
        accepted.size() == facts.orders().size() + repeats, wrong);
  }

  private static Result everyOrderEnded(Facts facts) {
    List<String> open = facts.orders().stream()
        .filter(o -> !o.ended())
        .map(o -> o.po() + " is " + o.state()).toList();
    return result(3, "orders that have not ended: %d, expected 0".formatted(open.size()), true, open);
  }

  private static Result stockAddsUp(Facts facts) {
    List<String> wrong = new ArrayList<>();
    Map<String, Long> unknown = new HashMap<>(facts.confirmedPieces());
    for (Stock stock : facts.stock()) {
      Long confirmed = unknown.remove(stock.sku());
      long pieces = confirmed == null ? 0 : confirmed;
      if (stock.startingQuantity() != stock.available() + pieces) {
        wrong.add("%s: starting quantity %d, but available %d + confirmed %d = %d".formatted(stock.sku(),
            stock.startingQuantity(), stock.available(), pieces, stock.available() + pieces));
      }
    }
    unknown.forEach((sku, pieces) -> wrong.add(sku + ": " + pieces + " pieces confirmed, but there is no such stock"));
    int right = facts.stock().size() - (wrong.size() - unknown.size());
    List<String> wrongOrders = ordersWithWrongPieces(facts);
    wrong.addAll(wrongOrders);
    return result(4, ("SKUs where starting quantity = available + confirmed: %d of %d; "
        + "ended orders with the wrong pieces set aside: %d, expected 0").formatted(right, facts.stock().size(),
        wrongOrders.size()), true, wrong);
  }

  /** Totals can agree although the pieces of one order are gone. Orders that are still open are left to check 3. */
  private static List<String> ordersWithWrongPieces(Facts facts) {
    List<String> wrong = new ArrayList<>();
    Map<String, Map<String, Long>> held = new TreeMap<>(facts.heldPieces());
    for (Order order : facts.orders()) {
      Map<String, Long> pieces = held.remove(order.po());
      pieces = pieces == null ? Map.of() : pieces;
      Map<String, Long> own = order.state().equals("CONFIRMED")
          ? facts.confirmedOrders().getOrDefault(order.po(), Map.of()) : Map.of();
      if (order.ended() && !pieces.equals(own)) {
        wrong.add("%s is %s and should have pieces %s set aside, but inventory has %s for it".formatted(order.po(),
            order.state(), new TreeMap<>(own), new TreeMap<>(pieces)));
      }
    }
    held.forEach((po, pieces) -> wrong.add(
        "inventory has pieces %s set aside for %s, which is no order of ours".formatted(new TreeMap<>(pieces), po)));
    return wrong;
  }

  /** Our own records of the bookings are not asked: they could be wrong in the same way as the orders. */
  private static Result theCarrierAgrees(Facts facts) {
    List<String> wrong = new ArrayList<>();
    Map<String, String> states = facts.orders().stream().collect(Collectors.toMap(Order::po, Order::state));
    Map<String, List<Booking>> bookings = facts.bookings().stream()
        .collect(Collectors.groupingBy(b -> b.shipTo() + " " + b.poNumber(), TreeMap::new, Collectors.toList()));
    facts.confirmedOrders().keySet().stream().filter(po -> !bookings.containsKey(po)).sorted()
        .forEach(po -> wrong.add(po + " is CONFIRMED, but the carrier has no booking for it"));
    bookings.forEach((po, booked) -> {
      Map<String, Long> ordered = facts.confirmedOrders().get(po);
      if (ordered == null) {
        wrong.add("the carrier has booking %s for %s, which is %s".formatted(booked.getFirst().reference(), po,
            states.getOrDefault(po, "no order of ours")));
        return;
      }
      if (booked.size() > 1) {
        wrong.add("the carrier has " + booked.size() + " bookings for " + po);
      }
      Map<String, Long> carried = booked.getFirst().pieces().entrySet().stream()
          .collect(Collectors.toMap(Map.Entry::getKey, e -> (long) e.getValue()));
      if (!carried.equals(ordered)) {
        wrong.add("%s has pieces %s, but the carrier was asked for %s".formatted(po, new TreeMap<>(ordered),
            new TreeMap<>(carried)));
      }
    });
    return result(5, "confirmed orders %d, active bookings at the carrier %d, the same orders and pieces".formatted(
        facts.confirmedOrders().size(), facts.bookings().size()),
        facts.confirmedOrders().size() == facts.bookings().size(), wrong);
  }

  private static Result everyoneIsAnswered(Facts facts) {
    List<String> wrong = new ArrayList<>();
    Set<Long> contrls = new HashSet<>(facts.contrls());
    for (ReceivedFile file : facts.files()) {
      if (!contrls.remove(file.receiptNo())) {
        wrong.add("file %06d has no CONTRL".formatted(file.receiptNo()));
      }
    }
    contrls.forEach(receipt -> wrong.add("CONTRL-%06d answers a file we never had".formatted(receipt)));

    Map<String, Order> orders = facts.orders().stream().collect(Collectors.toMap(Order::po, Function.identity()));
    Map<String, Answer> answers = facts.answers().stream()
        .collect(Collectors.toMap(a -> a.retailer() + " " + a.ediMessageId(), Function.identity()));
    long accepted = 0;
    for (Message message : facts.messages()) {
      if (!message.accepted()) {
        continue;
      }
      accepted++;
      Answer answer = answers.remove(message.retailer() + " " + message.id());
      if (answer == null) {
        wrong.add("message " + message.id() + " has no ORDRSP");
        continue;
      }
      checkAnswer(message, answer, orders.get(message.po())).ifPresent(wrong::add);
    }
    answers.values().forEach(a -> wrong.add(
        "ORDRSP-" + a.ediMessageId() + " for " + a.retailer() + " answers a message that was not accepted"));
    return result(6, "files %d, CONTRL files %d; accepted messages %d, ORDRSP files %d, each with the right answer"
            .formatted(facts.files().size(), facts.contrls().size(), accepted, facts.answers().size()),
        facts.files().size() == facts.contrls().size() && accepted == facts.answers().size(), wrong);
  }

  /** Text when the answer is wrong. An order that is missing or still open is reported by check 2 or 3. */
  private static Optional<String> checkAnswer(Message message, Answer answer, Order order) {
    if (order == null || !order.ended()) {
      return Optional.empty();
    }
    boolean sameContent = order.content().equals(message.content());
    boolean expected = sameContent && order.state().equals("CONFIRMED");
    if (answer.accepted() == expected) {
      return Optional.empty();
    }
    return Optional.of("message %s was answered '%s', but its order %s is %s%s".formatted(message.id(),
        answer.accepted() ? "accepted" : "not accepted", order.po(), order.state(),
        sameContent ? "" : " with other content"));
  }

  private static Result noDeadLetters(Facts facts) {
    return result(7, "dead letters: %d, expected 0".formatted(facts.deadLetters()), facts.deadLetters() == 0,
        List.of());
  }

  private static Result result(int number, String text, boolean numbersAgree, List<String> wrong) {
    return new Result(number, text, numbersAgree && wrong.isEmpty(), List.copyOf(wrong));
  }

  private static long receiptOf(String ediMessageId) {
    return Long.parseLong(ediMessageId.substring(0, ediMessageId.indexOf('-')));
  }
}
