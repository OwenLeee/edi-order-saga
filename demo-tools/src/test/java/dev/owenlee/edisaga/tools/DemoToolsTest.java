package dev.owenlee.edisaga.tools;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** The program itself, while nothing runs that it could ask. */
@Timeout(120)
class DemoToolsTest {

  @TempDir Path folder;

  @ParameterizedTest
  @CsvSource({
      "status,                      PostgreSQL",
      "show NORTHLINE PO-1-00001,   PostgreSQL",
      "expect orders=1,             PostgreSQL",
      "reconcile --wait 1,          PostgreSQL",
      "carrier,                     carrier",
      "carrier refuseEvery=5,       carrier",
      "dead-letters,                Kafka",
      "dead-letters resend,         Kafka"})
  void oneLineSaysWhoCannotBeReached(String command, String who) throws Exception {
    List<String> words = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-Dslf4j.internal.verbosity=ERROR", "-cp", System.getProperty("java.class.path"), DemoTools.class.getName()));
    words.addAll(Arrays.asList(command.split(" ")));
    Path output = folder.resolve("output");
    ProcessBuilder builder = new ProcessBuilder(words).redirectErrorStream(true).redirectOutput(output.toFile());
    builder.environment().putAll(Map.of("DEMO_DATA", folder.toString(), "DEMO_POSTGRES", "localhost:1",
        "DEMO_KAFKA", "no-such-host.invalid:9092", "DEMO_CARRIER", "http://localhost:1"));

    Process program = builder.start();

    assertThat(program.waitFor(60, TimeUnit.SECONDS)).isTrue();
    assertThat(Files.readAllLines(output)).singleElement().asString()
        .contains(who, "cannot be reached", "./demo up");
    assertThat(program.exitValue()).isEqualTo(1);
  }
}
