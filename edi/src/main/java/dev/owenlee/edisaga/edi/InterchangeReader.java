package dev.owenlee.edisaga.edi;

import io.xlate.edi.stream.EDIInputFactory;
import io.xlate.edi.stream.EDIStreamConstants.Delimiters;
import io.xlate.edi.stream.EDIStreamEvent;
import io.xlate.edi.stream.EDIStreamException;
import io.xlate.edi.stream.EDIStreamReader;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Reads an EDIFACT file message by message; only one message is in memory at a time.
 *
 * <p>StAEDI splits the text into segments. The counts and references are checked here and not by StAEDI, because it
 * takes a message without an end and the next one for a single message, and then the whole file looks wrong.
 */
public final class InterchangeReader {

  /** Signs in the text of one message. Of a longer one only the start is kept, just more than this. */
  public static final int LARGEST_MESSAGE = 500_000;

  /** Signs in one segment. A longer one has lost its end, and the rest of the file must not pile up in memory. */
  private static final int LARGEST_SEGMENT = 50_000;

  /** Signs in the UNB line, which is copied in front of every message. The standard allows a little over 200. */
  private static final int LONGEST_UNB = 1_000;

  /** Signs that we keep of a reference or a type. The standard allows 14 for the one and fewer than 35 for the other. */
  static final int LONGEST_NAME = 35;

  private static final int ENOUGH_FOR_THE_CHARACTER_SET = 200;

  private final EDIStreamReader reader;
  private final Consumer<InboundMessage> onMessage;

  private Separators separators;
  private Segment unb;
  private Interchange interchange;
  private Segment unz;
  private int messages;
  /** The segments of the message we are in; null between two messages. */
  private List<Segment> open;
  /** The text of that message as an interchange of its own, without the end. */
  private StringBuilder alone;
  /** How many segments that message has so far, those we did not keep included. */
  private int segments;

  private InterchangeReader(EDIStreamReader reader, Consumer<InboundMessage> onMessage) {
    this.reader = reader;
    this.onMessage = onMessage;
  }

  /**
   * Calls {@code onMessage} for each message, broken ones included.
   *
   * @throws UnreadableFileException when the file as a whole is wrong. That may only turn out at its end, after
   *                                 messages were handed over, so the caller must be able to undo what it did with them
   */
  public static Interchange read(InputStream file, Consumer<InboundMessage> onMessage) throws UnreadableFileException {
    var input = new DiskErrorsAreNotEdiErrors(new BufferedInputStream(file));
    EDIStreamReader reader;
    try {
      String characterSet = characterSetOf(input).name();
      reader = EDIInputFactory.newFactory().createEDIStreamReader(input, characterSet);
    } catch (EDIStreamException e) {
      throw new UnreadableFileException(FormatError.UNSPECIFIED, "not an EDIFACT file", null, e);
    }
    return new InterchangeReader(reader, onMessage).read();
  }

  /** The same for a text, for example {@link InboundMessage#singleMessageText()}. */
  public static Interchange read(String text, Consumer<InboundMessage> onMessage) throws UnreadableFileException {
    return read(new ByteArrayInputStream(text.getBytes(characterSetOf(text))), onMessage);
  }

  private static Charset characterSetOf(InputStream input) {
    try {
      input.mark(ENOUGH_FOR_THE_CHARACTER_SET);
      String start = new String(input.readNBytes(ENOUGH_FOR_THE_CHARACTER_SET), StandardCharsets.ISO_8859_1);
      input.reset();
      return characterSetOf(start);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Charset characterSetOf(String text) {
    int at = text.indexOf("UNO");
    boolean utf8 = at >= 0 && at < ENOUGH_FOR_THE_CHARACTER_SET && text.length() > at + 3
        && (text.charAt(at + 3) == 'W' || text.charAt(at + 3) == 'Y');
    return utf8 ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1;
  }

  private Interchange read() throws UnreadableFileException {
    for (Segment segment = next(); segment != null; segment = next()) {
      accept(segment);
    }
    if (unz == null) {
      throw unreadable(FormatError.UNSPECIFIED, "the file ends too early");
    }
    return interchange;
  }

  private void accept(Segment segment) throws UnreadableFileException {
    if (unz != null) {
      throw unreadable(FormatError.UNSPECIFIED, "there is more after the end of the interchange");
    }
    if (unb == null) {
      begin(segment);
      return;
    }
    switch (segment.tag()) {
      case "UNH" -> {
        endWithoutUnt();
        open = new ArrayList<>();
        segments = 0;
        alone = new StringBuilder(separators.una()).append(separators.line("UNB", unb.elements()));
        add(segment);
      }
      case "UNZ" -> {
        endWithoutUnt();
        end(segment);
      }
      default -> {
        if (open == null) {
          throw unreadable(FormatError.UNSPECIFIED, "segment " + segment.tag() + " stands outside any message");
        }
        add(segment);
        if (segment.tag().equals("UNT")) {
          handOver(checkUnt(segment));
        }
      }
    }
  }

  /** The segment that goes over the limit is still kept, so that the caller can see that the message is too long. */
  private void add(Segment segment) {
    segments++;
    if (alone.length() <= LARGEST_MESSAGE) {
      open.add(new Segment(segment.tag(), segments, segment.elements()));
      alone.append(separators.line(segment.tag(), segment.elements()));
    }
  }

  private void begin(Segment segment) throws UnreadableFileException {
    if (!segment.tag().equals("UNB")) {
      throw unreadable(FormatError.UNSPECIFIED, "the file does not start with UNB");
    }
    unb = segment;
    interchange = new Interchange(unb.get(2, 1), unb.get(3, 1), unb.get(5, 1));
    if (interchange.sender().isBlank() || interchange.recipient().isBlank()
        || interchange.controlReference().isBlank()) {
      throw unreadable(FormatError.MISSING, "UNB has no sender, no recipient or no control reference");
    }
    if (separators.line("UNB", unb.elements()).stripTrailing().length() > LONGEST_UNB) {
      throw unreadable(FormatError.UNSPECIFIED, "the UNB line has more than " + LONGEST_UNB + " signs");
    }
    if (!unb.get(1, 1).matches("UNO[ABCWY]")) {
      throw unreadable(FormatError.SYNTAX_NOT_SUPPORTED, "character set " + unb.get(1, 1) + " is not supported");
    }
    if (!unb.get(1, 2).matches("[123]")) {
      throw unreadable(FormatError.SYNTAX_NOT_SUPPORTED,
          "syntax version " + unb.get(1, 2) + " is not supported, 3 is");
    }
    if (!unb.get(11, 1).isBlank()) {
      throw unreadable(FormatError.ONLY_A_TEST, "the file is marked as a test, and we would really deliver");
    }
  }

  private void end(Segment segment) throws UnreadableFileException {
    unz = segment;
    if (messages == 0) {
      throw unreadable(FormatError.NO_MESSAGE, "the file holds no message");
    }
    if (!isNumber(unz.get(1, 1), messages)) {
      throw unreadable(FormatError.COUNT_DIFFERS,
          "UNZ counts " + unz.get(1, 1) + " messages, the file holds " + messages);
    }
    if (!unz.get(2, 1).equals(interchange.controlReference())) {
      throw unreadable(FormatError.REFERENCES_DIFFER,
          "UNB says " + interchange.controlReference() + ", UNZ says " + unz.get(2, 1));
    }
  }

  private void endWithoutUnt() {
    if (open != null) {
      handOver(List.of(new FormatError(FormatError.MISSING, segments, 0, 0, "the message has no UNT")));
    }
  }

  private List<FormatError> checkUnt(Segment unt) {
    List<FormatError> errors = new ArrayList<>();
    if (!isNumber(unt.get(1, 1), segments)) {
      errors.add(new FormatError(FormatError.COUNT_DIFFERS, segments, 1, 0,
          "UNT counts " + unt.get(1, 1) + " segments, the message has " + segments));
    }
    if (!unt.get(2, 1).equals(open.getFirst().get(1, 1))) {
      errors.add(new FormatError(FormatError.REFERENCES_DIFFER, segments, 2, 0,
          "UNH says " + open.getFirst().get(1, 1) + ", UNT says " + unt.get(2, 1)));
    }
    return errors;
  }

  private void handOver(List<FormatError> errors) {
    List<Segment> kept = List.copyOf(open);
    open = null;
    messages++;
    Segment unh = kept.getFirst();
    String type = String.join(":", unh.get(2, 1), unh.get(2, 2), unh.get(2, 3), unh.get(2, 4));

    alone.append(separators.line("UNZ", List.of(List.of("1"), List.of(interchange.controlReference()))));

    onMessage.accept(new InboundMessage(messages, FormatError.cut(unh.get(1, 1), LONGEST_NAME),
        FormatError.cut(type, LONGEST_NAME), kept, alone.toString(), errors));
  }

  /** Null at the end of the file. */
  private Segment next() throws UnreadableFileException {
    String tag = null;
    List<List<String>> elements = new ArrayList<>();
    List<String> composite = null;
    int signs = 0;
    try {
      while (reader.hasNext()) {
        EDIStreamEvent event = reader.next();
        switch (event) {
          case START_SEGMENT -> tag = reader.getText();
          case START_COMPOSITE -> {
            signs++;
            composite = new ArrayList<>();
          }
          case END_COMPOSITE -> {
            elements.add(List.copyOf(composite));
            composite = null;
          }
          case ELEMENT_DATA -> {
            signs += reader.getText().length() + 1;
            if (composite != null) {
              composite.add(reader.getText());
            } else {
              elements.add(List.of(reader.getText()));
            }
          }
          case END_SEGMENT -> {
            if (tag.equals("UNA")) {
              tag = null;
              elements.clear();
            } else {
              if (separators == null) {
                separators = separatorsOf(reader.getDelimiters());
              }
              return new Segment(tag, 0, List.copyOf(elements));
            }
          }
          default -> { }    // groups of segments and StAEDI's own findings
        }
        if (signs > LARGEST_SEGMENT) {
          throw unreadable(FormatError.UNSPECIFIED, "a segment does not end within " + LARGEST_SEGMENT + " signs");
        }
      }
      return null;
    } catch (EDIStreamException | IllegalStateException | IllegalArgumentException
             | IndexOutOfBoundsException | java.util.NoSuchElementException e) {
      throw new UnreadableFileException(FormatError.UNSPECIFIED, "cannot be read as EDIFACT: " + e.getMessage(),
          interchange, e);
    }
  }

  private static Separators separatorsOf(Map<String, Character> found) {
    Separators usual = Separators.DEFAULT;
    return new Separators(
        found.getOrDefault(Delimiters.COMPONENT_ELEMENT, usual.component()),
        found.getOrDefault(Delimiters.DATA_ELEMENT, usual.element()),
        found.getOrDefault(Delimiters.DECIMAL, usual.decimal()),
        found.getOrDefault(Delimiters.RELEASE, usual.release()),
        found.getOrDefault(Delimiters.SEGMENT, usual.segment()));
  }

  private static boolean isNumber(String text, int expected) {
    return text.matches("\\d{1,9}") && Integer.parseInt(text) == expected;
  }

  private UnreadableFileException unreadable(String code, String text) {
    return new UnreadableFileException(code, text, interchange, null);
  }

  /** A disk that fails says nothing about the file: let the caller see it as what it is and try again later. */
  private static final class DiskErrorsAreNotEdiErrors extends FilterInputStream {

    DiskErrorsAreNotEdiErrors(InputStream in) {
      super(in);
    }

    @Override
    public int read() {
      try {
        return super.read();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    @Override
    public int read(byte[] buffer, int offset, int length) {
      try {
        return super.read(buffer, offset, length);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
  }
}
