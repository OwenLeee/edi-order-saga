package dev.owenlee.edisaga.shipment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;
import dev.owenlee.edisaga.contracts.Envelope;
import dev.owenlee.edisaga.contracts.ShipmentResult;
import dev.owenlee.edisaga.contracts.ShipmentStatus;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;

@Timeout(180)
class ShipmentHandlerTest extends ShipmentFixture {

  @Autowired HikariDataSource pool;

  @Test
  void booksOnceAndAnswers() {
    handler.book(book(2));

    assertThat(sim.bookings()).singleElement().satisfies(booking -> {
      assertThat(booking.shipTo()).isEqualTo(RETAILER);
      assertThat(booking.poNumber()).isEqualTo(po);
      assertThat(booking.pieces()).isEqualTo(Map.of("HA-1001", 24, "HA-1002", 5));
    });
    assertThat(replies()).singleElement().satisfies(reply -> {
      assertThat(reply.version()).isEqualTo(2);
      assertThat(reply.ediMessageId()).isEqualTo("000007-0041");
      assertThat(reply.body().status()).isEqualTo(ShipmentStatus.BOOKED);
      assertThat(reply.body().carrierReference()).isEqualTo(sim.bookings().getFirst().reference());
    });
    assertThat(record()).isEqualTo("BOOKED 2");

    handler.book(book(2));

    assertThat(replies()).hasSize(2);
    assertThat(lastAnswer()).as("the same version again gets the same answer").isEqualTo(replies().getFirst().body());
    assertThat(carrier.calls).as("without asking the carrier again").hasSize(1);
  }

  @Test
  void aRepeatedMessageDoesNothing() {
    var command = book(2);
    handler.book(command);
    handler.book(command);

    assertThat(replies()).hasSize(1);
    assertThat(carrier.calls).hasSize(1);
  }

  @Test
  void aRefusalIsFinal() {
    faults("refuseEvery=1");
    handler.book(book(2));
    faults("normal");
    handler.book(book(2));

    assertThat(replies()).extracting(Envelope::body).containsExactly(
        new ShipmentResult(ShipmentStatus.REFUSED, null, null, "no truck on that day"),
        new ShipmentResult(ShipmentStatus.REFUSED, null, null, "no truck on that day"));
    assertThat(carrier.calls).hasSize(1);
    assertThat(record()).isEqualTo("REFUSED 2");
  }

  /** What CarrierTest shows one by one, here with what follows from it: a second try with the same key. */
  @Test
  void noAnswerIsUnavailableAndTheNextTryHasTheSameKey() throws Exception {
    faults("failAll=true");
    handler.book(book(2));
    carrier.callsGoTo(1);
    handler.book(book(2));
    List<String> odd = List.of("409 ", "200 <html>", "200 ", "201 {\"reference\":\"CR-1\"}");
    for (String answer : odd) {
      HttpServer server = serverThatSays(Integer.parseInt(answer.substring(0, 3)), answer.substring(4));
      carrier.callsGoTo(server.getAddress().getPort());
      handler.book(book(2));
      server.stop(0);
    }
    assertThat(answers()).hasSize(6).containsOnly("UNAVAILABLE 2");
    assertThat(record()).isEqualTo("BOOKING 2");

    faults("normal");
    carrier.callsGoTo(sim.port());
    handler.book(book(2));

    assertThat(answers()).last().isEqualTo("BOOKED 2");
    assertThat(carrier.calls).hasSize(7).containsOnly(carrier.calls.getFirst());
    assertThat(sim.bookings()).hasSize(1);
  }

  private static HttpServer serverThatSays(int status, String body) throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
    server.createContext("/", exchange -> {
      byte[] text = body.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(status, text.length == 0 ? -1 : text.length);
      exchange.getResponseBody().write(text);
      exchange.close();
    });
    server.start();
    return server;
  }

  @Test
  void bookedButHeardTooLate() {
    faults("answerLateEvery=1");
    handler.book(book(2));
    assertThat(lastAnswer()).isEqualTo(unavailable("no answer within 2 s"));
    Instant first = sim.bookings().getFirst().bookedAt();

    handler.book(book(2));

    assertThat(answers()).containsExactly("UNAVAILABLE 2", "BOOKED 2");
    assertThat(lastAnswer().bookedAt()).as("the time of the first booking")
        .isEqualTo(first.truncatedTo(ChronoUnit.MILLIS));
    assertThat(sim.bookings()).hasSize(1);
  }

  /** The carrier is held for as long as the test looks. */
  private final class Hold {
    final CountDownLatch began = new CountDownLatch(1);
    final CountDownLatch mayGoOn = new CountDownLatch(1);

    void here() {
      began.countDown();
      try {
        mayGoOn.await();
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  @Test
  void noConnectionIsInUseDuringTheCall() throws Exception {
    var hold = new Hold();
    carrier.around = call -> {
      hold.here();
      return call.get();
    };
    try (ExecutorService thread = Executors.newSingleThreadExecutor()) {
      try {
        Future<?> booking = thread.submit(() -> handler.book(book(2)));
        hold.began.await();

        // Schedules of the service borrow one for a moment, so look until there is none.
        await().atMost(LONG).until(() -> pool.getHikariPoolMXBean().getActiveConnections() == 0);
        assertThat(record()).as("written down before the call").isEqualTo("BOOKING 2");
        assertThat(jdbc.sql("select 1 from shipment where po_number = ? for update nowait").param(po)
            .query(Integer.class).single()).as("the row is not locked").isEqualTo(1);

        hold.mayGoOn.countDown();
        booking.get();
      } finally {
        hold.mayGoOn.countDown();
      }
    }
    assertThat(answers()).containsExactly("BOOKED 2");
  }

  @Test
  void dyingAfterTheCallBooksOnce() {
    outbox.failures = 1;
    var command = book(2);
    assertThatThrownBy(() -> handler.book(command)).hasMessage("the test broke the outbox");
    assertThat(replies()).isEmpty();
    assertThat(sim.bookings()).hasSize(1);

    handler.book(command);

    assertThat(answers()).containsExactly("BOOKED 2");
    assertThat(sim.bookings()).hasSize(1);
  }

  private ShipmentResult booked() {
    handler.book(book(2));
    return lastAnswer();
  }

  @Test
  void aBookingMadeInTimeIsKept() {
    ShipmentResult booked = booked();
    handler.cancel(cancel(3, booked.bookedAt().plusSeconds(1)));

    assertThat(answers()).containsExactly("BOOKED 2", "BOOKED 3");
    assertThat(lastAnswer()).isEqualTo(booked);
    assertThat(sim.bookings()).hasSize(1);
    assertThat(record()).isEqualTo("BOOKED 3");
  }

  @Test
  void aBookingMadeTooLateIsCancelled() {
    handler.cancel(cancel(3, booked().bookedAt().minusMillis(1)));

    assertThat(answers()).containsExactly("BOOKED 2", "CANCELLED 3");
    assertThat(sim.bookings()).isEmpty();
    assertThat(record()).isEqualTo("CANCELLED 3");
  }

  @Test
  void exactlyOnTheDateIsInTime() {
    handler.cancel(cancel(3, booked().bookedAt()));

    assertThat(answers()).containsExactly("BOOKED 2", "BOOKED 3");
  }

  @Test
  void withoutADateItIsUndoneInAnyCase() {
    booked();
    handler.cancel(cancel(3, null));

    assertThat(answers()).containsExactly("BOOKED 2", "CANCELLED 3");
    assertThat(sim.bookings()).isEmpty();
  }

  @Test
  void cancelsWithoutKnowingWhetherItWasBooked() {
    faults("answerLateEvery=1");
    handler.book(book(2));
    assertThat(sim.bookings()).as("booked, but we do not know").hasSize(1);
    assertThat(record()).isEqualTo("BOOKING 2");

    handler.cancel(cancel(3, Instant.now().plusSeconds(3600)));

    assertThat(answers()).containsExactly("UNAVAILABLE 2", "CANCELLED 3");
    assertThat(sim.bookings()).isEmpty();
  }

  @Test
  void cancellingWhatWasNeverAskedForDoesNotCallTheCarrier() {
    handler.cancel(cancel(3, Instant.now()));

    assertThat(answers()).containsExactly("CANCELLED 3");
    assertThat(carrier.calls).isEmpty();
  }

  @Test
  void aFailedCancellationIsTriedAgain() {
    Instant tooEarly = booked().bookedAt().minusSeconds(1);
    faults("failCancels=2");
    for (int i = 0; i < 3; i++) {
      handler.cancel(cancel(3, tooEarly));
    }

    assertThat(answers()).containsExactly("BOOKED 2", "UNAVAILABLE 3", "UNAVAILABLE 3", "CANCELLED 3");
    assertThat(sim.bookings()).isEmpty();
  }

  @Test
  void aBookingCommandAfterItsCancellationIsIgnored() {
    handler.cancel(cancel(3, Instant.now()));
    var late = book(2);
    handler.book(late);
    handler.book(late);

    assertThat(answers()).containsExactly("CANCELLED 3");
    assertThat(carrier.calls).isEmpty();
  }

  @Test
  void aSecondBookingForAnOrderIsNotPossibleYet() {
    handler.book(book(2));

    assertThatThrownBy(() -> handler.book(book(3))).isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(po);
    assertThat(record()).isEqualTo("BOOKED 2");
  }

  @Test
  void aResultForAnOlderCommandIsDropped() throws Exception {
    var hold = new Hold();
    carrier.around = call -> {
      hold.here();
      return call.get();
    };
    try (ExecutorService thread = Executors.newSingleThreadExecutor()) {
      try {
        Future<?> booking = thread.submit(() -> handler.book(book(2)));
        hold.began.await();
        carrier.around = call -> call.get();
        handler.cancel(cancel(3, Instant.now()));

        hold.mayGoOn.countDown();
        booking.get();
      } finally {
        hold.mayGoOn.countDown();
      }
    }
    assertThat(answers()).containsExactly("CANCELLED 3");
    assertThat(record()).isEqualTo("CANCELLED 3");
    assertThat(sim.bookings()).as("the carrier was slower than the cancellation").hasSize(1);

    assertThat(check.run()).hasValue(1);

    assertThat(sim.bookings()).isEmpty();
  }

  @Test
  void aResultForAnOlderCommandIsDroppedAlsoWhileTheNewerOneIsOpen() throws Exception {
    var hold = new Hold();
    carrier.around = call -> {
      ShipmentResult booked = call.get();
      hold.here();
      return booked;
    };
    try (ExecutorService thread = Executors.newSingleThreadExecutor()) {
      try {
        Future<?> booking = thread.submit(() -> handler.book(book(2)));
        hold.began.await();
        carrier.around = call -> call.get();
        faults("failAll=true");
        handler.cancel(cancel(3, Instant.now()));

        hold.mayGoOn.countDown();
        booking.get();
      } finally {
        hold.mayGoOn.countDown();
      }
    }
    assertThat(answers()).containsExactly("UNAVAILABLE 3");
    assertThat(record()).isEqualTo("CANCELLING 3");
  }

  @Test
  void aFinalAnswerCountsWhenTheOtherConsumerHeardNothing() throws Exception {
    var hold = new Hold();
    var number = new AtomicInteger();
    carrier.around = call -> {
      if (number.incrementAndGet() > 1) {
        return unavailable("answered 409");      // the carrier still works on the first request
      }
      ShipmentResult booked = call.get();
      hold.here();
      return booked;
    };
    var command = book(2);
    try (ExecutorService thread = Executors.newSingleThreadExecutor()) {
      try {
        Future<?> slow = thread.submit(() -> handler.book(command));
        hold.began.await();
        handler.book(command);
        assertThat(answers()).containsExactly("UNAVAILABLE 2");

        hold.mayGoOn.countDown();
        slow.get();
      } finally {
        hold.mayGoOn.countDown();
      }
    }
    assertThat(answers()).containsExactly("UNAVAILABLE 2", "BOOKED 2");
    assertThat(record()).isEqualTo("BOOKED 2");
    assertThat(sim.bookings()).hasSize(1);
  }

  @Test
  void theCarriersWordsAreCleaned() throws Exception {
    HttpServer server = serverThatSays(422, "{\"reason\":\"no\\u0000" + "x".repeat(5000) + "\"}");
    carrier.callsGoTo(server.getAddress().getPort());

    handler.book(book(2));
    server.stop(0);

    assertThat(answers()).containsExactly("REFUSED 2");
    assertThat(jdbc.sql("select reason from shipment where po_number = ?").param(po).query(String.class).single())
        .isEqualTo("no " + "x".repeat(197)).isEqualTo(lastAnswer().reason());
  }
}
