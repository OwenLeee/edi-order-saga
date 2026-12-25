package dev.owenlee.edisaga.tools;

import static org.assertj.core.api.Assertions.assertThat;

import dev.owenlee.edisaga.tools.Facts.Answer;
import dev.owenlee.edisaga.tools.Facts.ArchivedFile;
import dev.owenlee.edisaga.tools.Facts.Message;
import dev.owenlee.edisaga.tools.Facts.Order;
import dev.owenlee.edisaga.tools.Facts.ReceivedFile;
import dev.owenlee.edisaga.tools.Facts.Stock;
import dev.owenlee.edisaga.tools.Reconcile.Result;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** Starts from numbers that agree, changes one thing, and expects the right check to notice. */
class ReconcileTest {

  /** The same facts as {@link Facts}, but changeable. */
  private static class Draft {
    int waiting = 0;
    // File 1: orders A and B and a broken one. File 2: A again, and B with other content. File 3 is unreadable.
    Map<Long, Integer> messagesInArchive = new TreeMap<>(Map.of(1L, 3, 2L, 2, 3L, 0));
    List<ArchivedFile> cameAgain = new ArrayList<>(List.of(new ArchivedFile(1, true, "hash 1", 3)));
    Map<Long, String> otherHash = new HashMap<>();
    List<ReceivedFile> files = new ArrayList<>(List.of(new ReceivedFile(1, "NORTHLINE", true, "hash 1"),
        new ReceivedFile(2, "NORTHLINE", true, "hash 2"), new ReceivedFile(3, "NORTHLINE", false, "hash 3")));
    List<Message> messages = new ArrayList<>(List.of(
        new Message("000001-0001", "NORTHLINE", "A", true, "content A"),
        new Message("000001-0002", "NORTHLINE", "B", true, "content B"),
        new Message("000001-0003", "NORTHLINE", null, false, null),
        new Message("000002-0001", "NORTHLINE", "A", true, "content A"),
        new Message("000002-0002", "NORTHLINE", "B", true, "other content")));
    List<Order> orders = new ArrayList<>(List.of(
        new Order("NORTHLINE", "A", "CONFIRMED", "content A"), new Order("NORTHLINE", "B", "REJECTED", "content B")));
    Map<String, Long> confirmedPieces = new HashMap<>(Map.of("HA-1001", 24L));
    List<Stock> stock = new ArrayList<>(List.of(new Stock("HA-1001", 100, 76), new Stock("HA-1002", 100, 100)));
    List<Long> contrls = new ArrayList<>(List.of(1L, 2L, 3L));
    List<Answer> answers = new ArrayList<>(List.of(
        new Answer("NORTHLINE", "000001-0001", true), new Answer("NORTHLINE", "000001-0002", false),
        new Answer("NORTHLINE", "000002-0001", true), new Answer("NORTHLINE", "000002-0002", false)));
    long deadLetters = 0;

    Facts facts() {
      List<ArchivedFile> archive = new ArrayList<>(cameAgain);
      messagesInArchive.forEach((receipt, count) -> archive.add(
          new ArchivedFile(receipt, false, otherHash.getOrDefault(receipt, "hash " + receipt), count)));
      return new Facts(waiting, archive, files, messages, orders, confirmedPieces, stock, contrls,
          answers, deadLetters);
    }
  }

  /** Changes one thing and returns the text of the only check that fails. */
  private static String failure(int number, Consumer<Draft> change) {
    Draft draft = new Draft();
    change.accept(draft);
    List<Result> failed = Reconcile.check(draft.facts()).stream().filter(r -> !r.passed()).toList();
    assertThat(failed).extracting(Result::number).containsExactly(number);
    return failed.getFirst().text() + " " + failed.getFirst().details();
  }

  @Test
  void numbersThatAgreePassEveryCheck() {
    assertThat(Reconcile.check(new Draft().facts())).extracting(Result::number).containsExactly(1, 2, 3, 4, 6, 7);
    assertThat(Reconcile.check(new Draft().facts())).allMatch(Result::passed);
  }

  @Test
  void aMessageLostBetweenFileAndDatabase() {
    assertThat(failure(1, d -> d.messagesInArchive.put(1L, 4))).contains("6", "5", "000001");
  }

  @Test
  void aFileThatWasNeverArchivedOrNeverTakenIn() {
    assertThat(failure(1, d -> d.messagesInArchive.remove(3L))).contains("000003");
    assertThat(failure(1, d -> d.messagesInArchive.put(9L, 0))).contains("000009");
    assertThat(failure(1, d -> d.waiting = 2)).contains("2");
  }

  @Test
  void anArchivedFileThatIsNotTheOneThatWasRead() {
    assertThat(failure(1, d -> d.otherHash.put(2L, "other"))).contains("000002", "not the one that was read");
    assertThat(failure(1, d -> d.otherHash.put(3L, "other"))).as("a refused file").contains("000003");
    assertThat(failure(1, d -> d.cameAgain.add(new ArchivedFile(2, true, "other", 2)))).contains("000002");
  }

  @Test
  void anAcceptedMessageWithoutAnOrder() {
    assertThat(failure(2, d -> {
      d.messages.add(new Message("000001-0004", "NORTHLINE", "C", true, "content C"));
      d.messagesInArchive.put(1L, 4);
      d.answers.add(new Answer("NORTHLINE", "000001-0004", false));
    })).contains("5", "4", "NORTHLINE C");
  }

  @Test
  void anOrderThatNobodySent() {
    assertThat(failure(2, d -> d.orders.add(new Order("BAYSIDE", "A", "REJECTED", "x")))).contains("BAYSIDE A");
  }

  @Test
  void anOrderThatHasNotEnded() {
    assertThat(failure(3, d -> {
      d.orders.set(1, new Order("NORTHLINE", "B", "RESERVING", "content B"));
    })).contains("1", "NORTHLINE B");
  }

  @Test
  void stockThatDoesNotAddUp() {
    assertThat(failure(4, d -> d.stock.set(0, new Stock("HA-1001", 100, 52)))).contains("HA-1001", "100", "76");
    assertThat(failure(4, d -> d.confirmedPieces.put("HA-7777", 5L))).contains("HA-7777");
  }

  @Test
  void answersThatAreMissingOrTooMany() {
    assertThat(failure(6, d -> d.contrls.remove(2L))).contains("3", "2", "000002");
    assertThat(failure(6, d -> d.answers.removeFirst())).contains("4", "3", "000001-0001");
    assertThat(failure(6, d -> d.answers.add(new Answer("NORTHLINE", "000001-0003", false)))).contains("000001-0003");
    assertThat(failure(6, d -> d.answers.set(0, new Answer("BAYSIDE", "000001-0001", true)))).contains("000001-0001");
  }

  @Test
  void answersThatSayTheWrongThing() {
    assertThat(failure(6, d -> d.answers.set(0, new Answer("NORTHLINE", "000001-0001", false))))
        .contains("000001-0001", "CONFIRMED");
    assertThat(failure(6, d -> d.answers.set(1, new Answer("NORTHLINE", "000001-0002", true))))
        .contains("000001-0002", "REJECTED");
    assertThat(failure(6, d -> {
      d.messages.set(3, new Message("000002-0001", "NORTHLINE", "A", true, "changed content"));
    })).as("other content must never be accepted").contains("000002-0001");
  }

  @Test
  void deadLetters() {
    assertThat(failure(7, d -> d.deadLetters = 2)).contains("2");
  }
}
