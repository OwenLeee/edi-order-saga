package dev.owenlee.edisaga.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Whose fault is it? Ours means that the message waits, theirs that it ends in the dead letters. */
class ListenerErrorHandlerTest {

  @ParameterizedTest
  @CsvSource({
      "08006, true,  the connection is broken",
      "40001, true,  another transaction was in the way",
      "53300, true,  too many connections",
      "57P01, true,  the database is shutting down",
      "23514, false, the message breaks a rule of the table",
      "22001, false, the message has a value that is too long",
      ",      false, the driver does not say what it is"
  })
  void theStateOfTheDatabaseDecides(String sqlState, boolean ours, String meaning) {
    Exception thrown = new IllegalStateException("the listener failed", new SQLException(meaning, sqlState));

    assertThat(ListenerErrorHandler.isOurFault(thrown)).as(meaning).isEqualTo(ours);
  }
}
