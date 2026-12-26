package dev.owenlee.edisaga.tools;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * The carrier can finish a booking after we cancelled it. Then it has one too many until our next comparison with its
 * list removes it, and that is not a mistake. So what check 5 complains about counts only when it is still there after
 * a comparison that started after we saw it.
 */
final class CarrierPatience {

  private static final int THE_CARRIER_AGREES = 5;

  private CarrierPatience() {}

  interface World {

    /** Everything there is to compare, as it is now. */
    Facts read() throws Exception;

    Instant now();

    /** Waits until a comparison that started after this moment has got through. False when time is up before. */
    boolean waitForComparisonAfter(Instant moment) throws Exception;
  }

  static List<Reconcile.Result> check(World world) throws Exception {
    Set<String> before = Set.of();
    while (true) {
      List<Reconcile.Result> results = Reconcile.check(world.read());
      // Only now, because the bookings were read at some moment before.
      Instant seen = world.now();
      List<Reconcile.Result> failed = results.stream().filter(r -> !r.passed()).toList();
      if (failed.size() != 1 || failed.getFirst().number() != THE_CARRIER_AGREES) {
        return results;
      }
      List<String> complaints = failed.getFirst().details();
      if (complaints.stream().anyMatch(before::contains) || !world.waitForComparisonAfter(seen)) {
        return results;
      }
      before = Set.copyOf(complaints);
    }
  }
}
