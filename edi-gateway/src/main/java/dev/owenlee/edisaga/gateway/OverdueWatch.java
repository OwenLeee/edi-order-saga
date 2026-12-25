package dev.owenlee.edisaga.gateway;

import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Whatever we accepted must get an answer. This finds the messages that have waited too long for theirs, no matter
 * in which service they are stuck.
 */
@Component
class OverdueWatch {

  private static final Logger log = LoggerFactory.getLogger(OverdueWatch.class);

  private final JdbcClient jdbc;
  private final Duration overdueAfter;

  OverdueWatch(JdbcClient jdbc, @Value("${edisaga.overdue-after}") Duration overdueAfter) {
    this.jdbc = jdbc;
    this.overdueAfter = overdueAfter;
  }

  /** Ids of accepted messages without an answer file that was really written, oldest first. */
  List<String> overdue() {
    return jdbc.sql("""
            select edi_message_id from edi_message m
            where status = 'ACCEPTED' and received_at < now() - make_interval(secs => ?)
              and not exists (select 1 from reply_file r
                              where r.edi_message_id = m.edi_message_id and r.kind = 'ORDRSP'
                                and r.written_at is not null)
            order by received_at, edi_message_id""")
        .param(overdueAfter.toMillis() / 1000.0).query(String.class).list();
  }

  @Scheduled(fixedDelay = 60_000)
  void check() {
    List<String> overdue = overdue();
    if (!overdue.isEmpty()) {
      log.error("{} accepted messages have had no answer for more than {}: {}", overdue.size(), overdueAfter,
          overdue.subList(0, Math.min(5, overdue.size())));
    }
  }
}
