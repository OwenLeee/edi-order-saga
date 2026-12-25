package dev.owenlee.edisaga.gateway;

import dev.owenlee.edisaga.edi.RetailerProfile;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnBooleanProperty(name = "edisaga.gateway.scheduled", matchIfMissing = true)
class GatewaySchedule implements SchedulingConfigurer {

  private final FileReceiver receiver;
  private final ReplyWriter replies;

  GatewaySchedule(FileReceiver receiver, ReplyWriter replies) {
    this.receiver = receiver;
    this.replies = replies;
  }

  /** Whatever a round throws is logged by Spring, and the next round comes all the same. */
  @Override
  public void configureTasks(ScheduledTaskRegistrar tasks) {
    for (RetailerProfile retailer : RetailerProfile.values()) {
      tasks.addFixedDelayTask(() -> receiver.receiveFrom(retailer), Duration.ofMillis(500));
    }
  }

  @Scheduled(fixedDelay = 500)
  void reply() {
    replies.writeWaiting();
  }
}
