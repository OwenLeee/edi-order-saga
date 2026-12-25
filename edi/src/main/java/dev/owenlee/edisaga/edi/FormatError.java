package dev.owenlee.edisaga.edi;

/**
 * Something wrong with a message.
 *
 * @param code      one of the codes of data element 0085, for example 13 for "missing"
 * @param segment   place of the segment, UNH is 1; 0 when the whole message is meant. For a missing segment this is
 *                  the last one before the gap, as the standard defines it
 * @param element   from 1; 0 when the whole segment is meant
 * @param component from 1; 0 when the whole element is meant
 */
public record FormatError(String code, int segment, int element, int component, String text) {

  static final String SYNTAX_NOT_SUPPORTED = "2";
  static final String MALFORMED = "12";
  static final String MISSING = "13";
  static final String NOT_SUPPORTED = "14";
  static final String WRONG_PLACE = "15";
  public static final String UNSPECIFIED = "18";
  static final String ONLY_A_TEST = "25";
  static final String REFERENCES_DIFFER = "28";
  static final String COUNT_DIFFERS = "29";
  static final String NO_MESSAGE = "32";
  static final String TOO_MANY = "35";

  private static final int LONGEST_TEXT = 200;

  /** The text often quotes the file, and a value there can have thousands of signs. */
  public FormatError {
    text = cut(text, LONGEST_TEXT);
  }

  FormatError withoutText() {
    return new FormatError(code, segment, element, component, "");
  }

  /** At most so many chars, and never half of a sign that takes two. */
  static String cut(String text, int longest) {
    if (text.length() <= longest) {
      return text;
    }
    return text.substring(0, Character.isHighSurrogate(text.charAt(longest - 1)) ? longest - 1 : longest);
  }
}
