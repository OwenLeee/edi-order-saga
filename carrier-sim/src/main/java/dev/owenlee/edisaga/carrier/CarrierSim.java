package dev.owenlee.edisaga.carrier;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * The carrier: another company's system, which we only reach over HTTP. It takes bookings and cancellations, and
 * misbehaves when {@link Faults} say so. {@code /health}, {@code /numbers}, {@code /ledger} and {@code /faults} are
 * for the people who watch the demo; a real carrier has no such thing.
 */
public final class CarrierSim implements AutoCloseable {

  private static final int PAGE = 1_000;
  private static final Duration ANSWER_LATE = Duration.ofSeconds(10);
  private static final Duration BOOK_LATE = Duration.ofSeconds(5);
  /** Longer than anybody waits. */
  private static final Duration NEVER = Duration.ofMinutes(1);

  private final JsonMapper json = JsonMapper.builder().build();
  private final Bookings bookings;
  private final HttpServer server;
  /** A thread for each request, because many of them only wait. */
  private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
  private volatile Faults faults = Faults.NONE;

  private CarrierSim(int port, Path journal) throws IOException {
    bookings = new Bookings(journal, json);
    server = HttpServer.create(new InetSocketAddress(port), 0);
    server.setExecutor(threads);
    handle("/bookings", this::bookings);
    handle("/ledger", exchange -> send(exchange, 200, bookings.allActive()));
    handle("/health", exchange -> send(exchange, 200, Map.of("status", "UP")));
    handle("/numbers", exchange -> send(exchange, 200, bookings.numbers()));
    handle("/faults", this::faults);
    server.start();
  }

  /** Port 0 means any free one. What the journal holds is known again. */
  public static CarrierSim start(int port, Path journal) throws IOException {
    return new CarrierSim(port, journal);
  }

  public static void main(String[] args) throws IOException {
    CarrierSim carrier = start(8080, Path.of(args[0]));
    System.out.printf("The carrier listens on port %d and has %d bookings%n", carrier.port(),
        carrier.numbers().activeBookings());
  }

  public int port() {
    return server.getAddress().getPort();
  }

  public void set(Faults faults) {
    this.faults = faults;
  }

  public Numbers numbers() {
    return bookings.numbers();
  }

  /** All active bookings. */
  public List<Booking> bookings() {
    return bookings.allActive();
  }

  @Override
  public void close() throws IOException {
    server.stop(0);
    threads.shutdownNow();
    bookings.close();
  }

  private interface Handler {
    void handle(HttpExchange exchange) throws IOException, InterruptedException;
  }

  private void handle(String path, Handler handler) {
    server.createContext(path, exchange -> {
      try (exchange) {
        handler.handle(exchange);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();      // we are closing
      } catch (JacksonException | IllegalArgumentException e) {
        send(exchange, 400, Map.of("reason", String.valueOf(e.getMessage())));
      }
    });
  }

  private void faults(HttpExchange exchange) throws IOException {
    if (exchange.getRequestMethod().equals("PUT")) {
      faults = json.readValue(exchange.getRequestBody().readAllBytes(), Faults.class);
    }
    send(exchange, 200, faults);
  }

  private void bookings(HttpExchange exchange) throws IOException, InterruptedException {
    Faults now = faults;
    if (now.failAll()) {
      answer(exchange, now, 503, Map.of("reason", "out of order"));
      return;
    }
    switch (exchange.getRequestMethod()) {
      case "POST" -> book(exchange, now);
      case "DELETE" -> cancel(exchange, now);
      case "GET" -> list(exchange, now);
      default -> answer(exchange, now, 405, Map.of("reason", "POST, DELETE or GET"));
    }
  }

  private record Request(String shipTo, String poNumber, Map<String, Integer> pieces) {}

  private record Booked(String reference, Instant bookedAt) {}

  private void book(HttpExchange exchange, Faults now) throws IOException, InterruptedException {
    Request request = json.readValue(exchange.getRequestBody().readAllBytes(), Request.class);
    String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
    if (key == null || request.shipTo() == null || request.poNumber() == null || request.pieces() == null) {
      throw new IllegalArgumentException("Idempotency-Key, shipTo, poNumber and pieces are needed");
    }
    if (Faults.chosen(now.ignoreEvery(), request.poNumber())) {
      Thread.sleep(NEVER);
      return;
    }
    Bookings.Entry known = bookings.begin(key);
    if (known != null) {
      switch (known.state()) {
        case BOOKED -> answer(exchange, now, 200, booked(known.booking()));
        case REFUSED -> refused(exchange, now);
        case WORKING -> answer(exchange, now, 409, Map.of("reason", "still working on this key"));
        case CANCELLED -> answer(exchange, now, 409, Map.of("reason", "this booking was cancelled"));
      }
      return;
    }
    if (Faults.chosen(now.refuseEvery(), request.poNumber())) {
      bookings.refuse(key);
      refused(exchange, now);
      return;
    }
    boolean late = Faults.chosen(now.bookLateEvery(), request.poNumber());
    if (late) {
      bookings.find(key).askedToCancel().await();
      Thread.sleep(BOOK_LATE);
    }
    Booking booking = bookings.book(key, request.shipTo(), request.poNumber(), request.pieces(), late);
    if (Faults.chosen(now.answerLateEvery(), request.poNumber())) {
      Thread.sleep(ANSWER_LATE);
    }
    answer(exchange, now, 201, booked(booking));
  }

  private static Booked booked(Booking booking) {
    return new Booked(booking.reference(), booking.bookedAt());
  }

  private void refused(HttpExchange exchange, Faults now) throws IOException, InterruptedException {
    answer(exchange, now, 422, Map.of("reason", "no truck on that day"));
  }

  private void cancel(HttpExchange exchange, Faults now) throws IOException, InterruptedException {
    String key = exchange.getRequestURI().getPath().replaceFirst("^/bookings/?", "");
    if (bookings.failsToCancel(key, now.failCancels())) {
      answer(exchange, now, 503, Map.of("reason", "try again"));
    } else if (bookings.cancel(key)) {
      answer(exchange, now, 204, null);
    } else {
      answer(exchange, now, 404, Map.of("reason", "no such booking"));
    }
  }

  private record Listed(String key, String reference, Instant bookedAt) {}

  private void list(HttpExchange exchange, Faults now) throws IOException, InterruptedException {
    String query = exchange.getRequestURI().getRawQuery();
    String after = query != null && query.startsWith("after=")
        ? URLDecoder.decode(query.substring("after=".length()), StandardCharsets.UTF_8) : "";
    answer(exchange, now, 200, bookings.activeAfter(after, PAGE).stream()
        .map(b -> new Listed(b.key(), b.reference(), b.bookedAt())).toList());
  }

  private void answer(HttpExchange exchange, Faults now, int status, Object body)
      throws IOException, InterruptedException {
    Thread.sleep(now.delayMs());
    send(exchange, status, body);
  }

  private void send(HttpExchange exchange, int status, Object body) {
    byte[] text = body == null ? new byte[0] : json.writeValueAsBytes(body);
    try {
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(status, text.length == 0 ? -1 : text.length);
      if (text.length > 0) {
        exchange.getResponseBody().write(text);
      }
    } catch (IOException e) {
      // The client has hung up. What we did stays done.
    }
  }
}
