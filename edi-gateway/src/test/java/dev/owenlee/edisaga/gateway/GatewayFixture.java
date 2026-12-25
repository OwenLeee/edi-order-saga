package dev.owenlee.edisaga.gateway;

import dev.owenlee.edisaga.contracts.Topics;
import dev.owenlee.edisaga.edi.EdiOrder;
import dev.owenlee.edisaga.edi.EdiOrderLine;
import dev.owenlee.edisaga.edi.OrdersWriter;
import dev.owenlee.edisaga.edi.RetailerProfile;
import dev.owenlee.edisaga.messaging.MessageCodec;
import dev.owenlee.edisaga.testing.Containers;
import dev.owenlee.edisaga.testing.TopicReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;

/** What the gateway's tests share: one running gateway, its folders, and short ways to write order files. */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import(Containers.class)
@ActiveProfiles("test")
abstract class GatewayFixture {

  static final Duration SOON = Duration.ofSeconds(15);
  static final Path DATA = temporaryFolder();
  static final Instant CANCEL_AT = Instant.parse("2099-01-01T00:00:00Z");

  @Autowired FileReceiver receiver;
  @Autowired ReplyWriter replies;
  @Autowired JdbcClient jdbc;
  @Autowired KafkaContainer broker;

  final MessageCodec codec = new MessageCodec();
  /** Part of every PO number, so a test sees only its own messages on the topics. */
  final String run = UUID.randomUUID().toString().substring(0, 8);
  TopicReader topics;

  @DynamicPropertySource
  static void dataFolder(DynamicPropertyRegistry registry) {
    registry.add("edisaga.data-dir", DATA::toString);
  }

  private static Path temporaryFolder() {
    try {
      Path folder = Files.createTempDirectory("edisaga-gateway-test");
      Runtime.getRuntime().addShutdownHook(new Thread(() -> deleteEverythingIn(folder, true)));
      return folder;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void deleteEverythingIn(Path folder, boolean foldersToo) {
    try (Stream<Path> paths = Files.walk(folder)) {
      for (Path path : paths.sorted((a, b) -> b.compareTo(a)).toList()) {
        if (foldersToo || Files.isRegularFile(path)) {
          Files.delete(path);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @BeforeEach
  void startClean() {
    topics = new TopicReader(broker.getBootstrapServers());
    deleteEverythingIn(DATA, false);
    jdbc.sql("truncate received_file, edi_message, reply_file, translation, file_try cascade").update();
  }

  /** One round for every retailer. Returns how many files were taken in. */
  int receiveWaiting() {
    return Arrays.stream(RetailerProfile.values()).mapToInt(receiver::receiveFrom).sum();
  }

  String po(String number) {
    return run + "-" + number;
  }

  EdiOrder order(RetailerProfile retailer, String number) {
    boolean cartons = retailer == RetailerProfile.BAYSIDE;
    return new EdiOrder(po(number), CANCEL_AT,
        List.of(new EdiOrderLine(1, "HA-1001", 2, cartons ? "CT" : "PCE", cartons ? 12 : 1)));
  }

  String orders(RetailerProfile retailer, String... numbers) {
    return OrdersWriter.write(retailer, "REF1", Instant.now(),
        Arrays.stream(numbers).map(number -> order(retailer, number)).toList());
  }

  /** Puts a file in the inbox that nobody has changed for a while. */
  Path drop(String retailer, String name, String text) throws IOException {
    return drop(retailer, name, text, Instant.now().minusSeconds(10));
  }

  Path drop(String retailer, String name, String text, Instant changed) throws IOException {
    Path file = DATA.resolve("inbox").resolve(retailer).resolve(name);
    Files.write(file, text.getBytes(StandardCharsets.ISO_8859_1));
    Files.setLastModifiedTime(file, FileTime.from(changed));
    return file;
  }

  List<String> namesIn(String... folder) throws IOException {
    try (Stream<Path> files = Files.list(DATA.resolve(String.join("/", folder)))) {
      return files.filter(Files::isRegularFile).map(f -> f.getFileName().toString()).sorted().toList();
    }
  }

  /** The only file in the retailer's outbox whose name starts like this. */
  String reply(String retailer, String start) throws IOException {
    List<String> names = namesIn("outbox", retailer).stream().filter(n -> n.startsWith(start)).toList();
    if (names.size() != 1) {
      throw new AssertionError("expected one " + start + " file but found " + names);
    }
    return Files.readString(DATA.resolve("outbox").resolve(retailer).resolve(names.getFirst()),
        StandardCharsets.ISO_8859_1);
  }

  int count(String fromWhere) {
    return jdbc.sql("select count(*) from " + fromWhere).query(Integer.class).single();
  }

  List<ConsumerRecord<String, String>> raw() {
    return onTopic(Topics.EDI_RAW);
  }

  List<ConsumerRecord<String, String>> onTopic(String topic) {
    return topics.everything(topic).stream().filter(r -> r.key().contains(run)).toList();
  }
}
