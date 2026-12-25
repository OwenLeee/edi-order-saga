package dev.owenlee.edisaga.edi;

import static dev.owenlee.edisaga.edi.InterchangeWriter.of;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Writes a CONTRL: our answer to a file, message by message. */
public final class ContrlWriter {

  private static final String TAKEN_IN = "7";
  private static final String REFUSED = "4";

  private ContrlWriter() {}

  /** With a {@code fileError} the whole file is refused and the messages are left out. */
  public static String write(Interchange answered, String ourReference, Instant now, Optional<String> fileError,
                             List<MessageVerdict> messages) {
    var writer = new InterchangeWriter(Separators.DEFAULT, true, InterchangeWriter.US, answered.sender(),
        ourReference, now);
    writer.startMessage("CONTRL", "D", "3", "UN");
    List<String> reference = of(answered.controlReference());
    List<String> sender = of(answered.sender(), "ZZ");
    List<String> recipient = of(answered.recipient(), "ZZ");
    if (fileError.isPresent()) {
      writer.segment("UCI", reference, sender, recipient, of(REFUSED), of(fileError.get()));
    } else {
      writer.segment("UCI", reference, sender, recipient, of(TAKEN_IN));
      messages.forEach(message -> write(writer, message));
    }
    writer.endMessage();
    return writer.end();
  }

  private static void write(InterchangeWriter writer, MessageVerdict message) {
    List<String> reference = of(message.reference());
    List<String> type = of(message.type().split(":", -1));
    if (message.errors().isEmpty()) {
      writer.segment("UCM", reference, type, of(TAKEN_IN));
      return;
    }
    Optional<FormatError> wholeMessage = message.errors().stream().filter(e -> e.segment() == 0).findFirst();
    if (wholeMessage.isPresent()) {
      writer.segment("UCM", reference, type, of(REFUSED), of(wholeMessage.get().code()));
    } else {
      writer.segment("UCM", reference, type, of(REFUSED));
    }
    int segmentWithElements = 0;
    for (FormatError error : message.errors()) {
      if (error.segment() == 0) {
        continue;
      }
      List<String> segment = of(String.valueOf(error.segment()));
      if (error.element() == 0) {
        writer.segment("UCS", segment, of(error.code()));
        segmentWithElements = 0;
        continue;
      }
      if (segmentWithElements != error.segment()) {
        writer.segment("UCS", segment);
        segmentWithElements = error.segment();
      }
      // The standard counts the tag as position 1, so the first element is 2.
      String element = String.valueOf(error.element() + 1);
      writer.segment("UCD", of(error.code()), error.component() == 0
          ? of(element) : of(element, String.valueOf(error.component())));
    }
  }
}
