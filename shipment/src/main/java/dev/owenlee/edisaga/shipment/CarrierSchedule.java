package dev.owenlee.edisaga.shipment;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnBooleanProperty(name = "edisaga.carrier.check-scheduled", matchIfMissing = true)
class CarrierSchedule {

  private final CarrierCheck check;

  CarrierSchedule(CarrierCheck check) {
    this.check = check;
  }

  @Scheduled(fixedDelayString = "${edisaga.carrier.check-every}")
  void compare() {
    check.run();
  }
}
