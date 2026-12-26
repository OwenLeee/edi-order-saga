package dev.owenlee.edisaga.carrier;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;

/** Watches and disturbs a carrier that runs somewhere else. UncheckedIOException when it cannot be reached. */
public final class CarrierControl {

  private static final Duration SOON = Duration.ofSeconds(3);
  /** The list can be long. */
  private static final Duration PATIENT = Duration.ofSeconds(30);

  private final JsonMapper json = JsonMapper.builder().build();
  private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
      .connectTimeout(Duration.ofSeconds(2)).build();
  private final URI carrier;

  public CarrierControl(URI carrier) {
    this.carrier = carrier;
  }

  public void set(Faults faults) {
    ask(HttpRequest.newBuilder(carrier.resolve("/faults"))
        .PUT(BodyPublishers.ofByteArray(json.writeValueAsBytes(faults))), SOON);
  }

  public Faults faults() {
    return json.readValue(get("/faults", SOON), Faults.class);
  }

  public Numbers numbers() {
    return json.readValue(get("/numbers", SOON), Numbers.class);
  }

  /** All active bookings, with everything in them. */
  public List<Booking> bookings() {
    return List.of(json.readValue(get("/ledger", PATIENT), Booking[].class));
  }

  private byte[] get(String path, Duration within) {
    return ask(HttpRequest.newBuilder(carrier.resolve(path)), within);
  }

  private byte[] ask(HttpRequest.Builder request, Duration within) {
    try {
      HttpResponse<byte[]> answer = http.send(request.timeout(within).build(),
          BodyHandlers.ofByteArray());
      if (answer.statusCode() != 200) {
        throw new IOException("the carrier answered " + answer.statusCode());
      }
      return answer.body();
    } catch (IOException e) {
      throw new UncheckedIOException("the carrier cannot be reached: " + e, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }
}
