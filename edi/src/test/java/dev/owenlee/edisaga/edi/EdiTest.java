package dev.owenlee.edisaga.edi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import dev.owenlee.edisaga.contracts.OutcomeStatus;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class EdiTest {

  private static final Instant NOW = Instant.parse("2026-12-24T18:02:11Z");

  private static String file(String name) throws IOException {
    try (InputStream in = EdiTest.class.getResourceAsStream("/" + name)) {
      return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
    }
  }

  private static List<InboundMessage> messagesOf(String text) {
    List<InboundMessage> messages = new ArrayList<>();
    try {
      InterchangeReader.read(text, messages::add);
    } catch (UnreadableFileException e) {
      throw new AssertionError(e);
    }
    return messages;
  }

  private static OrdersResult readOne(String text, RetailerProfile retailer) {
    List<InboundMessage> messages = messagesOf(text);
    assertThat(messages).hasSize(1);
    return OrdersReader.read(messages.getFirst(), retailer);
  }

  private static List<String> codes(OrdersResult result) {
    return result.errors().stream().map(FormatError::code).toList();
  }

  @Test
  void readsEachRetailersOrder() throws Exception {
    assertThat(readOne(file("northline.edi"), RetailerProfile.NORTHLINE).order()).contains(
        new EdiOrder("PO-1-00023", Instant.parse("2026-12-26T18:04:00Z"),
            List.of(new EdiOrderLine(1, "HA-1001", 24, "PCE", 1))));
    assertThat(readOne(file("bayside.edi"), RetailerProfile.BAYSIDE).order()).contains(
        new EdiOrder("PO-1-00024", Instant.parse("2026-12-26T18:04:00Z"),
            List.of(new EdiOrderLine(1, "HA-1001", 2, "CT", 12), new EdiOrderLine(2, "HA-1002", 1, "CT", 6))));
    assertThat(readOne(file("orchard.edi"), RetailerProfile.ORCHARD).order()).contains(
        new EdiOrder("PO-1-00025", Instant.parse("2026-12-26T00:00:00Z"),
            List.of(new EdiOrderLine(1, "HA-1001", 7, "PCE", 1))));
  }

  @Test
  void onlyTheStartOfAHugeMessageIsKept() {
    String huge = "UNH+1+ORDERS:D:01B:UN'" + "FTX+AAI+++TEXT'".repeat(300_000) + "UNT+300002+1'";
    List<InboundMessage> messages = messagesOf("UNB+UNOC:3+NORTHLINE:ZZ+HARBOR:ZZ+261224:1802+R1'" + huge
        + "UNH+2+ORDERS:D:01B:UN'UNT+2+2'UNZ+2+R1'");

    assertThat(messages).extracting(InboundMessage::reference).containsExactly("1", "2");
    assertThat(messages.getFirst().singleMessageText().length())
        .isBetween(InterchangeReader.LARGEST_MESSAGE, InterchangeReader.LARGEST_MESSAGE + 1_000);
    assertThat(messages).allSatisfy(m -> assertThat(m.errors()).as("the counts are right").isEmpty());
  }

  @Test
  void whatWeSayAboutAMessageStaysShort() {
    String signs = "\uD83D\uDE00".repeat(150);      // 150 signs that take two chars each
    assertThat(new FormatError("12", 1, 0, 0, "x".repeat(5_000)).text()).isEqualTo("x".repeat(200));
    assertThat(new FormatError("12", 1, 0, 0, signs).text()).isEqualTo(signs.substring(0, 200));
    assertThat(new FormatError("12", 1, 0, 0, "x" + signs).text()).as("no half sign at the end")
        .isEqualTo("x" + signs.substring(0, 198));
    assertThat(new FormatError("12", 1, 0, 0, signs.substring(0, 200)).text()).hasSize(200);

    assertThat(new MessageVerdict("1", "ORDERS", List.of(new FormatError("12", 5, 1, 2, "a text"))).errors())
        .as("the answer needs only the code and the place").containsExactly(new FormatError("12", 5, 1, 2, ""));
  }

  @Test
  void aMessageWithAVeryLongReferenceIsRefused() throws Exception {
    String reference = "R".repeat(36);
    String text = file("northline.edi").replace("UNH+1+", "UNH+" + reference + "+").replaceAll("(UNT\\+\\d+\\+)1'",
        "$1" + reference + "'");

    assertThat(messagesOf(text).getFirst().reference()).isEqualTo("R".repeat(35));
    assertThat(readOne(text, RetailerProfile.NORTHLINE).errors())
        .extracting(FormatError::code, FormatError::segment, FormatError::element).containsExactly(tuple("12", 1, 1));
    assertThat(readOne(text.replace(reference, reference.substring(1)), RetailerProfile.NORTHLINE).order()).isPresent();
  }

  @Test
  void onlyTheStartOfAVeryLongTypeIsKept() {
    String type = "T".repeat(4_000);
    InboundMessage message = messagesOf("UNB+UNOC:3+NORTHLINE:ZZ+HARBOR:ZZ+261224:1802+R1'UNH+1+" + type + ":" + type
        + "'UNT+2+1'UNZ+1+R1'").getFirst();

    assertThat(message.type()).isEqualTo("T".repeat(35));
    assertThat(codes(OrdersReader.read(message, RetailerProfile.NORTHLINE))).containsExactly("14");
  }

  @Test
  void atMostAThousandMistakesAreCollected() {
    String lines = "LIN'".repeat(5_000);
    OrdersResult result = readOne("UNB+UNOC:3+NORTHLINE:ZZ+HARBOR:ZZ+261224:1802+R1'UNH+1+ORDERS:D:01B:UN'" + lines
        + "UNT+5002+1'UNZ+1+R1'", RetailerProfile.NORTHLINE);

    assertThat(result.errors()).hasSize(1_000);
    assertThat(result.order()).isEmpty();
  }

  @Test
  void aVeryLongEnvelopeIsRefusedAndNamed() {
    String start = "UNB+UNOC:3+NORTHLINE:ZZ+HARBOR:ZZ+261224:1802+R1+";
    String rest = "'UNH+1+ORDERS:D:01B:UN'UNT+2+1'UNZ+1+R1'";

    assertThat(messagesOf(start + "x".repeat(1_000 - start.length() - 1) + rest)).hasSize(1);
    assertThatThrownBy(() -> InterchangeReader.read(start + "x".repeat(1_000 - start.length()) + rest, m -> { }))
        .isInstanceOfSatisfying(UnreadableFileException.class, e -> {
          assertThat(e.code()).isEqualTo("18");
          assertThat(e.interchange()).contains(new Interchange("NORTHLINE", "HARBOR", "R1"));
        });
  }

  /** Repeats a text as often as asked and counts how much of it was really read. */
  private static final class LongFile extends InputStream {
    private final byte[] start;
    private final byte[] repeated;
    private final long length;
    long read;

    LongFile(String start, String repeated, long length) {
      this.start = start.getBytes(StandardCharsets.ISO_8859_1);
      this.repeated = repeated.getBytes(StandardCharsets.ISO_8859_1);
      this.length = length;
    }

    @Override
    public int read() {
      if (read == length) {
        return -1;
      }
      long at = read++;
      return at < start.length ? start[(int) at] : repeated[(int) ((at - start.length) % repeated.length)];
    }
  }

  @ParameterizedTest
  @CsvSource(quoteCharacter = '"', value = {
      "UNA:+.? ~,UNB+UNOC:3+NORTHLINE:ZZ+HARBOR:ZZ+261224:1802+R1'UNH+1+ORDERS:D:01B:UN'BGM+220+PO-1+9'",
      "UNB+UNOC:3+NORTHLINE:ZZ+HARBOR:ZZ+261224:1802+R1'UNH+1+ORDERS:D:01B:UN'FTX,+A",
      "UNB+UNOC:3+NORTHLINE:ZZ+HARBOR:ZZ+261224:1802+R1'UNH+1+ORDERS:D:01B:UN'FTX,+",
      "UNB+UNOC:3+NORTHLINE:ZZ+HARBOR:ZZ+261224:1802+R1'UNH+1+ORDERS:D:01B:UN'FTX+A,:B",
      "UNB+UNOC:3+NORTHLINE:ZZ+HARBOR:ZZ+261224:1802+R1'UNH+1+ORDERS:D:01B:UN'FTX+,A"})
  void aSegmentThatDoesNotEndIsGivenUpEarly(String start, String repeated) {
    LongFile file = new LongFile(start, repeated, 20_000_000);

    var error = catchThrowableOfType(UnreadableFileException.class, () -> InterchangeReader.read(file, m -> {}));

    assertThat(error.code()).isEqualTo("18");
    assertThat(file.read).as("signs read before giving up").isLessThan(1_000_000);
  }

  @ParameterizedTest
  @ValueSource(strings = {"\n", "\r", "\t", "|", "~"})
  void anySignCanEndASegment(String end) throws Exception {
    String text = "UNA:+.? " + end
        + file("northline.edi").lines().skip(1).map(line -> line.substring(0, line.length() - 1) + end)
            .reduce("", String::concat);
    InboundMessage message = messagesOf(text).getFirst();
    Optional<EdiOrder> order = OrdersReader.read(message, RetailerProfile.NORTHLINE).order();

    assertThat(order).isPresent();
    assertThat(OrdersReader.readAgain(message.singleMessageText(), RetailerProfile.NORTHLINE)).isEqualTo(order);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "hello", "UNB+UNOC:3+A:ZZ+B:ZZ+261224:1802+1'UNZ+0+1'"})
  void readingAgainSaysWhenThereIsNoOrder(String text) {
    assertThat(OrdersReader.readAgain(text, RetailerProfile.NORTHLINE)).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"PO-\u65E5\u672C-1", "PO-\u0416", "PO-\uD83D\uDE00"})
  void aPoNumberThatOurAnswerCannotSayIsRefused(String po) throws Exception {
    String text = file("northline.edi").replace("UNOC", "UNOY").replace("PO-1-00023", po);
    OrdersResult result = readOne(text, RetailerProfile.NORTHLINE);

    assertThat(result.order()).isEmpty();
    assertThat(result.errors()).singleElement().satisfies(e -> {
      assertThat(e.code()).isEqualTo("12");
      assertThat(List.of(e.segment(), e.element(), e.component())).isEqualTo(List.of(2, 2, 1));
    });
  }

  @Test
  void aPoNumberWithAnAccentInUtf8IsFine() throws Exception {
    String text = file("northline.edi").replace("UNOC", "UNOY").replace("PO-1-00023", "PO-\u00C9t\u00E9");
    assertThat(readOne(text, RetailerProfile.NORTHLINE).poNumber()).contains("PO-\u00C9t\u00E9");
  }

  @Test
  void readsTheEnvelope() throws Exception {
    assertThat(InterchangeReader.read(file("orchard.edi"), m -> {}))
        .isEqualTo(new Interchange("ORCHARD", "HARBOR", "OR000001"));
  }

  @ParameterizedTest
  @EnumSource(RetailerProfile.class)
  void whatWeWriteWeCanRead(RetailerProfile retailer) {
    Random random = new Random(42);
    String signs = "ABCxyz019 -/+:?'*~.,Éü";
    List<EdiOrder> orders = new ArrayList<>();
    for (int i = 0; i < 300; i++) {
      StringBuilder po = new StringBuilder("P");
      random.ints(random.nextInt(20), 0, signs.length()).forEach(c -> po.append(signs.charAt(c)));
      List<EdiOrderLine> lines = new ArrayList<>();
      for (int line = 1; line <= 1 + random.nextInt(5); line++) {
        boolean cartons = retailer == RetailerProfile.BAYSIDE;
        lines.add(new EdiOrderLine(line, "HA-" + (1001 + random.nextInt(20)), 1 + random.nextInt(500),
            cartons ? "CT" : "PCE", cartons ? 1 + random.nextInt(48) : 1));
      }
      Instant cancelAt = retailer == RetailerProfile.ORCHARD
          ? NOW.truncatedTo(ChronoUnit.DAYS).plus(random.nextInt(1000), ChronoUnit.DAYS)
          : NOW.truncatedTo(ChronoUnit.MINUTES).plus(random.nextInt(1_000_000), ChronoUnit.MINUTES);
      orders.add(new EdiOrder(po + "E", cancelAt, lines));
    }

    String text = OrdersWriter.write(retailer, "REF1", NOW, orders);

    List<OrdersResult> results = messagesOf(text).stream().map(m -> OrdersReader.read(m, retailer)).toList();
    assertThat(results).allSatisfy(r -> assertThat(r.errors()).isEmpty());
    assertThat(results.stream().map(r -> r.order().orElseThrow())).isEqualTo(orders);
  }

  @Test
  void theWriterRefusesACancelTimeThatOrchardCannotSay() {
    EdiOrder order = new EdiOrder("PO-1", Instant.parse("2026-12-26T18:04:00Z"),
        List.of(new EdiOrderLine(1, "HA-1001", 1, "PCE", 1)));
    assertThatThrownBy(() -> OrdersWriter.write(RetailerProfile.ORCHARD, "R", NOW, List.of(order)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void onlyTheBrokenMessageHasErrors() throws Exception {
    List<OrdersResult> results = messagesOf(file("three-messages.edi")).stream()
        .map(m -> OrdersReader.read(m, RetailerProfile.NORTHLINE)).toList();

    assertThat(results).extracting(r -> r.poNumber().orElseThrow())
        .containsExactly("PO-1-00001", "PO-1-00002", "PO-1-00003");
    assertThat(results).extracting(r -> r.order().isPresent()).containsExactly(true, false, true);
    // The date should have come after segment 3, and that is how the standard says where something is missing.
    assertThat(results.get(1).errors()).singleElement().satisfies(e -> {
      assertThat(e.code()).isEqualTo("13");
      assertThat(e.segment()).isEqualTo(3);
      assertThat(e.element()).isZero();
    });
  }

  @ParameterizedTest(name = "{0}: {1} -> {2}")
  @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
      // file | replace | with | codes | segment | element | component
      "northline | DTM+61:202612261804:203' | DTM+61:202613261804:203' | 12 | 4 | 1 | 2",
      "northline | DTM+61:202612261804:203' | DTM+61:20261226:102'     | 12 | 4 | 1 | 3",
      "northline | QTY+21:24:PCE' | QTY+21:2.5:PCE'      | 12 | 8 | 1 | 2",
      "northline | QTY+21:24:PCE' | QTY+21:0:PCE'        | 12 | 8 | 1 | 2",
      "northline | QTY+21:24:PCE' | QTY+21:-4:PCE'       | 12 | 8 | 1 | 2",
      "northline | QTY+21:24:PCE' | QTY+21:9999999999:PCE' | 12 | 8 | 1 | 2",
      "northline | PO-1-00023     | PO-1-00023PO-1-00023PO-1-00023PO-1-00023 | 12 | 2 | 2 | 1",
      "northline | PO-1-00023+9'  | PO-1-00023+1'        | 12 | 2 | 3 | 1",
      "northline | LIN+1+         | LIN+one+             | 12 | 7 | 1 | 1",
      "northline | BGM+220+PO-1-00023+9' | BGM+220++9'   | 13 | 2 | 2 | 1",
      "northline | HA-1001:SA     | :SA                  | 13 | 7 | 3 | 1",
      "northline | HA-1001:SA     | HA-1001:IN           | 13 | 7 | 3 | 1",
      "northline | QTY+21:24:PCE' | QTY+21::PCE'         | 13 | 8 | 1 | 2",
      "northline | QTY+21:24:PCE' | IMD+F'               | 13 | 7 | 0 | 0",
      "northline | QTY+21:24:PCE' | QTY+21:24:KGM'       | 14 | 8 | 1 | 3",
      "northline | ORDERS:D:01B   | ORDERS:D:96A         | 14 | 1 | 2 | 0",
      "northline | ORDERS:D:01B   | ORDCHG:D:01B         | 14 | 1 | 2 | 0",
      "northline | UNT+11+1'      | UNT+11+2'            | 28 | 11 | 2 | 0",
      "northline | UNT+11+1'      | UNT+12+1'            | 29 | 11 | 1 | 0",
      "northline | CNT+2:1'       | CNT+2:4'             | 29 | 10 | 1 | 2",
      "bayside   | QTY+52:12:PCE' | IMD+F'               | 13 | 8 | 0 | 0",
      "bayside   | QTY+52:12:PCE' | QTY+52:0:PCE'        | 12 | 9 | 1 | 2",
      "northline | QTY+21:24:PCE' | QTY+21:24:PCE'QTY+21:25:PCE' | 35 | 9 | 0 | 0",
      "northline | DTM+61:202612261804:203' | DTM+61:202612261804:203'DTM+61:202612271804:203' | 35 | 5 | 0 | 0",
      "bayside   | QTY+52:12:PCE' | QTY+52:12:PCE'QTY+52:6:PCE' | 35 | 10 | 0 | 0",
      "bayside   | QTY+21:2:CT'   | QTY+21:2:PCE'        | 14 | 8 | 1 | 3",
      "bayside   | QTY+21:2:CT'   | QTY+21:999999999:CT' | 12 | 8 | 1 | 2",
      "orchard   | HA-1001:SA     | HA-1001:IN           | 13 | 8 | 2 | 1",
      "orchard   | PIA*5*HA-1001:SA~ | IMD*F~            | 13 | 7 | 0 | 0",
      "orchard   | DTM*61:20261225:102~ | DTM*61:20260230:102~ | 12 | 4 | 1 | 2",
  })
  void eachMistakeGetsItsCode(String name, String replace, String with, String code,
                              int segment, int element, int component) throws Exception {
    String good = file(name + ".edi");
    assertThat(good).contains(replace);
    if (code.equals("35")) {
      good = good.replaceFirst("UNT\\+(\\d+)", "UNT+" + (unt(good) + 1));
    }

    OrdersResult result = readOne(good.replace(replace, with), RetailerProfile.valueOf(name.toUpperCase()));

    assertThat(result.order()).isEmpty();
    assertThat(result.errors()).singleElement().satisfies(e -> {
      assertThat(e.code()).isEqualTo(code);
      assertThat(List.of(e.segment(), e.element(), e.component())).isEqualTo(List.of(segment, element, component));
      assertThat(e.text()).isNotBlank();
    });
  }

  /** How many segments the only message of the file says it has. */
  private static int unt(String text) {
    return Integer.parseInt(text.replaceFirst("(?s).*UNT\\+(\\d+).*", "$1"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"LIN+1++HA-1001:SA'QTY+21:1:PCE'UNS+S'LIN+2++HA-1002:SA'QTY+21:1:PCE'",
      "UNS+S'LIN+1++HA-1001:SA'QTY+21:1:PCE'"})
  void aLineAfterTheEndOfTheLinesIsRefused(String lines) {
    int segments = 4 + (int) lines.chars().filter(c -> c == '\'').count();
    String text = "UNB+UNOC:3+NORTHLINE:ZZ+HARBOR:ZZ+261224:1802+N1'UNH+1+ORDERS:D:01B:UN'BGM+220+PO-1+9'"
        + "DTM+61:202612261804:203'" + lines + "UNT+" + segments + "+1'UNZ+1+N1'";
    assertThat(codes(readOne(text, RetailerProfile.NORTHLINE))).containsExactly("15");
  }

  @Test
  void anOrderWithoutLinesIsRefused() {
    String text = """
        UNB+UNOC:3+NORTHLINE:ZZ+HARBOR:ZZ+261224:1802+N1'
        UNH+1+ORDERS:D:01B:UN'BGM+220+PO-1+9'DTM+61:202612261804:203'UNS+S'UNT+5+1'UNZ+1+N1'""";
    assertThat(codes(readOne(text, RetailerProfile.NORTHLINE))).containsExactly("13");
  }

  @Test
  void allMistakesOfAMessageAreReportedInSegmentOrder() throws Exception {
    String text = file("northline.edi").replace("PO-1-00023", "").replace(":24:PCE", ":x:KGM")
        .replace("UNT+11+1", "UNT+12+1").replace("CNT+2:1", "CNT+2:3");
    OrdersResult result = readOne(text, RetailerProfile.NORTHLINE);

    assertThat(result.poNumber()).isEmpty();
    assertThat(codes(result)).containsExactly("13", "12", "14", "29", "29");
    assertThat(result.errors()).extracting(FormatError::segment).isSorted();
  }

  @Test
  void aMessageWithoutItsEndDoesNotSpoilTheNext() throws Exception {
    List<InboundMessage> messages = messagesOf(file("three-messages.edi").replace("UNT+9+1'\n", ""));

    assertThat(messages).extracting(InboundMessage::position).containsExactly(1, 2, 3);
    assertThat(messages.get(0).errors()).extracting(FormatError::code).containsExactly("13");
    assertThat(OrdersReader.read(messages.get(2), RetailerProfile.NORTHLINE).order()).isPresent();
  }

  @ParameterizedTest
  @CsvSource(quoteCharacter = '"', value = {"NORTHLINE,PO+77'A", "ORCHARD,PO*77~A", "BAYSIDE,PO?:+'1", "NORTHLINE,?"})
  void separatorsInsideAValueSurvive(RetailerProfile retailer, String po) {
    boolean cartons = retailer == RetailerProfile.BAYSIDE;
    EdiOrder order = new EdiOrder(po, Instant.parse("2026-12-26T00:00:00Z"),
        List.of(new EdiOrderLine(1, "HA-1001", 1, cartons ? "CT" : "PCE", cartons ? 12 : 1)));
    InboundMessage first = messagesOf(OrdersWriter.write(retailer, "R", NOW, List.of(order))).getFirst();

    assertThat(OrdersReader.read(first, retailer).order()).contains(order);
    assertThat(readOne(first.singleMessageText(), retailer).order()).contains(order);
  }

  @Test
  void aSingleMessageCanBeReadOnItsOwn() throws Exception {
    String text = file("three-messages.edi");
    assertThat(messagesOf(text)).hasSize(3).allSatisfy(message -> {
      InboundMessage alone = messagesOf(message.singleMessageText()).getFirst();
      assertThat(alone.reference()).isEqualTo(message.reference());
      assertThat(alone.type()).isEqualTo("ORDERS:D:01B:UN");
      assertThat(OrdersReader.read(alone, RetailerProfile.NORTHLINE))
          .isEqualTo(OrdersReader.read(message, RetailerProfile.NORTHLINE));
    });
    String second = messagesOf(file("orchard.edi")).getFirst().singleMessageText();
    assertThat(second).isEqualTo(file("orchard.edi"));
  }

  @ParameterizedTest
  @CsvSource(quoteCharacter = '"', delimiter = '|', value = {
      "UNZ+3+NL000008' | UNZ+4+NL000008' | 29",
      "UNZ+3+NL000008' | UNZ+3+NL000009' | 28",
      "UNZ+3+NL000008' | \"\"            | 18",
      "UNZ+3+NL000008' | UNZ+3+NL000008'UNB+UNOC:3+A+B+261224:1802+2'UNZ+0+2' | 18",
      "UNZ+3+NL000008' | UNZ+3+NL000008'hello | 18",
      "UNH+2+          | BGM+1'UNH+2+    | 18",
      "+NL000008'      | '               | 13",
      "UNOC:3          | UNOC:4          | 2",
      "UNOC:3          | UNOE:3          | 2",
      "UNOC:3          | UNOX:3          | 2",
      "+NL000008'      | +NL000008++++++1' | 25",
  })
  void unreadableFiles(String replace, String with, String code) throws Exception {
    String text = file("three-messages.edi").replaceFirst(java.util.regex.Pattern.quote(replace),
        java.util.regex.Matcher.quoteReplacement(with));
    var error = catchThrowableOfType(UnreadableFileException.class, () -> InterchangeReader.read(text, m -> {}));
    assertThat(error.code()).isEqualTo(code);
    assertThat(error.getMessage()).isNotBlank();
    assertThat(error.interchange()).map(Interchange::sender).contains("NORTHLINE");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "hello", "\n\n", "UN", "UNA:+.? '", "\u0000\u0001\u0002", "<?xml version=\"1.0\"?><a/>",
      "UNH+1+ORDERS:D:01B:UN'UNT+2+1'"})
  void aFileThatIsNotEdiHasNoInterchange(String text) {
    var error = catchThrowableOfType(UnreadableFileException.class, () -> InterchangeReader.read(text, m -> {}));
    assertThat(error.code()).isEqualTo("18");
    assertThat(error.interchange()).isEmpty();
  }

  @Test
  void aFileCutAnywhereIsUnreadable() throws Exception {
    String text = file("three-messages.edi").stripTrailing();
    for (int length = 0; length < text.length(); length += 7) {
      String cut = text.substring(0, length);
      assertThatThrownBy(() -> InterchangeReader.read(cut, m -> {})).isInstanceOf(UnreadableFileException.class);
    }
  }

  @Test
  void aFileWithoutAMessageIsUnreadable() {
    var error = catchThrowableOfType(UnreadableFileException.class,
        () -> InterchangeReader.read("UNB+UNOC:3+A:ZZ+B:ZZ+261224:1802+1'UNZ+0+1'", m -> {}));
    assertThat(error.code()).isEqualTo("32");
  }

  @Test
  void contrlAndOrdrspMatchTheExpectedFiles() throws Exception {
    Instant later = Instant.parse("2026-12-24T18:03:00Z");
    String type = "ORDERS:D:01B:UN";
    String takenIn = ContrlWriter.write(new Interchange("NORTHLINE", "HARBOR", "NL000008"), "HBC000007", later,
        Optional.empty(), List.of(
            new MessageVerdict("1", type, List.of()),
            new MessageVerdict("2", type, List.of(new FormatError("13", 3, 0, 0, "no cancel date"),
                new FormatError("12", 5, 1, 2, "x"), new FormatError("14", 5, 1, 3, "y"))),
            new MessageVerdict("3", type, List.of(new FormatError("18", 0, 0, 0, "too big")))));
    String refused = ContrlWriter.write(new Interchange("BAYSIDE", "HARBOR", "UNREADABLE"), "HBC000008", later,
        Optional.of("18"), List.of());
    String accepted = OrdrspWriter.write("NORTHLINE", "HBR0000070041", NOW, "000007-0041", "PO+77'A",
        OutcomeStatus.ACCEPTED, null);
    String rejected = OrdrspWriter.write("NORTHLINE", "HBR0000070041", NOW, "000007-0041", "PO-1-00023",
        OutcomeStatus.REJECTED, "not enough stock for HA-1020");

    assertThat(takenIn).isEqualTo(file("contrl-taken-in.edi"));
    assertThat(refused).isEqualTo(file("contrl-refused.edi"));
    assertThat(accepted).isEqualTo(file("ordrsp-accepted.edi"));
    assertThat(rejected).isEqualTo(file("ordrsp-rejected.edi"));
    assertThat(List.of(takenIn, refused, accepted, rejected))
        .allSatisfy(text -> assertThat(messagesOf(text)).singleElement()
            .satisfies(m -> assertThat(m.errors()).isEmpty()));
  }

  @Test
  void aReasonWithSignsOutsideTheCharacterSetStaysReadable() {
    String text = OrdrspWriter.write("NORTHLINE", "R", NOW, "000001-0001", "PO-1", OutcomeStatus.REJECTED,
        "unknown SKU \u03A9 'x'\n" + "y".repeat(600));
    List<Segment> segments = messagesOf(text).getFirst().segments();
    Segment reason = segments.stream().filter(s -> s.tag().equals("FTX")).findFirst().orElseThrow();
    assertThat(reason.get(4, 1)).startsWith("UNKNOWN SKU _ 'X'_YYY").hasSize(512);
  }
}
