package dev.owenlee.edisaga.tools;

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
import java.util.function.Function;
import java.util.stream.Collectors;

/** Proves that nothing was lost and nothing was done twice. Check 5, the carrier's bookings, comes in stage 2. */
final class Reconcile {

  private Reconcile() {}

  record Result(int number, String text, boolean passed, List<String> details) {}

  static List<Result> check(Facts facts) {
    return List.of(messagesInFiles(facts), ordersOpened(facts), everyOrderEnded(facts), stockAddsUp(facts),
        everyoneIsAnswered(facts), noDeadLetters(facts));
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
        accepted.size(), facts.orders().size(), repeats, facts.orders().size() + repeats), accepted.size() == facts.orders().size() + repeats, wrong);
  }

  private static Result everyOrderEnded(Facts facts) {
    List<String> open = facts.orders().stream()
        .filter(o -> !o.state().equals("CONFIRMED") && !o.state().equals("REJECTED"))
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
    return result(4, "SKUs where starting quantity = available + confirmed: %d of %d".formatted(
        facts.stock().size() - (wrong.size() - unknown.size()), facts.stock().size()), true, wrong);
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
    if (order == null || !(order.state().equals("CONFIRMED") || order.state().equals("REJECTED"))) {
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
