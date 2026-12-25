package dev.owenlee.edisaga.gateway;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Stops and starts the translator only. Files are still taken in; their messages wait in Kafka. */
@RestController
@RequestMapping("/admin/translator")
class TranslatorAdmin {

  private static final Logger log = LoggerFactory.getLogger(TranslatorAdmin.class);

  private final KafkaListenerEndpointRegistry listeners;

  TranslatorAdmin(KafkaListenerEndpointRegistry listeners) {
    this.listeners = listeners;
  }

  @PostMapping("/stop")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void stop() {
    translator().stop();
    log.warn("The translator is stopped");
  }

  @PostMapping("/start")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  void start() {
    translator().start();
    log.info("The translator is started");
  }

  private MessageListenerContainer translator() {
    return listeners.getListenerContainer(Translation.CONSUMER);
  }
}
