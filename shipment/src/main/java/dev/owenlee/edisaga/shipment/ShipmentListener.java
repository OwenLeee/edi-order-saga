package dev.owenlee.edisaga.shipment;

import dev.owenlee.edisaga.contracts.BookShipment;
import dev.owenlee.edisaga.contracts.CancelShipment;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.messaging.MessageCodec;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
class ShipmentListener {

  private final MessageCodec codec;
  private final ShipmentHandler handler;

  ShipmentListener(MessageCodec codec, ShipmentHandler handler) {
    this.codec = codec;
    this.handler = handler;
  }

  @KafkaListener(topics = Topics.SHIPMENT_COMMANDS, groupId = ShipmentHandler.CONSUMER)
  void command(String text) {
    if (codec.typeOf(text).equals(CancelShipment.class.getSimpleName())) {
      handler.cancel(codec.read(text, CancelShipment.class));
    } else {
      handler.book(codec.read(text, BookShipment.class));
    }
  }
}
