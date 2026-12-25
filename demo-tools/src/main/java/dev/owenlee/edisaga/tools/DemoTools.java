package dev.owenlee.edisaga.tools;

import dev.owenlee.edisaga.edi.RetailerProfile;
import dev.owenlee.edisaga.tools.Databases.Event;
import dev.owenlee.edisaga.tools.Facts.Answer;
import dev.owenlee.edisaga.tools.Facts.Message;
import dev.owenlee.edisaga.tools.Facts.Order;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** The commands behind {@code ./demo}. Exit code 0: fine, 1: something does not add up, 2: wrong use. */
public final class DemoTools {

  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

  private final DataFolder folder = new DataFolder(Path.of(setting("DEMO_DATA", "data")));
  private final String databaseHost = setting("DEMO_POSTGRES", "localhost:57432");
  private final String kafka = setting("DEMO_KAFKA", "localhost:57092");
  private final Duration overdueAfter = Duration.parse(
      "PT" + setting("DEMO_OVERDUE_AFTER", "10m").toUpperCase());

  private DemoTools() {}

  private static String setting(String name, String otherwise) {
    String value = System.getenv(name);
    return value == null || value.isBlank() ? otherwise : value;
  }

  /** What follows the command: {@code --name value} pairs and the rest. */
  private record Arguments(Map<String, String> options, List<String> rest) {

    static Arguments parse(List<String> words, Set<String> known) {
      Map<String, String> options = new HashMap<>();
      List<String> rest = new ArrayList<>();
      for (int i = 0; i < words.size(); i++) {
        String word = words.get(i);
        if (!word.startsWith("--")) {
          rest.add(word);
        } else if (known.contains(word) && i + 1 < words.size()) {
          options.put(word, words.get(++i));
        } else {
          throw new IllegalArgumentException(word + (known.contains(word) ? " needs a value" : " is not an option"));
        }
      }
      return new Arguments(options, rest);
    }

    int number(String name, int otherwise) {
      return options.containsKey(name) ? toNumber(options.get(name)) : otherwise;
    }
  }

  private static int toNumber(String text) {
    try {
      return Integer.parseInt(text);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(text + " is not a number");
    }
  }

  public static void main(String[] args) throws Exception {
    List<String> words = List.of(args);
    String command = words.isEmpty() ? "" : words.getFirst();
    List<String> rest = words.isEmpty() ? words : words.subList(1, words.size());
    try {
      boolean fine = switch (command) {
        case "send" -> new DemoTools().send(Arguments.parse(rest,
            Set.of("--pos", "--bad", "--seed", "--per-file", "--retailer")));
        case "status" -> new DemoTools().status();
        case "show" -> new DemoTools().show(rest);
        case "reconcile" -> new DemoTools().reconcile(Arguments.parse(rest, Set.of("--wait")));
        case "expect" -> new DemoTools().expect(Arguments.parse(rest, Set.of("--wait")));
        default -> throw new IllegalArgumentException("unknown command '" + command + "'");
      };
      System.exit(fine ? 0 : 1);
    } catch (IllegalArgumentException e) {
      System.err.println(e.getMessage());
      System.exit(2);
    }
  }

  private boolean send(Arguments arguments) throws Exception {
    if (!arguments.options().containsKey("--pos") || !arguments.rest().isEmpty()) {
      throw new IllegalArgumentException("say how many orders: send --pos 500");
    }
    int orders = arguments.number("--pos", 0);
    int bad = arguments.number("--bad", 0);
    Optional<RetailerProfile> only = Optional.ofNullable(arguments.options().get("--retailer"))
        .map(name -> RetailerProfile.valueOf(name.toUpperCase()));
    var files = new OrderGenerator(arguments.number("--seed", 1), Instant.now())
        .files(orders, bad, arguments.number("--per-file", 50), only);
    folder.send(files);
    System.out.printf("%d orders, %d of them with a mistake, are in the inbox in %d files%n", orders, bad,
        files.size());
    return true;
  }

  private Map<String, Long> numbers() throws Exception {
    try (Databases databases = new Databases(databaseHost)) {
      var files = databases.files();
      var messages = databases.messages();
      var orders = databases.orders();
      var answers = folder.answers();
      long accepted = messages.stream().filter(Message::accepted).count();
      long confirmed = orders.stream().filter(o -> o.state().equals("CONFIRMED")).count();
      long rejected = orders.stream().filter(o -> o.state().equals("REJECTED")).count();
      long ordrspAccepted = answers.stream().filter(Answer::accepted).count();
      Map<String, Long> numbers = new LinkedHashMap<>();
      numbers.put("files", (long) files.size());
      numbers.put("unreadable", files.stream().filter(f -> !f.takenIn()).count());
      numbers.put("messages", (long) messages.size());
      numbers.put("refused", messages.size() - accepted);
      numbers.put("accepted", accepted);
      numbers.put("orders", (long) orders.size());
      numbers.put("confirmed", confirmed);
      numbers.put("rejected", rejected);
      numbers.put("inProgress", orders.size() - confirmed - rejected);
      numbers.put("overdue", databases.overdue(overdueAfter));
      numbers.put("deadLetters", DeadLetters.count(kafka));
      numbers.put("contrl", (long) folder.contrls().size());
      numbers.put("ordrspAccepted", ordrspAccepted);
      numbers.put("ordrspRejected", answers.size() - ordrspAccepted);
      return numbers;
    }
  }

  private boolean status() throws Exception {
    Map<String, Long> n = numbers();
    System.out.printf("files      files %d   unreadable %d%n", n.get("files"), n.get("unreadable"));
    System.out.printf("messages   messages %d   refused %d   accepted %d%n", n.get("messages"), n.get("refused"),
        n.get("accepted"));
    System.out.printf("orders     orders %d   confirmed %d   rejected %d   inProgress %d%n", n.get("orders"),
        n.get("confirmed"), n.get("rejected"), n.get("inProgress"));
    System.out.printf("answers    contrl %d   ordrspAccepted %d   ordrspRejected %d%n", n.get("contrl"),
        n.get("ordrspAccepted"), n.get("ordrspRejected"));
    System.out.printf("trouble    overdue %d   deadLetters %d%n", n.get("overdue"), n.get("deadLetters"));
    return true;
  }

  private boolean show(List<String> words) throws Exception {
    if (words.size() != 2) {
      throw new IllegalArgumentException("say which order: show NORTHLINE PO-1-00001");
    }
    String retailer = words.get(0).toUpperCase();
    String poNumber = words.get(1);
    try (Databases databases = new Databases(databaseHost)) {
      List<Event> events = new ArrayList<>(databases.gatewayEvents(retailer, poNumber));
      events.addAll(databases.orderEvents(retailer, poNumber));
      if (events.isEmpty()) {
        System.out.println("Nobody has sent " + retailer + " " + poNumber);
        return false;
      }
      String state = databases.orders().stream().filter(o -> o.po().equals(retailer + " " + poNumber))
          .map(Order::state).findFirst().orElse("no order");
      System.out.println(retailer + " " + poNumber + ": " + state + " (times in UTC)");
      events.stream().sorted(Comparator.comparing(Event::at)).forEach(e ->
          System.out.printf("  %s  %-22s %s%n", TIME.format(e.at()), e.step(), e.detail()));
      return true;
    }
  }

  private boolean reconcile(Arguments arguments) throws Exception {
    Duration patience = Duration.ofSeconds(arguments.number("--wait", 120));
    try (Databases databases = new Databases(databaseHost)) {
      Instant start = Instant.now();
      while (folder.waitingInInbox() + databases.unfinished() > 0) {
        if (Duration.between(start, Instant.now()).compareTo(patience) >= 0) {
          System.out.println("Not everything is finished after " + patience.toSeconds() + " seconds");
          break;
        }
        Thread.sleep(500);
      }
      Facts facts = new Facts(folder.waitingInInbox(), folder.messagesInArchive(), databases.files(),
          databases.messages(), databases.orders(), databases.confirmedPieces(), databases.stock(),
          folder.contrls(), folder.answers(), DeadLetters.count(kafka));
      List<Reconcile.Result> results = Reconcile.check(facts);
      for (Reconcile.Result result : results) {
        System.out.printf("%s  %d. %s%n", result.passed() ? "ok  " : "FAIL", result.number(), result.text());
        result.details().stream().limit(5).forEach(detail -> System.out.println("         " + detail));
        if (result.details().size() > 5) {
          System.out.println("         and " + (result.details().size() - 5) + " more");
        }
      }
      long failed = results.stream().filter(r -> !r.passed()).count();
      System.out.println(failed == 0 ? "Everything adds up" : failed + " checks failed");
      return failed == 0;
    }
  }

  private boolean expect(Arguments arguments) throws Exception {
    Map<String, Long> expected = new LinkedHashMap<>();
    for (String word : arguments.rest()) {
      String[] parts = word.split("=", 2);
      if (parts.length != 2) {
        throw new IllegalArgumentException(word + " does not look like name=number");
      }
      expected.put(parts[0], (long) toNumber(parts[1]));
    }
    Instant until = Instant.now().plusSeconds(arguments.number("--wait", 0));
    Map<String, Long> found = numbers();
    for (String name : expected.keySet()) {
      if (!found.containsKey(name)) {
        throw new IllegalArgumentException(name + " is not one of " + found.keySet());
      }
    }
    while (!found.entrySet().containsAll(expected.entrySet()) && Instant.now().isBefore(until)) {
      Thread.sleep(500);
      found = numbers();
    }
    boolean fine = !expected.isEmpty();
    for (var entry : expected.entrySet()) {
      long actual = found.get(entry.getKey());
      boolean same = actual == entry.getValue();
      fine &= same;
      System.out.printf("%s  %s = %d%s%n", same ? "ok  " : "FAIL", entry.getKey(), actual,
          same ? "" : ", expected " + entry.getValue());
    }
    return fine;
  }
}
