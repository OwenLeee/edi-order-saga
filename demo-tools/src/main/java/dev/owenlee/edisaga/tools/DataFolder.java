package dev.owenlee.edisaga.tools;

import dev.owenlee.edisaga.edi.InboundMessage;
import dev.owenlee.edisaga.edi.InterchangeReader;
import dev.owenlee.edisaga.edi.RetailerProfile;
import dev.owenlee.edisaga.edi.Segment;
import dev.owenlee.edisaga.edi.UnreadableFileException;
import dev.owenlee.edisaga.tools.Facts.Answer;
import dev.owenlee.edisaga.tools.Facts.ArchivedFile;
import dev.owenlee.edisaga.tools.OrderGenerator.OrderFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.stream.Stream;

/** The folders that the retailers see, and the archive. */
final class DataFolder {

  private static final String ACCEPTED = "29";

  private final Path data;

  DataFolder(Path data) {
    this.data = data;
  }

  /** Writes all files under another name first, so that they all appear at the same moment and none is half there. */
  void send(List<OrderFile> files) throws IOException {
    List<Path> unfinished = new ArrayList<>();
    for (OrderFile file : files) {
      Path inbox = Files.createDirectories(data.resolve("inbox").resolve(file.retailer().name()));
      unfinished.add(Files.writeString(inbox.resolve(file.name() + ".tmp"), file.text(),
          StandardCharsets.ISO_8859_1));
    }
    for (Path path : unfinished) {
      String name = path.getFileName().toString();
      Files.move(path, path.resolveSibling(name.substring(0, name.length() - ".tmp".length())),
          StandardCopyOption.ATOMIC_MOVE);
    }
  }

  /** Files that are not finished: in the inbox, or moved out of it but not yet in the archive. */
  int waiting() throws IOException {
    int waiting = 0;
    for (RetailerProfile retailer : RetailerProfile.values()) {
      waiting += filesIn("inbox", retailer, name -> name.toLowerCase(Locale.ROOT).endsWith(".edi")).size();
      waiting += filesIn("working", retailer, name -> true).size();
    }
    return waiting;
  }

  /** Receipt numbers of the CONTRL files. */
  List<Long> contrls() throws IOException {
    List<Long> receipts = new ArrayList<>();
    for (RetailerProfile retailer : RetailerProfile.values()) {
      for (Path file : filesIn("outbox", retailer, name -> name.matches("CONTRL-\\d+\\.edi"))) {
        only(file, "CONTRL:D:3:UN");
        receipts.add(Long.parseLong(file.getFileName().toString().replaceAll("\\D", "")));
      }
    }
    return receipts;
  }

  /** What the ORDRSP files say, read from the files themselves. */
  List<Answer> answers() throws IOException {
    List<Answer> answers = new ArrayList<>();
    for (RetailerProfile retailer : RetailerProfile.values()) {
      for (Path file : filesIn("outbox", retailer, name -> name.matches("ORDRSP-.*\\.edi"))) {
        Segment bgm = only(file, "ORDRSP:D:01B:UN").segments().get(1);
        answers.add(new Answer(retailer.name(), bgm.get(2, 1), bgm.get(3, 1).equals(ACCEPTED)));
      }
    }
    return answers;
  }

  private static InboundMessage only(Path file, String type) throws IOException {
    List<InboundMessage> messages = new ArrayList<>();
    try {
      InterchangeReader.read(Files.readString(file, StandardCharsets.ISO_8859_1), messages::add);
    } catch (UnreadableFileException e) {
      throw new IOException(file + " cannot be read", e);
    }
    if (messages.size() != 1 || !messages.getFirst().type().equals(type)) {
      throw new IOException(file + " is not one " + type + " message");
    }
    return messages.getFirst();
  }

  List<ArchivedFile> archive() throws IOException {
    List<ArchivedFile> archive = new ArrayList<>();
    for (RetailerProfile retailer : RetailerProfile.values()) {
      for (boolean cameAgain : new boolean[] {false, true}) {
        String folder = "archive/" + retailer + (cameAgain ? "/again" : "");
        for (Path file : filesIn(data.resolve(folder), name -> name.matches("(?s)\\d+-.*"))) {
          String name = file.getFileName().toString();
          byte[] content = Files.readAllBytes(file);
          archive.add(new ArchivedFile(Long.parseLong(name.substring(0, name.indexOf('-'))), cameAgain,
              sha256(content), countMessages(new String(content, StandardCharsets.ISO_8859_1))));
        }
      }
    }
    return archive;
  }

  private static String sha256(byte[] content) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Counts UNH segments with nothing but the rules for separators. It does not use our own reader on purpose: a
   * mistake in there would otherwise be made on both sides of the comparison.
   */
  private static int countMessages(String text) {
    boolean ownSeparators = text.startsWith("UNA") && text.length() >= 9;
    char release = ownSeparators ? text.charAt(6) : '?';
    char end = ownSeparators ? text.charAt(8) : '\'';
    int count = 0;
    StringBuilder segment = new StringBuilder();
    for (int i = ownSeparators ? 9 : 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == release) {
        i++;
        segment.append('_');
      } else if (c == end) {
        if (segment.toString().stripLeading().startsWith("UNH")) {
          count++;
        }
        segment.setLength(0);
      } else {
        segment.append(c);
      }
    }
    return count;
  }

  private List<Path> filesIn(String kind, RetailerProfile retailer, Predicate<String> name) throws IOException {
    return filesIn(data.resolve(kind).resolve(retailer.name()), name);
  }

  private static List<Path> filesIn(Path folder, Predicate<String> name) throws IOException {
    if (!Files.isDirectory(folder)) {
      return List.of();
    }
    try (Stream<Path> files = Files.list(folder)) {
      return files.filter(Files::isRegularFile).filter(f -> name.test(f.getFileName().toString())).sorted().toList();
    }
  }
}
