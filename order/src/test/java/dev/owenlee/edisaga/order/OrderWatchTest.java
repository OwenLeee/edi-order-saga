package dev.owenlee.edisaga.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;

@ExtendWith(OutputCaptureExtension.class)
class OrderWatchTest extends OrderFixture {

  @Autowired Orders orders;
  private OrderWatch watch;

  @BeforeEach
  void aNewWatch() {
    watch = new OrderWatch(orders, flow);
  }

  /** Orders PO-1 to PO-n that wait for the carrier, and whose next try is due. */
  private void dueOrders(int from, int to, String lines) {
    jdbc.sql("""
        insert into purchase_order (retailer, po_number, state, cancel_at, lines, content_hash, opened_by, version,
                                    retry_at)
        select 'NORTHLINE', 'PO-' || i, 'BOOKING', now() + interval '1 day', ?::jsonb, 'x', '000001-0001', 2,
               now() - interval '1 second'
        from generate_series(?, ?) as i""").params(lines, from, to).update();
  }

  private static final String GOOD = "[{\"lineNumber\":1,\"sku\":\"HA-1001\",\"quantity\":24}]";

  private static List<String> errors(CapturedOutput output) {
    return output.getOut().lines().filter(l -> l.contains(" ERROR ")).toList();
  }

  @Test
  void itFindsOnlyWhatIsDue() {
    bookingOrder();
    assertThat(watch.check()).isZero();

    flow.shipmentReplied(reply(2, UNAVAILABLE));
    assertThat(watch.check()).isZero();
    set("retry_at = now() - interval '1 second'");
    assertThat(watch.check()).isEqualTo(1);
    set("reply_due_at = now() - interval '1 second'");
    assertThat(watch.check()).isEqualTo(1);
    set("cancel_at = now() - interval '1 second'");
    assertThat(watch.check()).isEqualTo(1);
    assertThat(watch.check()).isZero();

    assertThat(commands()).containsExactly("SetReservation 1", "BookShipment 2", "BookShipment 2", "BookShipment 2",
        "CancelShipment 3");
  }

  @Test
  void itGoesOnToTheLastOne() {
    dueOrders(1, 1201, GOOD);

    assertThat(watch.check()).isEqualTo(1201);
    assertThat(watch.check()).isZero();
  }

  @Test
  void manyBadOrdersDoNotStopTheWatch(CapturedOutput output) {
    dueOrders(1, 600, "\"nobody can read this\"");
    dueOrders(601, 601, GOOD);

    assertThat(watch.check()).isEqualTo(1);

    assertThat(bookings()).singleElement().satisfies(b -> assertThat(b.poNumber()).isEqualTo("PO-601"));
    assertThat(errors(output)).as("one line for all of them").singleElement().asString().contains("600 orders");

    assertThat(watch.check()).isZero();
    assertThat(errors(output)).as("they are left alone for a while").hasSize(1);
  }

  /** Every other order would fail in the same way, each after a long wait for a connection. */
  @Test
  void whenTheDatabaseIsDownItStopsAtTheFirstOrder() {
    dueOrders(1, 3, GOOD);
    var tried = new AtomicInteger();
    var down = new OrderFlow(null, null, null, null, null, null) {
      @Override
      boolean lookAgain(long orderId) {
        if (tried.incrementAndGet() <= 1) {
          throw new DataAccessResourceFailureException("no connection");
        }
        return flow.lookAgain(orderId);
      }
    };
    watch = new OrderWatch(orders, down);

    assertThatThrownBy(() -> watch.check()).isInstanceOf(DataAccessResourceFailureException.class);
    assertThat(tried).hasValue(1);
    assertThat(watch.check()).as("and nobody is left alone for it").isEqualTo(3);
  }

  @Test
  void theReportNamesTheFiveThatWaitLongest(CapturedOutput output) {
    dueOrders(1, 700, GOOD);
    watch.report();
    assertThat(errors(output)).isEmpty();
    set("needs_attention_since = now() - make_interval(mins => id::int - (select min(id)::int from purchase_order))");

    watch.report();

    assertThat(errors(output)).singleElement().asString().contains("700 orders need attention")
        .contains("[NORTHLINE PO-700, NORTHLINE PO-699, NORTHLINE PO-698, NORTHLINE PO-697, NORTHLINE PO-696]");
  }
}
