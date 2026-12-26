package dev.owenlee.edisaga.tools;

import dev.owenlee.edisaga.edi.EdiOrder;
import dev.owenlee.edisaga.edi.EdiOrderLine;
import dev.owenlee.edisaga.edi.OrdersWriter;
import dev.owenlee.edisaga.edi.RetailerProfile;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

/** Makes order files. The same seed gives the same orders, so a run can be repeated. */
final class OrderGenerator {

  private static final String SCARCE = "HA-1020";
  private static final int EVERY = 40;
  private static final int SCARCE_PIECES = 60;

  private final int seed;
  private final Instant now;
  private final Instant cancelAt;

  /** With a cancel date that nobody reaches: the day after tomorrow. */
  OrderGenerator(int seed, Instant now) {
    this(seed, now, now.truncatedTo(ChronoUnit.DAYS).plus(2, ChronoUnit.DAYS));
  }

  OrderGenerator(int seed, Instant now, Instant cancelAt) {
    this.seed = seed;
    this.now = now;
    this.cancelAt = cancelAt;
  }

  /** The first full minute that is at least so many seconds away: our files do not say seconds. */
  static Instant cancelDateIn(int seconds, Instant now, Optional<RetailerProfile> retailer) {
    if (retailer.isEmpty() || retailer.get() == RetailerProfile.ORCHARD) {
      throw new IllegalArgumentException(
          "--cancel-in needs --retailer NORTHLINE or BAYSIDE, because ORCHARD writes whole days");
    }
    if (seconds < 0) {
      throw new IllegalArgumentException("--cancel-in must not be below 0");
    }
    Instant earliest = now.plusSeconds(seconds);
    Instant minute = earliest.truncatedTo(ChronoUnit.MINUTES);
    return minute.equals(earliest) ? minute : minute.plus(1, ChronoUnit.MINUTES);
  }

  record OrderFile(RetailerProfile retailer, String name, String text) {}

  /** What can be wrong with a message. */
  private enum Mistake { NO_CANCEL_DATE, WRONG_LINE_COUNT, UNKNOWN_UNIT, NO_SKU }

  /** Without a retailer the orders are dealt out to all three. {@code bad} of them get a mistake. */
  List<OrderFile> files(int orders, int bad, int perFile, Optional<RetailerProfile> only) {
    if (orders < 1 || perFile < 1 || bad < 0 || bad > orders) {
      throw new IllegalArgumentException("--pos and --per-file must be above 0, --bad between 0 and --pos");
    }
    Map<Integer, Mistake> mistakes = new HashMap<>();
    for (int i = 0; i < bad; i++) {
      mistakes.put(1 + (int) ((i + 0.5) * orders / bad), Mistake.values()[i % Mistake.values().length]);
    }
    Map<RetailerProfile, List<Integer>> numbers = new EnumMap<>(RetailerProfile.class);
    for (int number = 1; number <= orders; number++) {
      RetailerProfile retailer = only.orElse(RetailerProfile.values()[(number - 1) % 3]);
      numbers.computeIfAbsent(retailer, r -> new ArrayList<>()).add(number);
    }
    List<OrderFile> files = new ArrayList<>();
    numbers.forEach((retailer, own) -> {
      for (int from = 0; from < own.size(); from += perFile) {
        List<Integer> inFile = own.subList(from, Math.min(own.size(), from + perFile));
        files.add(file(retailer, 1 + from / perFile, inFile, mistakes));
      }
    });
    return files;
  }

  private OrderFile file(RetailerProfile retailer, int fileNumber, List<Integer> numbers,
                         Map<Integer, Mistake> mistakes) {
    String text = OrdersWriter.write(retailer, retailer.name().charAt(0) + "%d-%04d".formatted(seed, fileNumber),
        now, numbers.stream().map(number -> order(retailer, number)).toList());
    for (int i = 0; i < numbers.size(); i++) {
      Mistake mistake = mistakes.get(numbers.get(i));
      if (mistake != null) {
        text = spoil(text, i + 1, mistake);
      }
    }
    String name = "%s-%d-%04d.edi".formatted(retailer.name().toLowerCase(Locale.ROOT), seed, fileNumber);
    return new OrderFile(retailer, name, text);
  }

  private EdiOrder order(RetailerProfile retailer, int number) {
    Random random = new Random(seed * 1_000_003L + number);
    List<EdiOrderLine> lines = new ArrayList<>();
    int count = 1 + random.nextInt(5);
    for (int line = 1; line <= count; line++) {
      String sku = "HA-" + (1001 + random.nextInt(19));
      lines.add(retailer == RetailerProfile.BAYSIDE
          ? new EdiOrderLine(line, sku, 1 + random.nextInt(2), "CT", random.nextBoolean() ? 12 : 6)
          : new EdiOrderLine(line, sku, 1 + random.nextInt(24), "PCE", 1));
    }
    if (number % EVERY == 0) {
      lines.add(retailer == RetailerProfile.BAYSIDE
          ? new EdiOrderLine(count + 1, SCARCE, SCARCE_PIECES / 12, "CT", 12)
          : new EdiOrderLine(count + 1, SCARCE, SCARCE_PIECES, "PCE", 1));
    }
    return new EdiOrder("PO-%d-%05d".formatted(seed, number), cancelAt, lines);
  }

  /** Puts one mistake into the message at this place in the file. There is one segment per line. */
  private static String spoil(String text, int position, Mistake mistake) {
    List<String> lines = new ArrayList<>(text.lines().toList());
    int start = 0;
    for (int seen = 0; seen < position; start++) {
      if (lines.get(start).startsWith("UNH")) {
        seen++;
      }
    }
    switch (mistake) {
      case NO_CANCEL_DATE -> {
        lines.remove(find(lines, start, "DTM.61:.*"));
        int unt = find(lines, start, "UNT.*");
        String[] parts = lines.get(unt).split("(?<=\\D)(?=\\d)|(?<=\\d)(?=\\D)", 3);
        lines.set(unt, parts[0] + (Integer.parseInt(parts[1]) - 1) + parts[2]);
      }
      case WRONG_LINE_COUNT -> replace(lines, find(lines, start, "CNT.2:.*"), ":", ":9");
      case UNKNOWN_UNIT -> replace(lines, find(lines, start, "QTY.21:.*"), ":(PCE|CT)", ":XXX");
      case NO_SKU -> replace(lines, find(lines, start, ".*HA-\\d+:SA."), "HA-\\d+", "");
    }
    return String.join("\n", lines) + "\n";
  }

  private static int find(List<String> lines, int from, String pattern) {
    for (int i = from; i < lines.size(); i++) {
      if (lines.get(i).matches(pattern)) {
        return i;
      }
    }
    throw new IllegalStateException("no line looks like " + pattern);
  }

  private static void replace(List<String> lines, int at, String pattern, String with) {
    lines.set(at, lines.get(at).replaceFirst(pattern, with));
  }
}
