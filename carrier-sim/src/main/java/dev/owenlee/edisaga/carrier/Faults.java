package dev.owenlee.edisaga.carrier;

import java.math.BigInteger;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How the carrier misbehaves. "Every N" means the orders whose PO number ends with a multiple of N, so that it is
 * always the same ones; 0 is never.
 *
 * @param delayMs         every answer takes this long
 * @param refuseEvery     no truck for these
 * @param ignoreEvery     the booking request is neither carried out nor answered
 * @param answerLateEvery books at once, but the first answer comes after 10 s
 * @param bookLateEvery   goes on working until 5 s after it said "not found" to the cancellation, then books
 * @param failCancels     so many cancellations of each key fail first
 * @param failAll         503 to every booking, cancellation and list
 */
public record Faults(int delayMs, int refuseEvery, int ignoreEvery, int answerLateEvery, int bookLateEvery,
                     int failCancels, boolean failAll) {

  public static final Faults NONE = new Faults(50, 0, 0, 0, 0, 0, false);

  private static final List<String> NAMES = List.of("delayMs", "refuseEvery", "ignoreEvery", "answerLateEvery",
      "bookLateEvery", "failCancels", "failAll");
  private static final Pattern LAST_DIGITS = Pattern.compile("(\\d+)\\D*$");

  /**
   * "normal", or name=value ...; what is not named is as in {@link #NONE}. IllegalArgumentException names what is
   * wrong.
   */
  public static Faults parse(List<String> words) {
    if (words.equals(List.of("normal"))) {
      return NONE;
    }
    if (words.isEmpty()) {
      throw new IllegalArgumentException("say normal, or name=value with one of " + NAMES);
    }
    Faults faults = NONE;
    for (String word : words) {
      String[] parts = word.split("=", 2);
      if (parts.length != 2) {
        throw new IllegalArgumentException(word + " does not look like name=value");
      }
      faults = faults.with(parts[0], parts[1]);
    }
    return faults;
  }

  private Faults with(String name, String value) {
    return switch (name) {
      case "delayMs" -> new Faults(number(name, value), refuseEvery, ignoreEvery, answerLateEvery, bookLateEvery,
          failCancels, failAll);
      case "refuseEvery" -> new Faults(delayMs, number(name, value), ignoreEvery, answerLateEvery, bookLateEvery,
          failCancels, failAll);
      case "ignoreEvery" -> new Faults(delayMs, refuseEvery, number(name, value), answerLateEvery, bookLateEvery,
          failCancels, failAll);
      case "answerLateEvery" -> new Faults(delayMs, refuseEvery, ignoreEvery, number(name, value), bookLateEvery,
          failCancels, failAll);
      case "bookLateEvery" -> new Faults(delayMs, refuseEvery, ignoreEvery, answerLateEvery, number(name, value),
          failCancels, failAll);
      case "failCancels" -> new Faults(delayMs, refuseEvery, ignoreEvery, answerLateEvery, bookLateEvery,
          number(name, value), failAll);
      case "failAll" -> new Faults(delayMs, refuseEvery, ignoreEvery, answerLateEvery, bookLateEvery, failCancels,
          yesOrNo(name, value));
      default -> throw new IllegalArgumentException(name + " is not one of " + NAMES);
    };
  }

  private static int number(String name, String value) {
    try {
      return Integer.parseUnsignedInt(value);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(name + "=" + value + ": " + value + " is not a number from 0 on");
    }
  }

  private static boolean yesOrNo(String name, String value) {
    if (value.equals("true") || value.equals("false")) {
      return value.equals("true");
    }
    throw new IllegalArgumentException(name + "=" + value + ": say true or false");
  }

  static boolean chosen(int every, String poNumber) {
    Matcher digits = LAST_DIGITS.matcher(poNumber);
    return every > 0 && digits.find()
        && new BigInteger(digits.group(1)).mod(BigInteger.valueOf(every)).signum() == 0;
  }
}
