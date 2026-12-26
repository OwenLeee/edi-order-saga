package dev.owenlee.edisaga.order;

import dev.owenlee.edisaga.contracts.OrderReceived;
import dev.owenlee.edisaga.contracts.ReservationResult;
import dev.owenlee.edisaga.contracts.ShipmentResult;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.messaging.MessageCodec;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
class OrderListeners {

  private final MessageCodec codec;
  private final OrderFlow flow;

  OrderListeners(MessageCodec codec, OrderFlow flow) {
    this.codec = codec;
    this.flow = flow;
  }

  @KafkaListener(id = OrderFlow.INBOUND, topics = Topics.ORDERS_INBOUND)
  void order(String text) {
    flow.orderReceived(codec.read(text, OrderReceived.class));
  }

  @KafkaListener(id = OrderFlow.INVENTORY, topics = Topics.INVENTORY_REPLIES)
  void inventoryReply(String text) {
    flow.inventoryReplied(codec.read(text, ReservationResult.class));
  }

  @KafkaListener(id = OrderFlow.SHIPMENT, topics = Topics.SHIPMENT_REPLIES)
  void shipmentReply(String text) {
    flow.shipmentReplied(codec.read(text, ShipmentResult.class));
  }
}
