package dev.owenlee.edisaga.tools;

import static org.assertj.core.api.Assertions.assertThat;

import dev.owenlee.edisaga.contracts.OutcomeStatus;
import dev.owenlee.edisaga.edi.ContrlWriter;
import dev.owenlee.edisaga.edi.Interchange;
import dev.owenlee.edisaga.edi.OrdrspWriter;
import dev.owenlee.edisaga.tools.Facts.Answer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OutboxFolderTest {

  @TempDir Path data;

  private void put(String path, String text) throws Exception {
    Path file = data.resolve(path);
    Files.createDirectories(file.getParent());
    Files.writeString(file, text);
  }

  @Test
  void readsTheAnswersFromTheFilesThemselves() throws Exception {
    Instant now = Instant.parse("2026-12-24T18:02:11Z");
    put("outbox/NORTHLINE/CONTRL-000007.edi", ContrlWriter.write(new Interchange("NORTHLINE", "HARBOR", "R1"),
        "HBC000007", now, Optional.empty(), List.of()));
    put("outbox/NORTHLINE/ORDRSP-000007-0001.edi",
        OrdrspWriter.write("NORTHLINE", "R", now, "000007-0001", "PO+1", OutcomeStatus.ACCEPTED, null));
    put("outbox/BAYSIDE/ORDRSP-000008-0001.edi",
        OrdrspWriter.write("BAYSIDE", "R", now, "000008-0001", "PO-1", OutcomeStatus.REJECTED, "no '+29' for you"));
    put("outbox/BAYSIDE/ORDRSP-000008-0002.edi.tmp", "half");

    DataFolder folder = new DataFolder(data);

    assertThat(folder.contrls()).containsExactly(7L);
    assertThat(folder.answers()).containsExactlyInAnyOrder(new Answer("NORTHLINE", "000007-0001", true),
        new Answer("BAYSIDE", "000008-0001", false));
  }

  @Test
  void countsTheMessagesInArchivedFilesWithoutTheOnesThatCameAgain() throws Exception {
    String two = "UNB+UNOC:3+A+B+261224:1802+1'\nUNH+1+ORDERS'\nBGM+220+PO?'UNH+9'\nUNT+3+1'UNH+2+ORDERS'UNT+2+2'UNZ+2+1'";
    put("archive/NORTHLINE/000001-a.edi", two);
    put("archive/NORTHLINE/again/000001-2-a.edi", two);
    put("archive/ORCHARD/000002-b.edi", "UNA:*.? ~UNB*UNOC:3*A*B*261224:1802*1~\nUNH*1*ORDERS~UNT*2*1~UNZ*1*1~");
    put("archive/ORCHARD/000003-empty.edi", "");
    put("inbox/ORCHARD/c.edi", two);

    DataFolder folder = new DataFolder(data);

    assertThat(folder.messagesInArchive()).isEqualTo(java.util.Map.of(1L, 2, 2L, 1, 3L, 0));
    assertThat(folder.waitingInInbox()).isEqualTo(1);
  }
}
