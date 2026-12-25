package dev.owenlee.edisaga.edi;

import static dev.owenlee.edisaga.edi.InterchangeWriter.of;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

/** Writes order files the way each retailer does. Used by the demo and the tests. */
public final class OrdersWriter {

  private OrdersWriter() {}

  /** IllegalArgumentException when the retailer's format cannot express an order. */
  public static String write(RetailerProfile retailer, String controlReference, Instant now, List<EdiOrder> orders) {
    var writer = new InterchangeWriter(retailer.separators, retailer.writesUna, retailer.name(),
        InterchangeWriter.US, controlReference, now);
    for (EdiOrder order : orders) {
      writer.startMessage("ORDERS", "D", "01B", "UN");
      writer.segment("BGM", of("220"), of(order.poNumber()), of("9"));
      writer.segment("DTM", of("137", DateTimeFormatter.BASIC_ISO_DATE.format(now.atOffset(ZoneOffset.UTC).toLocalDate()), "102"));
      writer.segment("DTM", of("61", retailer.writeCancelDate(order.cancelAt()), retailer.cancelDateFormat()));
      writer.segment("NAD", of("BY"), of(retailer.name(), "", "92"));
      writer.segment("NAD", of("SU"), of(InterchangeWriter.US, "", "92"));
      order.lines().forEach(line -> writeLine(writer, retailer, line));
      writer.segment("UNS", of("S"));
      writer.segment("CNT", of("2", String.valueOf(order.lines().size())));
      writer.endMessage();
    }
    return writer.end();
  }

  private static void writeLine(InterchangeWriter writer, RetailerProfile retailer, EdiOrderLine line) {
    if (!line.unit().equals(retailer.unit()) || (!retailer.ordersCartons && line.piecesPerUnit() != 1)) {
      throw new IllegalArgumentException(retailer + " orders in " + retailer.unit() + ", not in " + line.unit());
    }
    String number = String.valueOf(line.lineNumber());
    if (retailer.ourSkuIsInPia) {
      writer.segment("LIN", of(number), of(""), of(retailersOwnNumber(line), "IN"));
      writer.segment("PIA", of("5"), of(line.sku(), "SA"));
    } else {
      writer.segment("LIN", of(number), of(""), of(line.sku(), "SA"));
    }
    writer.segment("QTY", of("21", String.valueOf(line.quantity()), line.unit()));
    if (retailer.ordersCartons) {
      writer.segment("QTY", of("52", String.valueOf(line.piecesPerUnit()), RetailerProfile.PIECES));
    }
  }

  /** HA-1001 is 400001 in the retailer's own numbering. Nobody reads it; it is there because real files have it. */
  private static String retailersOwnNumber(EdiOrderLine line) {
    String digits = line.sku().replaceAll("\\D", "");
    return "400" + ("000" + digits).substring(digits.length());
  }
}
