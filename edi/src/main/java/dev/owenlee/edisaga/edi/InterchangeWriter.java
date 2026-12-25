package dev.owenlee.edisaga.edi;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;

/** Writes the envelopes and counts what is inside them. */
final class InterchangeWriter {

  static final String US = "HARBOR";
  private static final DateTimeFormatter UNB_DATE = DateTimeFormatter.ofPattern("uuMMdd").withZone(ZoneOffset.UTC);
  private static final DateTimeFormatter UNB_TIME = DateTimeFormatter.ofPattern("HHmm").withZone(ZoneOffset.UTC);
  private static final DateTimeFormatter MINUTE =
      DateTimeFormatter.ofPattern("uuuuMMddHHmm").withZone(ZoneOffset.UTC);

  private final Separators separators;
  private final String controlReference;
  private final StringBuilder text = new StringBuilder();
  private int messages;
  private int segments;

  InterchangeWriter(Separators separators, boolean withUna, String sender, String recipient,
                    String controlReference, Instant now) {
    this.separators = separators;
    this.controlReference = controlReference;
    if (withUna) {
      text.append(separators.una());
    }
    segment("UNB", of("UNOC", "3"), of(sender, "ZZ"), of(recipient, "ZZ"),
        of(UNB_DATE.format(now), UNB_TIME.format(now)), of(controlReference));
  }

  static List<String> of(String... components) {
    return Arrays.stream(components).map(Separators::printable).toList();
  }

  /** Format 203 of data element 2379. */
  static String minute(Instant moment) {
    return MINUTE.format(moment);
  }

  void startMessage(String... type) {
    messages++;
    segments = 0;
    segment("UNH", of(String.valueOf(messages)), of(type));
  }

  @SafeVarargs
  final void segment(String tag, List<String>... elements) {
    segments++;
    text.append(separators.line(tag, List.of(elements)));
  }

  void endMessage() {
    segment("UNT", of(String.valueOf(segments + 1)), of(String.valueOf(messages)));
  }

  String end() {
    segment("UNZ", of(String.valueOf(messages)), of(controlReference));
    return text.toString();
  }
}
