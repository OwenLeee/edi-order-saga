package dev.owenlee.edisaga.messaging;

import org.springframework.scheduling.annotation.Scheduled;

class OutboxSchedule {

  private final OutboxRelay relay;

  OutboxSchedule(OutboxRelay relay) {
    this.relay = relay;
  }

  @Scheduled(fixedDelayString = "${edisaga.outbox.delay:50ms}")
  void sendWaiting() {
    relay.sendWaiting();
  }
}
