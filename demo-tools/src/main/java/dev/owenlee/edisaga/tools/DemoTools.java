package dev.owenlee.edisaga.tools;

import dev.owenlee.edisaga.carrier.CarrierControl;
import dev.owenlee.edisaga.carrier.Faults;
import dev.owenlee.edisaga.carrier.Numbers;
import dev.owenlee.edisaga.edi.RetailerProfile;
import dev.owenlee.edisaga.tools.Databases.Event;
import dev.owenlee.edisaga.tools.Facts.Answer;
import dev.owenlee.edisaga.tools.Facts.Message;
import dev.owenlee.edisaga.tools.Facts.Order;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** The commands behind {@code ./demo}. Exit code 0: fine, 1: something does not add up, 2: wrong use. */
public final class DemoTools {

  private static final DateTimeFormatter TIME =
      DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

  private final DataFolder folder = new DataFolder(Path.of(setting("DEMO_DATA", "data")));
  private final String databaseHost = setting("DEMO_POSTGRES", "localhost:27432");
  private final DeadLetters deadLetters = new DeadLetters(setting("DEMO_KAFKA", "localhost:27092"));
  private final CarrierControl carrier = new CarrierControl(
      URI.create(setting("DEMO_CARRIER", "http://localhost:8080")));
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
            Set.of("--pos", "--bad", "--seed", "--per-file", "--retailer", "--cancel-in")));
        case "status" -> new DemoTools().status();
        case "show" -> new DemoTools().show(rest);
        case "reconcile" -> new DemoTools().reconcile(Arguments.parse(rest, Set.of("--wait")));
        case "expect" -> new DemoTools().expect(Arguments.parse(rest, Set.of("--wait")));
        case "carrier" -> new DemoTools().carrier(rest);
        case "dead-letters" -> new DemoTools().deadLetters(rest);
        default -> throw new IllegalArgumentException("unknown command '" + command + "'");
      };
      System.exit(fine ? 0 : 1);
    } catch (IllegalArgumentException e) {
      System.err.println(e.getMessage());
      System.exit(2);
    } catch (UnreachableException e) {
      System.err.println(e.getMessage());
      System.exit(1);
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
    Instant now = Instant.now();
    int seed = arguments.number("--seed", 1);
    Optional<Instant> cancelAt = arguments.options().containsKey("--cancel-in")
        ? Optional.of(OrderGenerator.cancelDateIn(arguments.number("--cancel-in", 0), now, only)) : Optional.empty();
    var files = cancelAt.map(date -> new OrderGenerator(seed, now, date)).orElseGet(() -> new OrderGenerator(seed, now))
        .files(orders, bad, arguments.number("--per-file", 50), only);
    folder.send(files);
    System.out.printf("%d orders, %d of them with a mistake, are in the inbox in %d files%n", orders, bad,
        files.size());
    cancelAt.ifPresent(date -> System.out.println("Their cancel date is " + date));
    return true;
  }

  private interface Question<T> {
    T ask() throws Exception;
  }

  /** Empty when there is no answer soon, whatever the reason. The rest should be shown all the same. */
  private static <T> CompletableFuture<Optional<T>> soon(Question<T> question) {
    return CompletableFuture.supplyAsync(() -> {
      try {
        return Optional.of(question.ask());
      } catch (Exception e) {
        return Optional.<T>empty();
      }
    }, task -> Thread.ofVirtual().start(task)).completeOnTimeout(Optional.empty(), 6, TimeUnit.SECONDS);
  }

  /** Every number that status shows and expect compares. -1 when the carrier or Kafka cannot be reached. */
  private Map<String, Long> numbers() throws Exception {
    var dead = soon(() -> deadLetters.count(Duration.ofSeconds(4)));
    var carried = soon(carrier::numbers);
    try (Databases databases = new Databases(databaseHost)) {
      var files = databases.files();
      var messages = databases.messages();
      var orders = databases.orders();
      var answers = folder.answers();
      Map<String, Long> states = orders.stream()
          .collect(Collectors.groupingBy(Order::state, Collectors.counting()));
      long accepted = messages.stream().filter(Message::accepted).count();
      long ordrspAccepted = answers.stream().filter(Answer::accepted).count();
      Map<String, Long> numbers = new LinkedHashMap<>();
      numbers.put("files", (long) files.size());
      numbers.put("unreadable", files.stream().filter(f -> !f.takenIn()).count());
      numbers.put("messages", (long) messages.size());
      numbers.put("refused", messages.size() - accepted);
      numbers.put("accepted", accepted);
      numbers.put("orders", (long) orders.size());
      for (String state : List.of("CONFIRMED", "REJECTED", "CANCELLED", "RESERVING", "BOOKING", "CANCELLING",
          "RELEASING")) {
        numbers.put(state.toLowerCase(Locale.ROOT), states.getOrDefault(state, 0L));
      }
      numbers.put("inProgress", orders.stream().filter(o -> !o.ended()).count());
      numbers.put("shipmentsBooked", databases.shipmentsBooked());
      Optional<Numbers> atTheCarrier = carried.join();
      numbers.put("carrierBookings", atTheCarrier.map(Numbers::activeBookings).orElse(-1L));
      numbers.put("carrierRepeats", atTheCarrier.map(Numbers::repeatedRequests).orElse(-1L));
      numbers.put("carrierLate", atTheCarrier.map(Numbers::lateBookings).orElse(-1L));
      numbers.put("carrierFailedCancels", atTheCarrier.map(Numbers::failedCancels).orElse(-1L));
      numbers.put("overdue", databases.overdue(overdueAfter));
      numbers.put("needsAttention", databases.needAttention());
      numbers.put("deadLetters", dead.join().orElse(-1L));
      numbers.put("contrl", (long) folder.contrls().size());
      numbers.put("ordrspAccepted", ordrspAccepted);
      numbers.put("ordrspRejected", answers.size() - ordrspAccepted);
      return numbers;
    }
  }

  private static void line(String title, Map<String, Long> numbers, String... names) {
    System.out.printf("%-10s %s%n", title, Arrays.stream(names).map(name -> name + " " + numbers.get(name))
        .collect(Collectors.joining("   ")));
  }

  private boolean status() throws Exception {
    Map<String, Long> n = numbers();
    line("files", n, "files", "unreadable");
    line("messages", n, "messages", "refused", "accepted");
    line("orders", n, "orders", "confirmed", "rejected", "cancelled", "inProgress");
    line("on the way", n, "reserving", "booking", "cancelling", "releasing");
    line("transport", n, "shipmentsBooked", "carrierBookings", "carrierRepeats", "carrierLate",
        "carrierFailedCancels");
    line("answers", n, "contrl", "ordrspAccepted", "ordrspRejected");
    line("trouble", n, "overdue", "needsAttention", "deadLetters");
    if (n.get("needsAttention") > 0) {
      try (Databases databases = new Databases(databaseHost)) {
        databases.firstThatNeedAttention().forEach(order -> System.out.println("           " + order));
      }
    }
    if (n.get("carrierBookings") < 0) {
      System.out.println("The carrier cannot be reached, so its numbers are not known");
    }
    if (n.get("deadLetters") < 0) {
      System.out.println("Kafka cannot be reached, so the number of dead letters is not known");
    }
    return true;
  }

  private static <T> T theCarrier(Supplier<T> question) {
    try {
      return question.get();
    } catch (UncheckedIOException e) {
      throw new UnreachableException("The carrier", e);
    }
  }

  private boolean carrier(List<String> words) {
    if (!words.isEmpty()) {
      Faults faults = Faults.parse(words);
      theCarrier(() -> {
        carrier.set(faults);
        return faults;
      });
    }
    System.out.println(theCarrier(carrier::faults));
    System.out.println(theCarrier(carrier::numbers));
    return true;
  }

  private boolean deadLetters(List<String> words) throws Exception {
    if (words.isEmpty()) {
      long number = deadLetters.list(message -> System.out.printf("%s  %s  %s%n    %s%n", message.topic(),
          message.key(), message.at(), message.error()));
      System.out.println(number + " dead letters");
    } else if (words.equals(List.of("resend"))) {
      System.out.println(deadLetters.resend() + " dead letters are back in the topic they came from");
    } else {
      throw new IllegalArgumentException("say dead-letters, or dead-letters resend");
    }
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
    Duration patience = Duration.ofSeconds(arguments.number("--wait", 300));
    try (Databases databases = new Databases(databaseHost)) {
      Instant start = Instant.now();
      while (folder.waiting() + databases.unfinished() > 0) {
        if (Duration.between(start, Instant.now()).compareTo(patience) >= 0) {
          System.out.println("Not everything is finished after " + patience.toSeconds() + " seconds");
          break;
        }
        Thread.sleep(500);
      }
      List<Reconcile.Result> results = CarrierPatience.check(world(databases, start.plus(patience)));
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

  private CarrierPatience.World world(Databases databases, Instant until) {
    return new CarrierPatience.World() {
      @Override
      public Facts read() throws Exception {
        return facts(databases);
      }

      @Override
      public Instant now() {
        return Instant.now();
      }

      @Override
      public boolean waitForComparisonAfter(Instant moment) throws Exception {
        System.out.println("The carrier has other bookings than we have orders, waiting for the next comparison");
        while (!databases.comparedWithTheCarrierAfter(moment)) {
          if (!Instant.now().isBefore(until)) {
            System.out.println("No comparison got through in time, so this may still go away");
            return false;
          }
          Thread.sleep(500);
        }
        return true;
      }
    };
  }

  private Facts facts(Databases databases) throws Exception {
    return new Facts(folder.waiting(), folder.archive(), databases.files(), databases.messages(),
        databases.orders(), databases.confirmedPieces(), databases.confirmedOrders(), databases.heldPieces(),
        theCarrier(carrier::bookings), databases.stock(), folder.contrls(), folder.answers(),
        deadLetters.count(Duration.ofSeconds(30)));
  }

  private boolean expect(Arguments arguments) throws Exception {
    List<Expected> expected = arguments.rest().stream().map(Expected::parse).toList();
    Instant until = Instant.now().plusSeconds(arguments.number("--wait", 0));
    Map<String, Long> found = numbers();
    for (Expected one : expected) {
      if (!found.containsKey(one.name())) {
        throw new IllegalArgumentException(one.name() + " is not one of " + found.keySet());
      }
    }
    while (!allFit(expected, found) && Instant.now().isBefore(until)) {
      Thread.sleep(500);
      found = numbers();
    }
    for (Expected one : expected) {
      long actual = found.get(one.name());
      System.out.printf("%s  %s = %d%s%n", one.fits(actual) ? "ok  " : "FAIL", one.name(), actual,
          one.fits(actual) ? "" : ", expected " + one.number() + (one.orMore() ? " or more" : ""));
    }
    return !expected.isEmpty() && allFit(expected, found);
  }

  private static boolean allFit(List<Expected> expected, Map<String, Long> found) {
    return expected.stream().allMatch(one -> one.fits(found.get(one.name())));
  }
}
