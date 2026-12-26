package dev.owenlee.edisaga.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class OverdueWatchTest {

  @ParameterizedTest
  @CsvSource({"PT10M, 10 minutes", "PT1M, 1 minute", "PT90S, 90 seconds", "PT5S, 5 seconds", "PT2H, 120 minutes"})
  void aDurationIsSaidInWords(Duration time, String words) {
    assertThat(OverdueWatch.inWords(time)).isEqualTo(words);
  }
}
