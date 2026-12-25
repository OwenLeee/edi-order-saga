package dev.owenlee.edisaga.edi;

import java.util.Optional;

/** The file as a whole is wrong, so none of its messages can be taken in. */
public final class UnreadableFileException extends Exception {

  private final String code;
  private final transient Interchange interchange;

  UnreadableFileException(String code, String message, Interchange interchange, Throwable cause) {
    super(message, cause);
    this.code = code;
    this.interchange = interchange;
  }

  /** One of the codes of data element 0085. */
  public String code() {
    return code;
  }

  /** Empty when not even the envelope could be read. */
  public Optional<Interchange> interchange() {
    return Optional.ofNullable(interchange);
  }
}
