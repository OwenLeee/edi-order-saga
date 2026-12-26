package dev.owenlee.edisaga.tools;

/** One word of {@code ./demo expect}: name=5 means exactly 5, name=5+ at least 5. */
record Expected(String name, long number, boolean orMore) {

  static Expected parse(String word) {
    String[] parts = word.split("=", 2);
    if (parts.length != 2) {
      throw new IllegalArgumentException(word + " does not look like name=number");
    }
    boolean orMore = parts[1].endsWith("+");
    String number = orMore ? parts[1].substring(0, parts[1].length() - 1) : parts[1];
    try {
      return new Expected(parts[0], Long.parseLong(number), orMore);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(word + ": " + number + " is not a number");
    }
  }

  boolean fits(long found) {
    return orMore ? found >= number : found == number;
  }
}
