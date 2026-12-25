package dev.owenlee.edisaga.edi;

import java.util.List;

/**
 * What we say about one message in a CONTRL: taken in when there are no errors, refused otherwise.
 *
 * @param errors without their texts. The CONTRL has no place for them, and the verdicts of a whole file wait in memory
 */
public record MessageVerdict(String reference, String type, List<FormatError> errors) {

  public MessageVerdict {
    errors = errors.stream().map(FormatError::withoutText).toList();
  }
}
