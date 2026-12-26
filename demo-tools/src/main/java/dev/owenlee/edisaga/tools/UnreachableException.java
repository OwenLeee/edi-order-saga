package dev.owenlee.edisaga.tools;

/** PostgreSQL, Kafka or the carrier is not there. The message is all that people need to see. */
final class UnreachableException extends RuntimeException {

  UnreachableException(String who, Throwable cause) {
    super(who + " cannot be reached. If the system is not running, try ./demo up", cause);
  }
}
