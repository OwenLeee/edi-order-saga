package dev.owenlee.edisaga.gateway;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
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

  /** @param oldest ids of the first few */
  record Overdue(long number, List<String> oldest) {}

  /** Accepted messages without an answer file that was really written. There may be very many. */
  Overdue overdue() {
    var number = new AtomicLong();
    List<String> oldest = jdbc.sql("""
            select edi_message_id, count(*) over () as number from edi_message m
            where status = 'ACCEPTED' and received_at < now() - make_interval(secs => ?)
              and not exists (select 1 from reply_file r
                              where r.edi_message_id = m.edi_message_id and r.kind = 'ORDRSP'
                                and r.written_at is not null)
            order by received_at, edi_message_id limit 5""")
        .param(overdueAfter.toMillis() / 1000.0).query((row, i) -> {
          number.set(row.getLong("number"));
          return row.getString("edi_message_id");
        }).list();
    return new Overdue(number.get(), oldest);
  }

  @Scheduled(fixedDelay = 60_000)
  void check() {
    Overdue overdue = overdue();
    if (overdue.number() > 0) {
      log.error("{} accepted messages have had no answer for more than {}, the oldest are {}", overdue.number(),
          inWords(overdueAfter), overdue.oldest());
    }
  }

  static String inWords(Duration time) {
    boolean minutes = time.toSeconds() >= 60 && time.toSeconds() % 60 == 0;
    long number = minutes ? time.toMinutes() : time.toSeconds();
    return number + (minutes ? " minute" : " second") + (number == 1 ? "" : "s");
  }
}
