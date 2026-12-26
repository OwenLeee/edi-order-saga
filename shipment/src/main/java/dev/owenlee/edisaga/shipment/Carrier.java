package dev.owenlee.edisaga.shipment;

import dev.owenlee.edisaga.contracts.ShipmentResult;
import dev.owenlee.edisaga.contracts.ShipmentStatus;
import dev.owenlee.edisaga.contracts.StockLine;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The outside carrier. Whatever goes wrong with it is a result and not an exception: UNAVAILABLE means that we got no
 * answer that we can use, so it may have done what we asked or not.
 */
@Component
class Carrier {

  private static final Logger log = LoggerFactory.getLogger(Carrier.class);

  private static final int LARGEST_ANSWER = 64 * 1024;
  private static final int LARGEST_PAGE = 1024 * 1024;
  private static final int LONGEST_TEXT = 200;
  private static final int CALLS_UNTIL_WE_SAY_SO = 3;
  private static final String CANNOT_BE_REACHED = "cannot be reached";
  private static final String UNREADABLE = "answered something we cannot read";
  private static final Instant EARLIEST = Instant.parse("2000-01-01T00:00:00Z");
  private static final Instant LATEST = Instant.parse("9999-01-01T00:00:00Z");

  private final HttpClient http;
  private final JsonMapper json;
  private final URI carrier;
  private final Duration answerWithin;
  private final Duration pageWithin;
  // Apart from each other: a carrier can be silent on one of them only. CarrierCheck speaks about the list.
  private final Answers toBookings = new Answers("bookings");
  private final Answers toCancellations = new Answers("cancellations");

  Carrier(JsonMapper json, @Value("${edisaga.carrier.url}") URI carrier,
          @Value("${edisaga.carrier.connect-within}") Duration connectWithin,
          @Value("${edisaga.carrier.answer-within}") Duration answerWithin,
          @Value("${edisaga.carrier.page-within}") Duration pageWithin) {
    this.json = json;
    this.carrier = carrier;
    this.answerWithin = answerWithin;
    this.pageWithin = pageWithin;
    this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(connectWithin).build();
  }

  /** An active booking on the carrier's list. */
  record Listed(String key, String reference) {}

  /** @param failure why there is no page; null when there is one */
  record Page(List<Listed> bookings, String failure) {

    static Page none(String why) {
      return new Page(List.of(), why);
    }
  }

  /** @param failure null when an answer has arrived */
  private record Answer(int status, byte[] body, String failure) {

    static Answer none(String why) {
      return new Answer(0, new byte[0], why);
    }

    String why() {
      return failure == null ? "answered " + status : failure;
    }
  }

  ShipmentResult book(UUID key, String shipTo, String poNumber, List<StockLine> pieces) {
    Map<String, Integer> perSku = new LinkedHashMap<>();
    pieces.forEach(line -> perSku.put(line.sku(), line.quantity()));
    byte[] body = json.writeValueAsBytes(Map.of("shipTo", shipTo, "poNumber", poNumber, "pieces", perSku));
    Answer answer = ask(to("/bookings").header("Idempotency-Key", key.toString())
        .header("Content-Type", "application/json").POST(BodyPublishers.ofByteArray(body)), answerWithin,
        LARGEST_ANSWER);
    return toBookings.heard(switch (answer.status()) {
      case 200, 201 -> booked(answer).orElseGet(() -> unavailable(UNREADABLE));
      case 422 -> new ShipmentResult(ShipmentStatus.REFUSED, null, null, reasonIn(answer));
      default -> unavailable(answer.why());
    });
  }

  /** CANCELLED also when there is no such booking: what is not there is cancelled. */
  ShipmentResult cancel(UUID key) {
    Answer answer = ask(to("/bookings/" + key).DELETE(), answerWithin, LARGEST_ANSWER);
    return toCancellations.heard(switch (answer.status()) {
      case 204, 404 -> new ShipmentResult(ShipmentStatus.CANCELLED, null, null, null);
      default -> unavailable(answer.why());
    });
  }

  /**
   * The next active bookings after this reference, in the order of their references; from the start with "". An empty
   * page is the end.
   */
  Page bookingsAfter(String reference) {
    Answer answer = ask(to("/bookings" + (reference.isEmpty() ? ""
        : "?after=" + URLEncoder.encode(reference, StandardCharsets.UTF_8))), pageWithin, LARGEST_PAGE);
    if (answer.status() != 200) {
      return Page.none(answer.why());
    }
    return page(answer).map(bookings -> new Page(bookings, null)).orElseGet(() -> Page.none(UNREADABLE));
  }

  private HttpRequest.Builder to(String path) {
    return HttpRequest.newBuilder(carrier.resolve(path));
  }

  private Answer ask(HttpRequest.Builder request, Duration within, int largest) {
    // The timeout of the request itself is over when the first line has arrived, and the rest could take for ever.
    // Without the limit an answer that never ends would fill the memory in the meantime.
    CompletableFuture<HttpResponse<byte[]>> call =
        http.sendAsync(request.build(), BodyHandlers.limiting(BodyHandlers.ofByteArray(), largest));
    try {
      HttpResponse<byte[]> response = call.get(within.toMillis(), TimeUnit.MILLISECONDS);
      return new Answer(response.statusCode(), response.body(), null);
    } catch (TimeoutException e) {
      call.cancel(true);
      return Answer.none("no answer within " + within.toSeconds() + " s");
    } catch (ExecutionException e) {
      boolean noConnection = e.getCause() instanceof ConnectException
          || e.getCause() instanceof HttpConnectTimeoutException;
      return Answer.none(noConnection ? CANNOT_BE_REACHED : UNREADABLE);
    } catch (InterruptedException e) {
      call.cancel(true);
      Thread.currentThread().interrupt();
      // Not a result: nothing may be saved, and the message has to come again.
      throw new IllegalStateException("the service is stopping", e);
    }
  }

  private Optional<ShipmentResult> booked(Answer answer) {
    try {
      JsonNode body = json.readTree(answer.body());
      String reference = body.path("reference").asString("");
      Instant bookedAt = Instant.parse(body.path("bookedAt").asString(""));
      if (!isReference(reference) || bookedAt.isBefore(EARLIEST) || bookedAt.isAfter(LATEST)) {
        return Optional.empty();
      }
      return Optional.of(new ShipmentResult(ShipmentStatus.BOOKED, reference,
          bookedAt.truncatedTo(ChronoUnit.MILLIS), null));
    } catch (JacksonException | DateTimeException e) {
      return Optional.empty();
    }
  }

  /** 422 is a no, whatever stands next to it. */
  private String reasonIn(Answer answer) {
    try {
      String reason = clean(json.readTree(answer.body()).path("reason").asString("")).strip();
      return reason.isEmpty() ? "no reason given" : reason;
    } catch (JacksonException e) {
      return "no reason given";
    }
  }

  private Optional<List<Listed>> page(Answer answer) {
    try {
      JsonNode body = json.readTree(answer.body());
      if (!body.isArray()) {
        return Optional.empty();
      }
      List<Listed> page = new ArrayList<>(body.size());
      for (JsonNode booking : body) {
        String key = clean(booking.path("key").asString(""));
        String reference = booking.path("reference").asString("");
        if (key.isBlank() || !isReference(reference)) {
          return Optional.empty();
        }
        page.add(new Listed(key, reference));
      }
      return Optional.of(page);
    } catch (JacksonException e) {
      return Optional.empty();
    }
  }

  /** A reference that we would have to change before we can keep it is of no use. */
  private static boolean isReference(String text) {
    return !text.isBlank() && clean(text).equals(text);
  }

  /** At most 200 signs, and none that the database or an answer file has no place for. */
  static String clean(String text) {
    StringBuilder clean = new StringBuilder();
    text.codePoints().limit(LONGEST_TEXT).forEach(c -> clean.appendCodePoint(
        Character.isISOControl(c) || Character.getType(c) == Character.SURROGATE ? ' ' : c));
    return clean.toString();
  }

  private static ShipmentResult unavailable(String why) {
    return new ShipmentResult(ShipmentStatus.UNAVAILABLE, null, null, why);
  }

  /** One line when the carrier stops answering and one when it is back, not one for each call. */
  private static final class Answers {

    private final String what;
    private final AtomicInteger missing = new AtomicInteger();

    Answers(String what) {
      this.what = what;
    }

    ShipmentResult heard(ShipmentResult result) {
      if (result.status() != ShipmentStatus.UNAVAILABLE) {
        if (missing.getAndSet(0) >= CALLS_UNTIL_WE_SAY_SO) {
          log.info("The carrier answers {} again", what);
        }
      } else if (missing.incrementAndGet() == CALLS_UNTIL_WE_SAY_SO) {
        log.warn("The carrier gave no answer to the last {} {}: {}", CALLS_UNTIL_WE_SAY_SO, what, result.reason());
      }
      return result;
    }
  }
}
