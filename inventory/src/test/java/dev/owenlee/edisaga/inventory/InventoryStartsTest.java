package dev.owenlee.edisaga.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class InventoryStartsTest extends InventoryFixture {

  @Test
  void theServiceStartsWithItsStock() {
    assertThat(jdbc.sql("select count(*) from stock").query(Integer.class).single()).isEqualTo(20);
    assertThat(available("HA-1001")).isEqualTo(PLENTY);
    assertThat(available("HA-1019")).isEqualTo(PLENTY);
    assertThat(available("HA-1020")).isEqualTo(FEW);
  }
}
