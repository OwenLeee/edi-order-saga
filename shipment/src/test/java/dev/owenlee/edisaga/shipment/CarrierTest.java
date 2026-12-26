package dev.owenlee.edisaga.shipment;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.owenlee.edisaga.contracts.ShipmentResult;
import dev.owenlee.edisaga.contracts.ShipmentStatus;
import dev.owenlee.edisaga.contracts.StockLine;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** A carrier that says odd things, or nothing. No database, no Kafka. */
@Timeout(120)
@ExtendWith(OutputCaptureExtension.class)
class CarrierTest {

  private static final Duration GIVEN_UP = Duration.ofSeconds(10);

  private ServerSocket server;
  private HttpServer http;

  private interface Talk {
    void to(OutputStream client) throws Exception;
  }

  /** Every client gets this, whatever it asks. */
  private Carrier carrierThat(Talk talk) throws IOException {
    server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    Thread.ofVirtual().start(() -> {
      while (!server.isClosed()) {
        try {
          Socket client = server.accept();
          Thread.ofVirtual().start(() -> {
            try (client) {
              client.getInputStream().read();
              talk.to(client.getOutputStream());
              client.shutdownOutput();
              client.getInputStream().transferTo(OutputStream.nullOutputStream());
            } catch (Exception e) {
              // the client has hung up
            }
          });
        } catch (IOException e) {
          return;
        }
      }
    });
    return WatchedCarrier.client(URI.create("http://localhost:" + server.getLocalPort()));
  }

  private Carrier carrierThatSays(int status, String body) throws IOException {
    byte[] text = body.getBytes(StandardCharsets.UTF_8);
    return carrierThat(client -> {
      client.write(("HTTP/1.1 " + status + " X\r\nContent-Length: " + text.length + "\r\n\r\n").getBytes());
      client.write(text);
    });
  }

  @AfterEach
  void close() throws IOException {
    if (server != null) {
      server.close();
    }
    if (http != null) {
      http.stop(0);
    }
  }

  private static ShipmentResult book(Carrier carrier) {
    return carrier.book(UUID.randomUUID(), "NORTHLINE", "PO-1", List.of(new StockLine("HA-1001", 24)));
  }

  private static ShipmentResult unavailable(String why) {
    return new ShipmentResult(ShipmentStatus.UNAVAILABLE, null, null, why);
  }

  @Test
  void aStalledAnswerIsGivenUp() throws Exception {
    Carrier carrier = carrierThat(client -> {
      client.write("HTTP/1.1 201 Created\r\nContent-Length: 100\r\n\r\n".getBytes());
      client.flush();
      Thread.sleep(30_000);
    });
    Instant start = Instant.now();

    assertThat(book(carrier)).isEqualTo(unavailable("no answer within 2 s"));

    assertThat(Duration.between(start, Instant.now())).isLessThan(GIVEN_UP);
  }

  @Test
  void anEndlessAnswerIsGivenUp() throws Exception {
    var taken = new AtomicLong();
    Carrier carrier = carrierThat(client -> {
      client.write("HTTP/1.1 201 Created\r\nTransfer-Encoding: chunked\r\n\r\n".getBytes());
      byte[] chunk = ("1000\r\n" + "x".repeat(4096) + "\r\n").getBytes();
      while (true) {
        client.write(chunk);
        taken.addAndGet(4096);
      }
    });
    Instant start = Instant.now();

    assertThat(book(carrier)).isEqualTo(unavailable("answered something we cannot read"));

    assertThat(Duration.between(start, Instant.now())).isLessThan(GIVEN_UP);
    Thread.sleep(500);      // whatever still flows would be counted
    assertThat(taken.get()).as("64 KB, and what the network holds on its way").isLessThan(20_000_000);
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', quoteCharacter = '`', nullValues = "-", textBlock = """
      200 | <html>welcome</html>
      200 | ``
      201 | {"reference":"CR-1"}
      201 | {"reference":"CR-1","bookedAt":"tomorrow"}
      201 | {"reference":"CR-1","bookedAt":"+200000000-01-01T00:00:00Z"}
      201 | {"bookedAt":"2026-12-26T10:00:00Z"}
      201 | {"reference":"CR\\u0000","bookedAt":"2026-12-26T10:00:00Z"}
      201 | {"reference":{"a":1},"bookedAt":"2026-12-26T10:00:00Z"}
      201 | [1]
      """)
  void anAnswerThatWeCannotUseIsNoAnswer(int status, String body) throws Exception {
    assertThat(book(carrierThatSays(status, body))).isEqualTo(unavailable("answered something we cannot read"));
  }

  @ParameterizedTest
  @CsvSource({"503", "409", "500", "302", "404", "204"})
  void anotherStatusIsNoAnswer(int status) throws Exception {
    assertThat(book(carrierThatSays(status, ""))).isEqualTo(unavailable("answered " + status));
  }

  @Test
  void nobodyThere() {
    assertThat(book(WatchedCarrier.client(URI.create("http://localhost:1"))))
        .isEqualTo(unavailable("cannot be reached"));
    assertThat(WatchedCarrier.client(URI.create("http://no-such-host.invalid:8080")).cancel(UUID.randomUUID()))
        .isEqualTo(unavailable("cannot be reached"));
  }

  @Test
  void theTimeOfTheBookingIsCutToMilliseconds() throws Exception {
    String body = "{\"reference\":\"CR-1\",\"bookedAt\":\"2026-12-26T10:00:00.123999Z\"}";

    assertThat(book(carrierThatSays(201, body))).isEqualTo(new ShipmentResult(ShipmentStatus.BOOKED, "CR-1",
        Instant.parse("2026-12-26T10:00:00.123Z"), null));
  }

  @Test
  void aNoWithoutAReasonIsStillANo() throws Exception {
    for (String body : List.of("", "<html>", "{}", "{\"reason\":\" \\u0000 \"}")) {
      assertThat(book(carrierThatSays(422, body)))
          .isEqualTo(new ShipmentResult(ShipmentStatus.REFUSED, null, null, "no reason given"));
      close();
    }
  }

  @Test
  void theReasonIsCutBetweenTwoSigns() {
    assertThat(Carrier.clean("a\0b\nc\uD83D")).isEqualTo("a b c ");
    assertThat(Carrier.clean("🚚".repeat(300))).isEqualTo("🚚".repeat(200));
  }

  @Test
  void whatIsNotThereIsCancelled() throws Exception {
    var cancelled = new ShipmentResult(ShipmentStatus.CANCELLED, null, null, null);
    assertThat(carrierThatSays(404, "").cancel(UUID.randomUUID())).isEqualTo(cancelled);
    close();
    assertThat(carrierThatSays(200, "").cancel(UUID.randomUUID())).isEqualTo(unavailable("answered 200"));
  }

  @Test
  void aListThatIsNotOneIsNoAnswer() throws Exception {
    for (String body : List.of("", "{}", "[{\"key\":\"k\"}]", "[1]", "[" + "1,".repeat(1_000_000) + "1]")) {
      assertThat(carrierThatSays(200, body).bookingsAfter("").failure()).isEqualTo("answered something we cannot read");
      close();
    }
    assertThat(carrierThatSays(200, "[]").bookingsAfter("CR-1")).isEqualTo(new Carrier.Page(List.of(), null));
  }

  @Test
  void silenceIsCountedForBookingsAndForCancellationsApart(CapturedOutput output) throws Exception {
    var silentOnBookings = new AtomicBoolean(true);
    Carrier carrier = httpCarrier(exchange -> switch (exchange.getRequestMethod()) {
      case "POST" -> silentOnBookings.get() ? 503 : 422;
      case "DELETE" -> 204;
      default -> 200;
    });
    for (int i = 0; i < 10; i++) {
      book(carrier);
      carrier.cancel(UUID.randomUUID());
      assertThat(carrier.bookingsAfter("").failure()).isNull();
    }
    assertThat(aboutAnswers(output)).as("the list and the cancellations work, and that says nothing about bookings")
        .singleElement().asString().contains("no answer to the last 3 bookings: answered 503");

    silentOnBookings.set(false);
    book(carrier);
    book(carrier);

    assertThat(aboutAnswers(output)).hasSize(2).last().asString().contains("answers bookings again");
  }

  @Test
  void aListWithoutAnAnswerIsNotALineForEachTry(CapturedOutput output) throws Exception {
    Carrier carrier = carrierThatSays(500, "");
    for (int i = 0; i < 4; i++) {
      assertThat(carrier.bookingsAfter("").failure()).isEqualTo("answered 500");
    }
    assertThat(aboutAnswers(output)).as("the comparison says so when it matters").isEmpty();

    for (int i = 0; i < 4; i++) {
      carrier.cancel(UUID.randomUUID());
    }
    assertThat(aboutAnswers(output)).singleElement().asString().contains("last 3 cancellations: answered 500");
  }

  private static List<String> aboutAnswers(CapturedOutput output) {
    return output.getOut().lines().filter(l -> l.contains("The carrier gave no") || l.contains("The carrier answers"))
        .toList();
  }

  private interface Status {
    int to(HttpExchange exchange);
  }

  /** Answers with this status, and with an empty list where a body is allowed. */
  private Carrier httpCarrier(Status status) throws IOException {
    http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    http.createContext("/", exchange -> {
      try (exchange) {
        int code = status.to(exchange);
        exchange.sendResponseHeaders(code, code == 204 ? -1 : 2);
        if (code != 204) {
          exchange.getResponseBody().write("[]".getBytes());
        }
      }
    });
    http.start();
    return WatchedCarrier.client(URI.create("http://localhost:" + http.getAddress().getPort()));
  }

  @Test
  void whenItIsInterruptedThereIsNoResult() throws Exception {
    Carrier carrier = carrierThat(client -> Thread.sleep(30_000));
    var thrown = new AtomicReference<Throwable>();
    Thread caller = Thread.ofPlatform().start(() -> {
      Thread.currentThread().interrupt();
      try {
        book(carrier);
      } catch (Throwable e) {
        thrown.set(e);
      }
    });
    caller.join();

    assertThat(thrown.get()).isInstanceOf(IllegalStateException.class);
  }
}
