package dev.owenlee.edisaga.messaging;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.kafka.listener.ConsumerAwareRecordRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.util.backoff.FixedBackOff;

/**
 * What happens when a listener throws. It depends on whose fault it is.
 *
 * <p>Our own database cannot be reached: the message is fine, so it waits in place for as long as it takes. The
 * consumer keeps polling between the tries, otherwise Kafka would take it for dead.
 *
 * <p>Anything else: three tries, then the message goes to the dead letters and the next one is handled.
 */
public class ListenerErrorHandler extends DefaultErrorHandler {

  private static final Set<String> SQL_STATES_OF_AN_UNREACHABLE_DATABASE = Set.of("08", "40", "53", "57");

  private final DefaultErrorHandler waitForever;

  ListenerErrorHandler(ConsumerAwareRecordRecoverer deadLetters, Duration ourFaultDelay, Duration theirFaultDelay) {
    super(deadLetters, new FixedBackOff(theirFaultDelay.toMillis(), 2));
    retryEverything(this);
    waitForever = new DefaultErrorHandler(new FixedBackOff(ourFaultDelay.toMillis(), FixedBackOff.UNLIMITED_ATTEMPTS));
    retryEverything(waitForever);
  }

  private static void retryEverything(DefaultErrorHandler handler) {
    handler.setClassifications(Map.of(), true);
    handler.setResetStateOnExceptionChange(false);
  }

  @Override
  public void handleRemaining(Exception thrown, List<ConsumerRecord<?, ?>> records, Consumer<?, ?> consumer,
                              MessageListenerContainer container) {
    if (isOurFault(thrown)) {
      waitForever.handleRemaining(thrown, records, consumer, container);
    } else {
      super.handleRemaining(thrown, records, consumer, container);
    }
  }

  @Override
  public void clearThreadState() {
    super.clearThreadState();
    waitForever.clearThreadState();
  }

  /** True when our own database cannot be reached or gave up, so that the same work can succeed later. */
  public static boolean isOurFault(Throwable thrown) {
    for (Throwable e = thrown; e != null; e = e.getCause()) {
      if (e instanceof CannotCreateTransactionException || e instanceof DataAccessResourceFailureException
          || e instanceof TransientDataAccessException || e instanceof RecoverableDataAccessException) {
        return true;
      }
      if (e instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().length() >= 2
          && SQL_STATES_OF_AN_UNREACHABLE_DATABASE.contains(sql.getSQLState().substring(0, 2))) {
        return true;
      }
    }
    return false;
  }
}
