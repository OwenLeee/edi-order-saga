package dev.owenlee.edisaga.carrier;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.stream.Stream;
import tools.jackson.databind.json.JsonMapper;

/** What the carrier has decided, one JSON line each, so that it knows it again after a restart. */
final class Journal implements AutoCloseable {

  enum What { BOOKED, REFUSED, CANCELLED }

  /** @param booking only with BOOKED */
  record Line(What what, String key, Booking booking) {}

  private final JsonMapper json;
  private final RandomAccessFile file;

  /** Hands every line that is there to the reader, then waits for new ones. */
  Journal(Path path, JsonMapper json, Consumer<Line> reader) throws IOException {
    this.json = json;
    file = new RandomAccessFile(path.toFile(), "rw");
    cutHalfALine();
    try (Stream<String> lines = Files.lines(path)) {
      lines.map(line -> json.readValue(line, Line.class)).forEach(reader);
    }
    file.seek(file.length());
  }

  /** The program may have died while it wrote. Nobody was told about that line, and the next one needs a clean start. */
  private void cutHalfALine() throws IOException {
    long end = file.length();
    while (end > 0) {
      file.seek(end - 1);
      if (file.read() == '\n') {
        break;
      }
      end--;
    }
    file.setLength(end);
  }

  void write(Line line) throws IOException {
    file.write((json.writeValueAsString(line) + "\n").getBytes(StandardCharsets.UTF_8));
  }

  @Override
  public void close() throws IOException {
    file.close();
  }
}
