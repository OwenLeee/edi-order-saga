package dev.owenlee.edisaga.edi;

import java.nio.charset.CharsetEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;

/** The signs that split an EDI file, and the one that takes away their meaning. */
record Separators(char component, char element, char decimal, char release, char segment) {

  static final Separators DEFAULT = new Separators(':', '+', '.', '?', '\'');

  /** The UNA line that tells the reader which signs this file uses. */
  String una() {
    return "UNA" + component + element + decimal + release + " " + segment + newLine();
  }

  /** One segment on a line of its own. */
  String line(String tag, List<List<String>> elements) {
    return tag + elements.stream()
        .map(components -> element + components.stream().map(this::escape)
            .collect(Collectors.joining(String.valueOf(component))))
        .collect(Collectors.joining()) + segment + newLine();
  }

  /** Nothing when the newline itself ends a segment: a second one would be a segment without a name. */
  private String newLine() {
    return segment == '\n' ? "" : "\n";
  }

  private String escape(String value) {
    StringBuilder escaped = new StringBuilder(value.length());
    value.chars().forEach(c -> {
      if (c == component || c == element || c == release || c == segment) {
        escaped.append(release);
      }
      escaped.append((char) c);
    });
    return escaped.toString();
  }

  /** Our own files are UNOC, which is ISO 8859-1. Anything that does not fit becomes an underscore. */
  static String printable(String value) {
    CharsetEncoder latin1 = StandardCharsets.ISO_8859_1.newEncoder();
    StringBuilder clean = new StringBuilder(value.length());
    value.codePoints().forEach(c -> clean.append(
        Character.isISOControl(c) || !latin1.canEncode(Character.toString(c)) ? "_" : Character.toString(c)));
    return clean.toString();
  }
}
