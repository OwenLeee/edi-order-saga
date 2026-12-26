package dev.owenlee.edisaga.carrier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class CarrierSimTest {

  /** Only there to notice a hang. */
  private static final Duration LONG = Duration.ofSeconds(60);

  @TempDir Path folder;
  private final HttpClient http = HttpClient.newHttpClient();
  private final JsonMapper json = JsonMapper.builder().build();
  private CarrierSim carrier;

  @BeforeEach
  void start() throws Exception {
    carrier = CarrierSim.start(0, folder.resolve("journal"));
  }

  @AfterEach
  void stop() throws Exception {
    carrier.close();
  }

  private void restart() throws Exception {
    carrier.close();
    start();
  }

  private record Answer(int status, JsonNode body) {}

  private URI at(String path) {
    return URI.create("http://localhost:" + carrier.port() + path);
  }

  private HttpRequest.Builder booking(String key, String po) {
    String body = json.writeValueAsString(
        Map.of("shipTo", "NORTHLINE", "poNumber", po, "pieces", Map.of("HA-1001", 24)));
    return HttpRequest.newBuilder(at("/bookings")).header("Idempotency-Key", key)
        .POST(BodyPublishers.ofString(body));
  }

  private Answer ask(HttpRequest.Builder request) throws Exception {
    HttpResponse<String> answer = http.send(request.timeout(LONG).build(), BodyHandlers.ofString());
    return new Answer(answer.statusCode(), answer.body().isEmpty() ? null : json.readTree(answer.body()));
  }

  private Answer book(String key, String po) throws Exception {
    return ask(booking(key, po));
  }

  private Answer cancel(String key) throws Exception {
    return ask(HttpRequest.newBuilder(at("/bookings/" + key)).DELETE());
  }

  private Answer list(String after) throws Exception {
    return ask(HttpRequest.newBuilder(at("/bookings" + (after == null ? "" : "?after=" + after))));
  }

  @Test
  void theSameKeyIsBookedOnce() throws Exception {
    Answer first = book("k1", "PO-1");
    Answer again = book("k1", "PO-1");

    assertThat(first.status()).isEqualTo(201);
    assertThat(again).isEqualTo(new Answer(200, first.body()));
    assertThat(carrier.bookings()).singleElement().satisfies(booking -> {
      assertThat(booking.reference()).isEqualTo(first.body().get("reference").asString());
      assertThat(booking.bookedAt()).isEqualTo(Instant.parse(first.body().get("bookedAt").asString()));
      assertThat(booking.shipTo() + " " + booking.poNumber()).isEqualTo("NORTHLINE PO-1");
      assertThat(booking.pieces()).isEqualTo(Map.of("HA-1001", 24));
    });
    assertThat(carrier.numbers()).isEqualTo(new Numbers(1, 1, 0, 0));
  }

  @Test
  void twentyRequestsWithOneKeyAtOnceAreOneBooking() throws Exception {
    List<Callable<Integer>> requests = IntStream.range(0, 20)
        .<Callable<Integer>>mapToObj(i -> () -> book("k1", "PO-1").status()).toList();
    try (var threads = Executors.newFixedThreadPool(20)) {
      List<Integer> answers = threads.invokeAll(requests).stream().map(done -> done.resultNow()).toList();

      assertThat(answers).containsOnlyOnce(201).allMatch(status -> List.of(200, 201, 409).contains(status));
    }
    assertThat(carrier.bookings()).hasSize(1);
    assertThat(carrier.numbers().repeatedRequests()).isEqualTo(19);
  }

  @Test
  void aRefusedKeyStaysRefused() throws Exception {
    carrier.set(Faults.parse(List.of("refuseEvery=5")));
    Answer first = book("k1", "PO-1-00010");
    carrier.set(Faults.NONE);

    assertThat(first.status()).isEqualTo(422);
    assertThat(first.body().get("reason").asString()).isEqualTo("no truck on that day");
    assertThat(book("k1", "PO-1-00010")).isEqualTo(first);
    assertThat(cancel("k1").status()).isEqualTo(404);
    assertThat(carrier.bookings()).isEmpty();
  }

  @Test
  void aCancelledKeyIsNeverBookedAgain() throws Exception {
    book("k1", "PO-1");

    assertThat(cancel("k1").status()).isEqualTo(204);
    assertThat(cancel("k1").status()).as("the second time").isEqualTo(204);
    assertThat(book("k1", "PO-1").status()).isEqualTo(409);
    assertThat(carrier.bookings()).isEmpty();
  }

  @Test
  void cancellingWhatItNeverHadIs404() throws Exception {
    assertThat(cancel("nobody").status()).isEqualTo(404);
  }

  private enum Fault { DELAY, REFUSE, IGNORE, ANSWER_LATE, BOOK_LATE, FAIL_CANCELS, FAIL_ALL }

  @ParameterizedTest
  @EnumSource
  void everyFaultDoesWhatItsNameSays(Fault fault) throws Exception {
    switch (fault) {
      case DELAY -> {
        carrier.set(Faults.parse(List.of("delayMs=700")));
        assertThat(secondsFor(() -> book("k1", "PO-1"))).isBetween(0.7, 30.0);
      }
      case REFUSE -> {
        carrier.set(Faults.parse(List.of("refuseEvery=5")));
        assertThat(List.of(book("k1", "PO-1-00004").status(), book("k2", "PO-1-00005").status()))
            .containsExactly(201, 422);
      }
      case IGNORE -> {
        carrier.set(Faults.parse(List.of("ignoreEvery=5")));
        assertThat(book("k1", "PO-1-00004").status()).isEqualTo(201);
        assertThatThrownBy(() -> hangUp("k2", "PO-1-00005", 1)).isInstanceOf(HttpTimeoutException.class);
        assertThat(cancel("k2").status()).isEqualTo(404);
        carrier.set(Faults.NONE);
        assertThat(book("k2", "PO-1-00005").status()).as("it had not even noticed it").isEqualTo(201);
      }
      case ANSWER_LATE -> {
        carrier.set(Faults.parse(List.of("answerLateEvery=5")));
        assertThatThrownBy(() -> hangUp("k1", "PO-1-00005", 1)).isInstanceOf(HttpTimeoutException.class);
        assertThat(carrier.bookings()).hasSize(1);
        assertThat(secondsFor(() -> book("k1", "PO-1-00005"))).as("only the first answer is late").isLessThan(9);
        assertThat(secondsFor(() -> book("k2", "PO-1-00010"))).isGreaterThan(10);
      }
      case BOOK_LATE -> {
        carrier.set(Faults.parse(List.of("bookLateEvery=5")));
        assertThatThrownBy(() -> hangUp("k1", "PO-1-00005", 1)).isInstanceOf(HttpTimeoutException.class);
        assertThat(book("k1", "PO-1-00005").status()).as("still working on it").isEqualTo(409);
        Instant asked = Instant.now();
        assertThat(cancel("k1").status()).isEqualTo(404);
        waitUntil(() -> carrier.bookings().size() == 1);
        assertThat(carrier.bookings().getFirst().bookedAt()).isAfter(asked.plusSeconds(5));
        assertThat(carrier.numbers().lateBookings()).isEqualTo(1);
        assertThat(cancel("k1").status()).isEqualTo(204);
      }
      case FAIL_CANCELS -> {
        carrier.set(Faults.parse(List.of("failCancels=2")));
        book("k1", "PO-1");
        assertThat(List.of(cancel("k1").status(), cancel("k1").status(), cancel("k1").status()))
            .containsExactly(503, 503, 204);
        assertThat(cancel("k2").status()).as("each key for itself").isEqualTo(503);
        assertThat(carrier.numbers().failedCancels()).isEqualTo(3);
      }
      case FAIL_ALL -> {
        carrier.set(Faults.parse(List.of("failAll=true")));
        assertThat(List.of(book("k1", "PO-1").status(), cancel("k1").status(), list(null).status()))
            .containsOnly(503);
        assertThat(ask(HttpRequest.newBuilder(at("/health"))).status()).isEqualTo(200);
        assertThat(ask(HttpRequest.newBuilder(at("/numbers"))).status()).isEqualTo(200);
      }
    }
  }

  private void hangUp(String key, String po, int seconds) throws Exception {
    http.send(booking(key, po).timeout(Duration.ofSeconds(seconds)).build(), BodyHandlers.ofString());
  }

  private static double secondsFor(Callable<?> work) throws Exception {
    long start = System.nanoTime();
    work.call();
    return (System.nanoTime() - start) / 1e9;
  }

  private static void waitUntil(Callable<Boolean> condition) throws Exception {
    Instant until = Instant.now().plus(LONG);
    while (!condition.call()) {
      assertThat(Instant.now()).isBefore(until);
      Thread.sleep(50);
    }
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', textBlock = """
      refuseEvry=5  | refuseEvry
      refuseEvery=x | x is not a number
      refuseEvery=-1 | -1 is not a number
      failAll=yes   | true or false
      ignoreEvery   | ignoreEvery does not look like name=value
      """)
  void faultsNameWhatIsWrong(String word, String expected) {
    assertThatThrownBy(() -> Faults.parse(List.of(word))).isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(expected);
  }

  @Test
  void faultsThatAreNotNamedAreAsUsual() {
    assertThat(Faults.parse(List.of("normal"))).isEqualTo(Faults.NONE);
    assertThat(Faults.parse(List.of("ignoreEvery=5", "failCancels=2")))
        .isEqualTo(new Faults(50, 0, 5, 0, 0, 2, false));
  }

  @Test
  void aPoNumberWithoutDigitsIsNeverChosen() {
    assertThat(Faults.chosen(1, "PO")).isFalse();
    assertThat(Faults.chosen(5, "PO-1-00010")).isTrue();
    assertThat(Faults.chosen(5, "PO-5-00011")).as("only the last group counts").isFalse();
    assertThat(Faults.chosen(5, "10-A")).isTrue();
    assertThat(Faults.chosen(5, "123456789012345678901234567890")).isTrue();
    assertThat(Faults.chosen(0, "PO-0")).as("0 is never").isFalse();
  }

  @Test
  void bookingsSurviveARestart() throws Exception {
    Answer kept = book("k1", "PO-1");
    book("k2", "PO-2");
    cancel("k2");
    carrier.set(Faults.parse(List.of("refuseEvery=1")));
    book("k3", "PO-3");
    List<Booking> before = carrier.bookings();

    restart();

    assertThat(carrier.bookings()).isEqualTo(before).hasSize(1);
    assertThat(book("k1", "PO-1")).isEqualTo(new Answer(200, kept.body()));
    assertThat(book("k2", "PO-2").status()).isEqualTo(409);
    assertThat(book("k3", "PO-3").status()).isEqualTo(422);
    assertThat(book("k4", "PO-4").body().get("reference").asString()).as("references go on rising, and no fault is kept")
        .isGreaterThan(kept.body().get("reference").asString());
  }

  @Test
  void aHalfWrittenLastLineIsIgnored() throws Exception {
    book("k1", "PO-1");
    carrier.close();
    Files.writeString(folder.resolve("journal"), "{\"what\":\"BOOKED\",\"key\":\"k", StandardOpenOption.APPEND);
    start();

    assertThat(carrier.bookings()).extracting(Booking::key).containsExactly("k1");
    book("k2", "PO-2");
    restart();
    assertThat(carrier.bookings()).as("the next line did not end up behind the half one").extracting(Booking::key)
        .containsExactly("k1", "k2");
  }

  @Test
  void theListComesInPages() throws Exception {
    carrier.set(Faults.parse(List.of("delayMs=0")));
    try (var threads = Executors.newFixedThreadPool(8)) {
      CompletableFuture.allOf(IntStream.rangeClosed(1, 1001).mapToObj(i -> CompletableFuture.runAsync(() -> {
        try {
          book("k" + i, "PO-" + i);
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
      }, threads)).toArray(CompletableFuture[]::new)).get();
    }

    JsonNode first = list(null).body();
    JsonNode second = list(first.get(999).get("reference").asString()).body();
    JsonNode end = list(second.get(0).get("reference").asString()).body();

    assertThat(List.of(first.size(), second.size(), end.size())).containsExactly(1000, 1, 0);
    List<String> references = Stream.concat(first.valueStream(), second.valueStream())
        .map(b -> b.get("reference").asString()).toList();
    assertThat(references).isSorted().doesNotHaveDuplicates();
    assertThat(first.get(0).propertyNames()).containsExactlyInAnyOrder("key", "reference", "bookedAt");
  }

  @Test
  void aClientCanWatchAndDisturbIt() throws Exception {
    var control = new CarrierControl(URI.create("http://localhost:" + carrier.port()));
    book("k1", "PO-1");

    control.set(Faults.parse(List.of("failAll=true")));

    assertThat(control.faults()).isEqualTo(Faults.parse(List.of("failAll=true")));
    assertThat(control.bookings()).isEqualTo(carrier.bookings()).hasSize(1);
    assertThat(control.numbers()).isEqualTo(new Numbers(1, 0, 0, 0));
  }
}
