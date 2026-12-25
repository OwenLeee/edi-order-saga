package dev.owenlee.edisaga.edi;

import static dev.owenlee.edisaga.edi.InterchangeWriter.of;

import dev.owenlee.edisaga.contracts.OutcomeStatus;
import java.time.Instant;
import java.util.Locale;

/** Writes an ORDRSP: our answer to one order. */
public final class OrdrspWriter {

  private static final String ACCEPTED = "29";
  private static final String NOT_ACCEPTED = "27";
  private static final int LONGEST_TEXT = 512;

  private OrdrspWriter() {}

  /** The reason is only written when the order is not accepted. */
  public static String write(String retailer, String ourReference, Instant now, String ediMessageId,
                             String poNumber, OutcomeStatus status, String reason) {
    boolean accepted = status == OutcomeStatus.ACCEPTED;
    var writer = new InterchangeWriter(Separators.DEFAULT, true, InterchangeWriter.US, retailer, ourReference, now);
    writer.startMessage("ORDRSP", "D", "01B", "UN");
    writer.segment("BGM", of("231"), of(ediMessageId), of(accepted ? ACCEPTED : NOT_ACCEPTED));
    writer.segment("DTM", of("137", InterchangeWriter.minute(now), "203"));
    if (!accepted) {
      String text = String.valueOf(reason).toUpperCase(Locale.ROOT);
      writer.segment("FTX", of("AAO"), of(""), of(""),
          of(text.substring(0, Math.min(LONGEST_TEXT, text.length()))));
    }
    writer.segment("RFF", of("ON", poNumber));
    writer.segment("NAD", of("BY"), of(retailer, "", "92"));
    writer.segment("NAD", of("SU"), of(InterchangeWriter.US, "", "92"));
    writer.segment("UNS", of("S"));
    writer.endMessage();
    return writer.end();
  }
}
