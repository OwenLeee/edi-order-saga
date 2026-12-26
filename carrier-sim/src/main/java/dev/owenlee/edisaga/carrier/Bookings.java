package dev.owenlee.edisaga.carrier;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import tools.jackson.databind.json.JsonMapper;

/** What the carrier knows about each key. A key leads to one booking for ever, and is never used again. */
final class Bookings implements AutoCloseable {

  enum State { WORKING, BOOKED, REFUSED, CANCELLED }

  /** @param askedToCancel opens when somebody cancels while we are still working */
  record Entry(State state, Booking booking, CountDownLatch askedToCancel) {}

  private final Map<String, Entry> entries = new HashMap<>();
  private final TreeMap<String, Booking> active = new TreeMap<>();
  private final Map<String, Integer> failedCancels = new HashMap<>();
  private final Journal journal;
  private long lastReference;
  private long repeated;
  private long allFailedCancels;
  private long late;

  Bookings(Path path, JsonMapper json) throws IOException {
    journal = new Journal(path, json, this::remember);
  }

  private void remember(Journal.Line line) {
    Entry before = entries.get(line.key());
    entries.put(line.key(), new Entry(State.valueOf(line.what().name()), line.booking(), null));
    if (line.what() == Journal.What.BOOKED) {
      active.put(line.booking().reference(), line.booking());
      lastReference = Long.parseLong(line.booking().reference().substring("CR-".length()));
    } else if (before != null && before.booking() != null) {
      active.remove(before.booking().reference());
    }
  }

  private void decide(Journal.Line line) throws IOException {
    journal.write(line);      // first: what we have said must still be true after a restart
    remember(line);
  }

  /** What we knew about the key; null when it is new, and then we work on it from now on. */
  synchronized Entry begin(String key) {
    Entry known = entries.putIfAbsent(key, new Entry(State.WORKING, null, new CountDownLatch(1)));
    if (known != null) {
      repeated++;
    }
    return known;
  }

  synchronized Entry find(String key) {
    return entries.get(key);
  }

  synchronized Booking book(String key, String shipTo, String poNumber, Map<String, Integer> pieces, boolean tooLate)
      throws IOException {
    var booking = new Booking(key, "CR-%08d".formatted(lastReference + 1), shipTo, poNumber, pieces, Instant.now());
    decide(new Journal.Line(Journal.What.BOOKED, key, booking));
    late += tooLate ? 1 : 0;
    return booking;
  }

  synchronized void refuse(String key) throws IOException {
    decide(new Journal.Line(Journal.What.REFUSED, key, null));
  }

  /** False when there is no such booking, or not yet. */
  synchronized boolean cancel(String key) throws IOException {
    Entry known = entries.get(key);
    if (known == null || known.state() == State.REFUSED) {
      return false;
    }
    if (known.state() == State.WORKING) {
      known.askedToCancel().countDown();
      return false;
    }
    if (known.state() == State.BOOKED) {
      decide(new Journal.Line(Journal.What.CANCELLED, key, null));
    }
    return true;
  }

  /** True for the first so many cancellations of each key. */
  synchronized boolean failsToCancel(String key, int times) {
    if (failedCancels.getOrDefault(key, 0) >= times) {
      return false;
    }
    failedCancels.merge(key, 1, Integer::sum);
    allFailedCancels++;
    return true;
  }

  synchronized List<Booking> activeAfter(String reference, int most) {
    return active.tailMap(reference, false).values().stream().limit(most).toList();
  }

  synchronized List<Booking> allActive() {
    return List.copyOf(active.values());
  }

  synchronized Numbers numbers() {
    return new Numbers(active.size(), repeated, allFailedCancels, late);
  }

  @Override
  public synchronized void close() throws IOException {
    journal.close();
  }
}
