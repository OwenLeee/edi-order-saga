package dev.owenlee.edisaga.tools;

import static org.assertj.core.api.Assertions.assertThat;

import dev.owenlee.edisaga.carrier.Booking;
import dev.owenlee.edisaga.tools.Reconcile.Result;
import dev.owenlee.edisaga.tools.ReconcileTest.Draft;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Order B is not confirmed, and the carrier finishes a booking for it late. Everything else agrees. */
class CarrierPatienceTest {

  /** A small world with a clock of its own, in seconds. Reading takes 10, and the bookings are read after 5. */
  private static class SmallWorld implements CarrierPatience.World {

    final List<Integer> comparisons = new ArrayList<>();
    final List<Integer> lateBookings = new ArrayList<>();
    boolean comparisonsRemoveThem = true;
    int now;
    int until = 300;
    int reads;

    SmallWorld(int now) {
      this.now = now;
    }

    @Override
    public Facts read() {
      reads++;
      var draft = new Draft();
      now += 5;
      for (int finished : lateBookings) {
        boolean removed = comparisonsRemoveThem && comparisons.stream().anyMatch(c -> c >= finished && c <= now);
        if (finished <= now && !removed) {
          draft.bookings.add(ReconcileTest.booking("CR-" + finished, "B", 5));
        }
      }
      now += 5;
      return draft.facts();
    }

    @Override
    public Instant now() {
      return Instant.ofEpochSecond(now);
    }

    @Override
    public boolean waitForComparisonAfter(Instant moment) {
      int next = comparisons.stream().filter(c -> Instant.ofEpochSecond(c).isAfter(moment)).findFirst()
          .orElse(Integer.MAX_VALUE);
      now = Math.min(Math.max(now, next), until);
      return next <= until;
    }

    List<Result> failed() throws Exception {
      return CarrierPatience.check(this).stream().filter(r -> !r.passed()).toList();
    }
  }

  @Test
  void theComparisonFinishesWhileWeRead() throws Exception {
    var world = new SmallWorld(10);
    world.lateBookings.add(5);
    world.comparisons.addAll(List.of(17, 77));      // the bookings are read at 15, and we are done at 20

    assertThat(world.failed()).isEmpty();
    assertThat(world.reads).isEqualTo(2);
  }

  @Test
  void aComparisonThatStartedWhileWeReadWasTooEarlyForTheBooking() throws Exception {
    var world = new SmallWorld(10);
    world.comparisons.addAll(List.of(12, 72));
    world.lateBookings.add(14);                     // the bookings are read at 15

    assertThat(world.failed()).isEmpty();
  }

  @Test
  void theBookingIsFinishedAfterAComparisonThatStartedAfterTheLastOrderEnded() throws Exception {
    var world = new SmallWorld(10);
    world.comparisons.addAll(List.of(5, 65));       // the last order ended before 5
    world.lateBookings.add(7);

    assertThat(world.failed()).isEmpty();
  }

  @Test
  void anotherBookingIsFinishedWhileWeWait() throws Exception {
    var world = new SmallWorld(10);
    world.lateBookings.addAll(List.of(7, 66));
    world.comparisons.addAll(List.of(65, 125));     // we read again at 66

    assertThat(world.failed()).isEmpty();
    assertThat(world.reads).isEqualTo(3);
  }

  @Test
  void whatIsStillThereAfterAComparisonIsWrong() throws Exception {
    var world = new SmallWorld(10);
    world.lateBookings.add(7);
    world.comparisonsRemoveThem = false;
    world.comparisons.addAll(List.of(65, 125, 185, 245));

    assertThat(world.failed()).singleElement().satisfies(r -> {
      assertThat(r.number()).isEqualTo(5);
      assertThat(r.details()).singleElement().asString().contains("CR-7", "NORTHLINE B");
    });
    assertThat(world.reads).as("it does not wait until its time is up").isEqualTo(2);
  }

  @Test
  void itDoesNotWaitLongerThanItMay() throws Exception {
    var world = new SmallWorld(10);
    world.lateBookings.add(7);

    assertThat(world.failed()).extracting(Result::number).containsExactly(5);
    assertThat(world.now).isEqualTo(300);
    assertThat(world.reads).isEqualTo(1);
  }

  @Test
  void itDoesNotWaitWhenSomethingElseIsWrongToo() throws Exception {
    var world = new SmallWorld(10) {
      @Override
      public Facts read() {
        var draft = new Draft();
        draft.bookings.add(new Booking("key", "CR-7", "NORTHLINE", "B", Map.of("HA-1001", 5),
            Instant.EPOCH));
        draft.deadLetters = 1;
        return draft.facts();
      }
    };

    assertThat(world.failed()).extracting(Result::number).containsExactly(5, 7);
    assertThat(world.now).isEqualTo(10);
  }
}
