package dev.owenlee.edisaga.shipment;

import dev.owenlee.edisaga.contracts.ShipmentResult;
import dev.owenlee.edisaga.contracts.StockLine;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.json.JsonMapper;

/** Hands every call to the real client of whichever carrier a test wants, writes it down, and can hold it. */
class WatchedCarrier extends Carrier {

  private static final URI NOBODY = URI.create("http://localhost:1");

  final List<String> calls = new CopyOnWriteArrayList<>();
  /** What a test does around a call. */
  volatile Function<Supplier<ShipmentResult>, ShipmentResult> around = Supplier::get;
  /** What a test does instead of asking for the list; null: the real one. */
  volatile Function<String, Page> list;
  private volatile Carrier real = client(NOBODY);

  WatchedCarrier() {
    super(JsonMapper.builder().build(), NOBODY, Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(10));
  }

  /** With the waiting times of the real settings. */
  static Carrier client(URI carrier) {
    return new Carrier(JsonMapper.builder().build(), carrier, Duration.ofSeconds(1), Duration.ofSeconds(2),
        Duration.ofSeconds(10));
  }

  void callsGoTo(int port) {
    real = client(URI.create("http://localhost:" + port));
  }

  void reset(int port) {
    calls.clear();
    around = Supplier::get;
    list = null;
    callsGoTo(port);
  }

  @Override
  ShipmentResult book(UUID key, String shipTo, String poNumber, List<StockLine> pieces) {
    calls.add("book " + key);
    return around.apply(() -> real.book(key, shipTo, poNumber, pieces));
  }

  @Override
  ShipmentResult cancel(UUID key) {
    calls.add("cancel " + key);
    return around.apply(() -> real.cancel(key));
  }

  @Override
  Page bookingsAfter(String reference) {
    return list != null ? list.apply(reference) : real.bookingsAfter(reference);
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class Config {

    @Bean
    @Primary
    WatchedCarrier watchedCarrier() {
      return new WatchedCarrier();
    }
  }
}
