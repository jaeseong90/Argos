/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.realtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * T-SV-364 (ADR-0011 C-310, 14 §5.3): the XLog push data carries the additive column {@code
 * jdbc_issues} (the {@code xlog.jdbc_issues} bits of each point, the same length as the other
 * columns) only when a point of the push has an issue, so a push without issues stays the pre-C-310
 * shape (the WS frame vectors stay unchanged).
 */
@Tag("req:C-310")
class XlogPushJdbcIssuesTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  @Test
  @DisplayName("T-SV-364 jdbc_issues column only when a point has issues, aligned with tx_id")
  void additiveColumn() {
    BusPoint plain = new BusPoint(1L, 1_000L, 40, false, 7, 99L, 1, 0);
    BusPoint leak = new BusPoint(2L, 2_000L, 4_000, false, 7, 99L, 1, 0x21);

    JsonNode without = JSON.readTree(XlogSubscription.columns(List.of(plain, plain), 3_000));
    assertThat(without.has("jdbc_issues")).isFalse();
    assertThat(without.path("tx_id").size()).isEqualTo(2);

    JsonNode with = JSON.readTree(XlogSubscription.columns(List.of(plain, leak), 3_000));
    assertThat(with.path("jdbc_issues").size()).isEqualTo(with.path("tx_id").size());
    assertThat(with.path("jdbc_issues").get(0).asInt()).isZero();
    assertThat(with.path("jdbc_issues").get(1).asInt()).isEqualTo(0x21);
    assertThat(with.path("tx_id").get(1).asString()).isEqualTo("2");
  }
}
