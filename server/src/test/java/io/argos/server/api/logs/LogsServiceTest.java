/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.logs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.argos.server.api.error.ApiException;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Request rules of the log API (14 §4.20, ADR-0010 C-280 (7)). */
@Tag("req:F-S13")
class LogsServiceTest {

  @Test
  @DisplayName("T-API-022a search text: ClickHouse tokens, at most 8, punctuation separates")
  void tokens() {
    assertThat(LogsService.tokens("Order 42 failed: timeout!"))
        .containsExactly("Order", "42", "failed", "timeout");
    assertThat(LogsService.tokens("a.b-c/d e_f 주문"))
        .containsExactly("a", "b", "c", "d", "e_f", "주문");
    assertThat(LogsService.tokens("x x x")).containsExactly("x");
    assertThat(LogsService.tokens("1 2 3 4 5 6 7 8 9 10")).hasSize(LogsService.MAX_TOKENS);
    assertThat(LogsService.tokens("*** ...")).isEmpty();
  }

  @Test
  @DisplayName("T-API-022a levels, match mode and histogram step")
  void rules() {
    assertThat(LogsService.levels(null)).isEqualTo(LogsService.LEVELS);
    assertThat(LogsService.levels(List.of("error", "WARN"))).containsExactly("ERROR", "WARN");
    assertThatThrownBy(() -> LogsService.levels(List.of("DEBUG"))).isInstanceOf(ApiException.class);
    assertThat(LogsService.match(null)).isFalse();
    assertThat(LogsService.match("token")).isFalse();
    assertThat(LogsService.match("substring")).isTrue();
    assertThatThrownBy(() -> LogsService.match("regex")).isInstanceOf(ApiException.class);
    assertThat(LogsService.step(Duration.ofMinutes(10))).isEqualTo(10);
    assertThat(LogsService.step(Duration.ofHours(1))).isEqualTo(60);
    assertThat(LogsService.step(Duration.ofHours(24))).isEqualTo(1800);
  }
}
