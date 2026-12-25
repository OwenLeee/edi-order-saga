package dev.owenlee.edisaga.inventory;

import dev.owenlee.edisaga.contracts.SetReservation;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.messaging.MessageCodec;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
class ReservationListener {

  private final MessageCodec codec;
  private final ReservationHandler handler;

  ReservationListener(MessageCodec codec, ReservationHandler handler) {
    this.codec = codec;
    this.handler = handler;
  }

  @KafkaListener(topics = Topics.INVENTORY_COMMANDS, groupId = ReservationHandler.CONSUMER)
  void command(String text) {
    handler.handle(codec.read(text, SetReservation.class));
  }
}
