package dev.owenlee.edisaga.gateway;

import dev.owenlee.edisaga.contracts.OrderOutcome;
import dev.owenlee.edisaga.contracts.RawMessage;
import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.messaging.MessageCodec;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
class GatewayListeners {

  private final MessageCodec codec;
  private final Translation translation;
  private final Answers answers;

  GatewayListeners(MessageCodec codec, Translation translation, Answers answers) {
    this.codec = codec;
    this.translation = translation;
    this.answers = answers;
  }

  @KafkaListener(id = Translation.CONSUMER, topics = Topics.EDI_RAW)
  void rawMessage(String text) {
    translation.translate(codec.read(text, RawMessage.class));
  }

  @KafkaListener(id = Answers.CONSUMER, topics = Topics.ORDER_OUTCOMES)
  void outcome(String text) {
    answers.answer(codec.read(text, OrderOutcome.class));
  }
}
