package dev.owenlee.edisaga.gateway;

import dev.owenlee.edisaga.contracts.OrderLine;
import dev.owenlee.edisaga.contracts.OrderReceived;
import dev.owenlee.edisaga.edi.EdiOrder;
import java.util.Comparator;
import org.springframework.stereotype.Component;

/** From the retailer's words to ours. The only place where cartons become pieces. */
@Component
class OrderTranslator {

  OrderReceived translate(EdiOrder order) {
    return new OrderReceived(order.cancelAt(), order.lines().stream()
        .map(line -> new OrderLine(line.lineNumber(), line.sku(), line.quantity() * line.piecesPerUnit()))
        .sorted(Comparator.comparingInt(OrderLine::lineNumber))
        .toList());
  }
}
