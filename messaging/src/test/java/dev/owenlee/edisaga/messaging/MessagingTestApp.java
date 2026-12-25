package dev.owenlee.edisaga.messaging;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaAdmin.NewTopics;
import org.springframework.stereotype.Component;

@SpringBootApplication
class MessagingTestApp {

  @Bean
  NewTopics testTopics() {
    return new NewTopics(
        new NewTopic("test.bad", 6, (short) 1), new NewTopic("test.bad.bad.dlt", 6, (short) 1),
        new NewTopic("test.waiting", 6, (short) 1), new NewTopic("test.waiting.waiting.dlt", 6, (short) 1),
        new NewTopic("test.early", 6, (short) 1));
  }

  @Component
  static class Listeners {

    final List<String> calls = new CopyOnWriteArrayList<>();
    final List<String> early = new CopyOnWriteArrayList<>();
    volatile Consumer<String> work = text -> {};

    @KafkaListener(topics = "test.bad", groupId = "bad")
    void bad(String text) {
      calls.add(text);
      work.accept(text);
    }

    @KafkaListener(topics = "test.waiting", groupId = "waiting")
    void waiting(String text) {
      calls.add(text);
      work.accept(text);
    }

    @KafkaListener(id = "early", topics = "test.early", groupId = "early", autoStartup = "false")
    void early(String text) {
      early.add(text);
    }
  }
}
