package dev.owenlee.edisaga.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class ExpectedTest {

  @Test
  void exactlyOrAtLeast() {
    assertThat(Expected.parse("confirmed=10").fits(10)).isTrue();
    assertThat(Expected.parse("confirmed=10").fits(11)).isFalse();
    assertThat(Expected.parse("confirmed=10+").fits(11)).isTrue();
    assertThat(Expected.parse("confirmed=10+").fits(9)).isFalse();
    assertThat(Expected.parse("carrierBookings=0+").fits(-1)).as("not known is not a number").isFalse();
  }

  @Test
  void itNamesWhatIsWrong() {
    for (String word : List.of("confirmed", "confirmed=", "confirmed=+", "confirmed=ten")) {
      assertThatThrownBy(() -> Expected.parse(word)).isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(word);
    }
  }
}
