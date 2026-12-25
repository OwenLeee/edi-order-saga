package dev.owenlee.edisaga.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import dev.owenlee.edisaga.contracts.OutcomeStatus;
import dev.owenlee.edisaga.edi.ContrlWriter;
import dev.owenlee.edisaga.edi.Interchange;
import dev.owenlee.edisaga.edi.OrdrspWriter;
import dev.owenlee.edisaga.tools.Facts.Answer;
import dev.owenlee.edisaga.tools.Facts.ArchivedFile;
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
  void readsTheArchive() throws Exception {
    String two = "UNB+UNOC:3+A+B+261224:1802+1'\nUNH+1+ORDERS'\nBGM+220+PO?'UNH+9'\nUNT+3+1'UNH+2+ORDERS'UNT+2+2'UNZ+2+1'";
    put("archive/NORTHLINE/000001-a.edi", two);
    put("archive/NORTHLINE/again/000001-2-a.edi", two);
    put("archive/ORCHARD/000002-b.edi", "UNA:*.? ~UNB*UNOC:3*A*B*261224:1802*1~\nUNH*1*ORDERS~UNT*2*1~UNZ*1*1~");
    put("archive/ORCHARD/000003-empty.edi", "");

    DataFolder folder = new DataFolder(data);

    assertThat(folder.archive()).extracting(ArchivedFile::receiptNo, ArchivedFile::cameAgain, ArchivedFile::messages)
        .containsExactlyInAnyOrder(tuple(1L, false, 2), tuple(1L, true, 2), tuple(2L, false, 1), tuple(3L, false, 0));
    assertThat(folder.archive()).filteredOn(f -> f.receiptNo() == 3).singleElement()
        .extracting(ArchivedFile::sha256).as("SHA-256 of nothing")
        .isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
  }

  @Test
  void aNameInTheArchiveMayHaveALineBreak() throws Exception {
    put("archive/ORCHARD/000004-odd\nname.edi", "");

    assertThat(new DataFolder(data).archive()).extracting(ArchivedFile::receiptNo).containsExactly(4L);
  }

  @Test
  void countsWhatIsNotFinished() throws Exception {
    put("inbox/ORCHARD/a.edi", "");
    put("inbox/ORCHARD/B.EDI", "");
    put("inbox/ORCHARD/c.edi.tmp", "");
    put("working/NORTHLINE/1798193883681260_d0ef5d29_d.edi", "");

    assertThat(new DataFolder(data).waiting()).isEqualTo(3);
  }
}
