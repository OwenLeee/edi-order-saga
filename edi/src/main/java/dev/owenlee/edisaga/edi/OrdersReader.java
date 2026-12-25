package dev.owenlee.edisaga.edi;

import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Turns an ORDERS message into an order, or into the list of everything that is wrong with it. */
public final class OrdersReader {

  static final String TYPE = "ORDERS:D:01B:UN";
  private static final int LONGEST_NAME = InterchangeReader.LONGEST_NAME;
  /** Of one message. Whoever makes more has one mistake in a program, not a thousand in an order. */
  private static final int MOST_MISTAKES = 1_000;

  private final RetailerProfile retailer;
  private final List<Segment> segments;
  private final List<FormatError> errors;

  private OrdersReader(InboundMessage message, RetailerProfile retailer) {
    this.retailer = retailer;
    this.segments = message.segments();
    this.errors = new ArrayList<>(message.errors());
  }

  public static OrdersResult read(InboundMessage message, RetailerProfile retailer) {
    return new OrdersReader(message, retailer).read(message);
  }

  /**
   * The order in the text that is passed on for a message, see {@link InboundMessage#singleMessageText()}. Empty when
   * there is none.
   */
  public static Optional<EdiOrder> readAgain(String singleMessage, RetailerProfile retailer) {
    List<InboundMessage> messages = new ArrayList<>();
    try {
      InterchangeReader.read(singleMessage, messages::add);
    } catch (UnreadableFileException e) {
      return Optional.empty();
    }
    return messages.size() == 1 ? read(messages.getFirst(), retailer).order() : Optional.empty();
  }

  private OrdersResult read(InboundMessage message) {
    String reference = segments.getFirst().get(1, 1);
    if (reference.isBlank()) {
      error(FormatError.MISSING, segments.getFirst(), 1, 0, "the message has no reference");
    } else if (!isName(reference)) {
      error(FormatError.MALFORMED, segments.getFirst(), 1, 0, notAName("reference"));
    }
    if (!message.type().equals(TYPE)) {
      error(FormatError.NOT_SUPPORTED, segments.getFirst(), 2, 0, message.type() + " is not supported, " + TYPE + " is");
      return result(null, null, List.of());
    }
    int firstLine = indexOfFirst("LIN", 0, segments.size());
    int endOfHeader = firstLine >= 0 ? firstLine : endOfLines(0);
    String poNumber = readPoNumber(endOfHeader);
    Instant cancelAt = readCancelDate(endOfHeader);
    List<EdiOrderLine> lines = readLines(firstLine, endOfHeader);
    checkLineCount();
    checkNoLineAfterTheEnd();
    return result(poNumber, cancelAt, lines);
  }

  private OrdersResult result(String poNumber, Instant cancelAt, List<EdiOrderLine> lines) {
    errors.sort(Comparator.comparingInt(FormatError::segment).thenComparingInt(FormatError::element)
        .thenComparingInt(FormatError::component));
    Optional<EdiOrder> order = errors.isEmpty()
        ? Optional.of(new EdiOrder(poNumber, cancelAt, List.copyOf(lines))) : Optional.empty();
    return new OrdersResult(Optional.ofNullable(poNumber), order, List.copyOf(errors));
  }

  private String readPoNumber(int endOfHeader) {
    int at = indexOfFirst("BGM", 0, endOfHeader);
    if (at < 0) {
      missingAfter(segments.getFirst(), "the message has no BGM, so no PO number");
      return null;
    }
    Segment bgm = segments.get(at);
    String function = bgm.get(3, 1);
    if (!function.isEmpty() && !function.equals("9")) {
      error(FormatError.MALFORMED, bgm, 3, 1, "function " + function + " is not a new order (9)");
    }
    String poNumber = readName(bgm, 2, 1, "PO number");
    if (poNumber != null && !poNumber.equals(Separators.printable(poNumber))) {
      error(FormatError.MALFORMED, bgm, 2, 1, "our answer has no signs for the PO number " + poNumber);
      return null;
    }
    return poNumber;
  }

  private Instant readCancelDate(int endOfHeader) {
    onlyOne(segments.subList(0, endOfHeader), "DTM", "61", "cancel date");
    int lastDate = Math.max(0, indexOfFirst("BGM", 0, endOfHeader));
    for (int i = 0; i < endOfHeader; i++) {
      Segment dtm = segments.get(i);
      if (!dtm.tag().equals("DTM")) {
        continue;
      }
      lastDate = i;
      if (!dtm.get(1, 1).equals("61")) {
        continue;
      }
      if (dtm.get(1, 2).isBlank()) {
        error(FormatError.MISSING, dtm, 1, 2, "the cancel date is empty");
        return null;
      }
      if (!dtm.get(1, 3).equals(retailer.cancelDateFormat())) {
        error(FormatError.MALFORMED, dtm, 1, 3,
            "the cancel date must have format " + retailer.cancelDateFormat() + ", not " + dtm.get(1, 3));
        return null;
      }
      try {
        return retailer.readCancelDate(dtm.get(1, 2));
      } catch (DateTimeException e) {
        error(FormatError.MALFORMED, dtm, 1, 2, dtm.get(1, 2) + " is not a date");
        return null;
      }
    }
    missingAfter(segments.get(lastDate), "the message has no cancel date (DTM+61)");
    return null;
  }

  private List<EdiOrderLine> readLines(int firstLine, int endOfHeader) {
    if (firstLine < 0) {
      missingAfter(segments.get(Math.max(0, endOfHeader - 1)), "the order has no line (LIN)");
      return List.of();
    }
    List<EdiOrderLine> lines = new ArrayList<>();
    Set<Integer> numbers = new HashSet<>();
    int end = endOfLines(firstLine);
    for (int from = firstLine; from < end; ) {
      int next = indexOfFirst("LIN", from + 1, end);
      int to = next < 0 ? end : next;
      EdiOrderLine line = readLine(segments.subList(from, to));
      if (line != null) {
        if (!numbers.add(line.lineNumber())) {
          error(FormatError.MALFORMED, segments.get(from), 1, 1, "line " + line.lineNumber() + " is there twice");
        }
        lines.add(line);
      }
      from = to;
    }
    return lines;
  }

  /** Null when something is wrong with the line. */
  private EdiOrderLine readLine(List<Segment> line) {
    int errorsBefore = errors.size();
    Segment lin = line.getFirst();
    int number = readNumber(lin, 1, 1, "line number");
    String sku = readSku(line);

    int quantity = 0;
    int piecesPerUnit = 1;
    onlyOne(line, "QTY", "21", "quantity");
    Segment ordered = find(line, "QTY", "21");
    if (ordered == null) {
      missingAfter(lin, "line " + lin.get(1, 1) + " has no quantity (QTY+21)");
    } else {
      quantity = readNumber(ordered, 1, 2, "quantity");
      String unit = ordered.get(1, 3);
      if (!unit.equals(retailer.unit())) {
        error(FormatError.NOT_SUPPORTED, ordered, 1, 3,
            "unknown unit '" + unit + "', " + retailer + " orders in " + retailer.unit());
      }
      if (retailer.ordersCartons) {
        onlyOne(line, "QTY", "52", "number of pieces in a carton");
        Segment perCarton = find(line, "QTY", "52");
        if (perCarton == null) {
          missingAfter(ordered, "line " + lin.get(1, 1) + " does not say how many pieces are in a carton (QTY+52)");
        } else {
          piecesPerUnit = readNumber(perCarton, 1, 2, "number of pieces in a carton");
        }
      }
      if ((long) quantity * piecesPerUnit > Integer.MAX_VALUE) {
        error(FormatError.MALFORMED, ordered, 1, 2, "the quantity is too large");
      }
    }
    return errors.size() > errorsBefore ? null
        : new EdiOrderLine(number, sku, quantity, retailer.unit(), piecesPerUnit);
  }

  private String readSku(List<Segment> line) {
    Segment lin = line.getFirst();
    if (retailer.ourSkuIsInPia) {
      Segment pia = find(line, "PIA", "5");
      if (pia == null) {
        missingAfter(lin, "line " + lin.get(1, 1) + " does not have our article number (PIA+5)");
        return null;
      }
      return readOurSku(pia, 2);
    }
    return readOurSku(lin, 3);
  }

  /** SA marks the supplier's article number, which is ours. */
  private String readOurSku(Segment segment, int element) {
    if (!segment.get(element, 1).isBlank() && !segment.get(element, 2).equals("SA")) {
      error(FormatError.MISSING, segment, element, 1,
          segment.get(element, 1) + " is not marked as our article number (SA)");
      return null;
    }
    return readName(segment, element, 1, "article number");
  }

  private void checkLineCount() {
    Segment cnt = find(segments, "CNT", "2");
    long lines = segments.stream().filter(s -> s.tag().equals("LIN")).count();
    if (cnt != null && !cnt.get(1, 2).equals(String.valueOf(lines))) {
      error(FormatError.COUNT_DIFFERS, cnt, 1, 2,
          "CNT counts " + cnt.get(1, 2) + " lines, the order has " + lines);
    }
  }

  /** UNS says that the lines are over. We would not read a later one, so the retailer must know. */
  private void checkNoLineAfterTheEnd() {
    int uns = indexOfFirst("UNS", 0, segments.size());
    int late = uns < 0 ? -1 : indexOfFirst("LIN", uns, segments.size());
    if (late >= 0) {
      error(FormatError.WRONG_PLACE, segments.get(late), 0, 0, "there is a line after the end of the lines (UNS)");
    }
  }

  /** We cannot know which of two is meant. */
  private void onlyOne(List<Segment> part, String tag, String qualifier, String what) {
    part.stream().filter(s -> s.tag().equals(tag) && s.get(1, 1).equals(qualifier)).skip(1).findFirst()
        .ifPresent(second -> error(FormatError.TOO_MANY, second, 0, 0, "there is more than one " + what));
  }

  private String readName(Segment segment, int element, int component, String what) {
    String value = segment.get(element, component);
    if (value.isBlank()) {
      error(FormatError.MISSING, segment, element, component, "the " + what + " is missing");
      return null;
    }
    if (!isName(value)) {
      error(FormatError.MALFORMED, segment, element, component, notAName(what));
      return null;
    }
    return value;
  }

  private static boolean isName(String value) {
    return value.length() <= LONGEST_NAME && value.chars().noneMatch(Character::isISOControl);
  }

  private static String notAName(String what) {
    return "the " + what + " is longer than " + LONGEST_NAME + " characters or holds unprintable ones";
  }

  /** 0 when it is wrong. */
  private int readNumber(Segment segment, int element, int component, String what) {
    String value = segment.get(element, component);
    if (value.isBlank()) {
      error(FormatError.MISSING, segment, element, component, "the " + what + " is missing");
      return 0;
    }
    if (!value.matches("[0-9]{1,9}") || Integer.parseInt(value) == 0) {
      error(FormatError.MALFORMED, segment, element, component,
          "the " + what + " must be a whole number above 0, not " + value);
      return 0;
    }
    return Integer.parseInt(value);
  }

  /** Index of the segment after the last order line: UNS, or UNT when there is no UNS. */
  private int endOfLines(int from) {
    int uns = indexOfFirst("UNS", from, segments.size());
    int unt = indexOfFirst("UNT", from, segments.size());
    return uns >= 0 ? uns : unt >= 0 ? unt : segments.size();
  }

  private int indexOfFirst(String tag, int from, int to) {
    for (int i = from; i < to; i++) {
      if (segments.get(i).tag().equals(tag)) {
        return i;
      }
    }
    return -1;
  }

  private static Segment find(List<Segment> segments, String tag, String qualifier) {
    return segments.stream().filter(s -> s.tag().equals(tag) && s.get(1, 1).equals(qualifier)).findFirst()
        .orElse(null);
  }

  private void missingAfter(Segment segment, String text) {
    error(FormatError.MISSING, segment, 0, 0, text);
  }

  private void error(String code, Segment segment, int element, int component, String text) {
    if (errors.size() < MOST_MISTAKES) {
      errors.add(new FormatError(code, segment.position(), element, component, text));
    }
  }
}
