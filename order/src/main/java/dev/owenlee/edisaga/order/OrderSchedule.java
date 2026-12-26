package dev.owenlee.edisaga.order;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnBooleanProperty(name = "edisaga.saga.scheduled", matchIfMissing = true)
class OrderSchedule {

  private final OrderWatch watch;

  OrderSchedule(OrderWatch watch) {
    this.watch = watch;
  }

  @Scheduled(fixedDelay = 1_000)
  void check() {
    watch.check();
  }

  @Scheduled(fixedDelay = 60_000)
  void report() {
    watch.report();
  }
}
