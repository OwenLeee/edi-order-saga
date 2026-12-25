package dev.owenlee.edisaga.gateway;

import static dev.owenlee.edisaga.edi.RetailerProfile.BAYSIDE;
import static dev.owenlee.edisaga.edi.RetailerProfile.NORTHLINE;
import static dev.owenlee.edisaga.edi.RetailerProfile.ORCHARD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.owenlee.edisaga.edi.RetailerProfile;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

class GatewayScheduleTest {

  private final Map<RetailerProfile, AtomicInteger> rounds = new EnumMap<>(RetailerProfile.class);
  private final CountDownLatch slowFileIsDone = new CountDownLatch(1);

  /** Northline has a file that takes very long, and with Bayside every round ends in an error. */
  private class Receiver extends FileReceiver {

    Receiver() {
      super(null, null, null, Duration.ZERO);
    }

    @Override
    int receiveFrom(RetailerProfile retailer) {
      rounds.get(retailer).incrementAndGet();
      if (retailer == NORTHLINE) {
        try {
          slowFileIsDone.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      if (retailer == BAYSIDE) {
        throw new StackOverflowError("made by the test");
      }
      return 0;
    }
  }

  @Test
  void oneRetailerDoesNotHoldUpTheOthers() {
    for (RetailerProfile retailer : RetailerProfile.values()) {
      rounds.put(retailer, new AtomicInteger());
    }
    var threads = new ThreadPoolTaskScheduler();
    threads.setPoolSize(4);
    threads.initialize();
    var tasks = new ScheduledTaskRegistrar();
    tasks.setTaskScheduler(threads);
    try {
      new GatewaySchedule(new Receiver(), null).configureTasks(tasks);
      tasks.afterPropertiesSet();

      await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
        assertThat(rounds.get(ORCHARD)).as("rounds of the one without trouble").hasValueGreaterThan(2);
        assertThat(rounds.get(BAYSIDE)).as("rounds go on after an error").hasValueGreaterThan(2);
      });
      assertThat(rounds.get(NORTHLINE)).as("rounds of the slow one").hasValue(1);
    } finally {
      slowFileIsDone.countDown();
      tasks.destroy();
      threads.shutdown();
    }
  }
}
