package dev.owenlee.edisaga.gateway;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnBooleanProperty(name = "edisaga.gateway.scheduled", matchIfMissing = true)
class GatewaySchedule {

  private final FileReceiver receiver;
  private final ReplyWriter replies;

  GatewaySchedule(FileReceiver receiver, ReplyWriter replies) {
    this.receiver = receiver;
    this.replies = replies;
  }

  @Scheduled(fixedDelay = 500)
  void receive() {
    receiver.receiveWaiting();
  }

  @Scheduled(fixedDelay = 500)
  void reply() {
    replies.writeWaiting();
  }
}
