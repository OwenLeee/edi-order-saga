package dev.owenlee.edisaga.gateway;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Writes the saved answers to the outbox folders. An answer counts as given only when its file is really there, so
 * {@code written_at} is set last. A retailer never sees half a file: it gets its name when it is complete.
 */
@Component
class ReplyWriter {

  private static final Logger log = LoggerFactory.getLogger(ReplyWriter.class);
  private static final int BATCH = 200;

  private final JdbcClient jdbc;
  private final Folders folders;
  private Set<String> failedLastTime = Set.of();

  ReplyWriter(JdbcClient jdbc, Folders folders) {
    this.jdbc = jdbc;
    this.folders = folders;
  }

  private record Reply(long id, String retailer, String fileName) {}

  /**
   * Writes every waiting answer. When a retailer's folder fails, the others go on. Returns how many were written.
   *
   * <p>Only one text is in memory at a time: an answer can have several MB, and any number of them may be waiting.
   */
  synchronized int writeWaiting() {
    int written = 0;
    Set<String> failed = new HashSet<>();
    List<Reply> batch;
    do {
      batch = jdbc.sql("""
              select id, retailer, file_name from reply_file
              where (written_at is null or write_again) and retailer <> all (?)
              order by id limit ?""")
          .params(failed.toArray(String[]::new), BATCH)
          .query(Reply.class).list();
      for (Reply reply : batch) {
        if (!failed.contains(reply.retailer()) && write(reply, failed)) {
          written++;
        }
      }
    } while (batch.size() == BATCH);
    failedLastTime = failed;
    return written;
  }

  private boolean write(Reply reply, Set<String> failed) {
    Path folder = folders.outbox(reply.retailer());
    Path unfinished = folder.resolve(reply.fileName() + ".tmp");
    String content = jdbc.sql("select content from reply_file where id = ?").param(reply.id())
        .query(String.class).single();
    try {
      Files.writeString(unfinished, content, StandardCharsets.ISO_8859_1);
      Files.move(unfinished, folder.resolve(reply.fileName()), StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      failed.add(reply.retailer());
      if (!failedLastTime.contains(reply.retailer())) {
        log.error("{} cannot be written for {}, it is tried again until it can", reply.fileName(),
            reply.retailer(), e);
      }
      return false;
    }
    jdbc.sql("update reply_file set written_at = coalesce(written_at, now()), write_again = false where id = ?")
        .param(reply.id()).update();
    return true;
  }
}
