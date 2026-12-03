/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.xlog;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.math.RoundingMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The quantileExact level of the XLog summary percentiles (ADR-0010 C-270): ClickHouse returns
 * index floor(level * n) of the sorted values, the summary wants the nearest rank ceil(p * n).
 */
class XlogPercentileLevelTest {

  @Test
  @Tag("req:F-U02")
  @DisplayName(
      "T-API-018a the level selects index ceil(p * n) - 1 for every count up to 100,000 and at the"
          + " exact-row limit, p50 and p95")
  void nearestRank() {
    for (int p : new int[] {50, 95}) {
      for (long n = 1; n <= 100_000; n++) {
        assertIndex(p, n);
      }
      assertIndex(p, XlogService.EXACT_PERCENTILE_ROWS);
      assertIndex(p, XlogService.EXACT_PERCENTILE_ROWS - 1);
    }
  }

  @Test
  @DisplayName("T-API-018a small counts: n = 20 gives ranks 10 and 19, n = 1 the only value")
  void examples() {
    assertThat((long) Math.floor(XlogService.nearestRankLevel(50, 20) * 20)).isEqualTo(9);
    assertThat((long) Math.floor(XlogService.nearestRankLevel(95, 20) * 20)).isEqualTo(18);
    assertThat((long) Math.floor(XlogService.nearestRankLevel(95, 1) * 1)).isZero();
  }

  private static void assertIndex(int p, long n) {
    // ceil(p * n / 100) in exact decimal arithmetic.
    long expected =
        BigDecimal.valueOf(p)
                .multiply(BigDecimal.valueOf(n))
                .divide(BigDecimal.valueOf(100), 0, RoundingMode.CEILING)
                .longValueExact()
            - 1;
    long actual = (long) Math.floor(XlogService.nearestRankLevel(p, n) * n);
    assertThat(actual).as("p=%s n=%s", p, n).isEqualTo(expected);
  }
}
