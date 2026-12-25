package dev.owenlee.edisaga.edi;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoUnit;

/** How each retailer writes an order. Everything that differs between them is here. */
public enum RetailerProfile {

  NORTHLINE(Separators.DEFAULT, true, false, false, false),
  /** Orders in cartons, and says how many pieces are in one. */
  BAYSIDE(Separators.DEFAULT, false, true, false, false),
  /** Puts its own article number first and ours in PIA; its cancel date is a day, not a moment. */
  ORCHARD(new Separators(':', '*', '.', '?', '~'), true, false, true, true);

  static final String PIECES = "PCE";
  static final String CARTONS = "CT";

  private static final DateTimeFormatter MINUTE = strict("uuuuMMddHHmm");
  private static final DateTimeFormatter DAY = strict("uuuuMMdd");

  final Separators separators;
  final boolean writesUna;
  final boolean ordersCartons;
  final boolean ourSkuIsInPia;
  private final boolean cancelsAtTheEndOfADay;

  RetailerProfile(Separators separators, boolean writesUna, boolean ordersCartons, boolean ourSkuIsInPia,
                  boolean cancelsAtTheEndOfADay) {
    this.separators = separators;
    this.writesUna = writesUna;
    this.ordersCartons = ordersCartons;
    this.ourSkuIsInPia = ourSkuIsInPia;
    this.cancelsAtTheEndOfADay = cancelsAtTheEndOfADay;
  }

  private static DateTimeFormatter strict(String pattern) {
    return DateTimeFormatter.ofPattern(pattern).withResolverStyle(ResolverStyle.STRICT);
  }

  String unit() {
    return ordersCartons ? CARTONS : PIECES;
  }

  /** Data element 2379: 102 is a day, 203 a minute. */
  String cancelDateFormat() {
    return cancelsAtTheEndOfADay ? "102" : "203";
  }

  Instant readCancelDate(String value) throws DateTimeException {
    return cancelsAtTheEndOfADay
        ? LocalDate.parse(value, DAY).plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC)
        : LocalDateTime.parse(value, MINUTE).toInstant(ZoneOffset.UTC);
  }

  String writeCancelDate(Instant cancelAt) {
    ChronoUnit precision = cancelsAtTheEndOfADay ? ChronoUnit.DAYS : ChronoUnit.MINUTES;
    if (!cancelAt.equals(cancelAt.truncatedTo(precision))) {
      throw new IllegalArgumentException(this + " cannot write the cancel date " + cancelAt);
    }
    return cancelsAtTheEndOfADay
        ? DAY.format(cancelAt.atOffset(ZoneOffset.UTC).minusDays(1))
        : MINUTE.format(cancelAt.atOffset(ZoneOffset.UTC));
  }
}
