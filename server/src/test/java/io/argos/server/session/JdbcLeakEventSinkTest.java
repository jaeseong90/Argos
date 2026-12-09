/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.session;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.proto.v1.AgentEvent;
import io.argos.proto.v1.AgentEventType;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The {@code JDBC_LEAK_SUSPECTED} rows of {@code events} (T-SV-360d server unit, C-310). */
@Tag("req:F-A03")
@Tag("req:C-310")
class JdbcLeakEventSinkTest {

  private static AgentEvent leak(String detail) {
    return AgentEvent.newBuilder()
        .setType(AgentEventType.JDBC_LEAK_SUSPECTED)
        .setDetail(detail)
        .build();
  }

  @Test
  @DisplayName(
      "T-SV-360d: JDBC_LEAK_SUSPECTED -> events row (pool, held_s, count), one a minute and"
          + " instance, other shapes dropped")
  void storesOneRowPerMinute() {
    try (TrackerFixture f = new TrackerFixture()) {
      f.connect(f.session(41, 1L, "1.4.0", "h"));
      JdbcLeakEventSink sink = new JdbcLeakEventSink(f.registry, f.writer, f.clock);

      sink.onEvent(41, leak("HikariPool-1 held=75s count=2"));
      sink.onEvent(41, leak("HikariPool-1 held=80s count=3"));
      List<InstanceStateStore.EventRow> rows =
          f.events().stream().filter(e -> JdbcLeakEventSink.TYPE.equals(e.type())).toList();
      assertThat(rows).hasSize(1);
      InstanceStateStore.EventRow row = rows.get(0);
      assertThat(row.appId()).isEqualTo(7);
      assertThat(row.env()).isEqualTo("prod");
      assertThat(row.instanceId()).isEqualTo(41);
      assertThat(row.title()).isEqualTo("JDBC connection held outside a transaction");
      assertThat(row.detailJson())
          .isEqualTo("{\"pool\":\"HikariPool-1\",\"held_s\":75,\"count\":2}");
      assertThat(row.ts()).isEqualTo(f.clock.instant());

      f.clock.advance(Duration.ofMinutes(1));
      sink.onEvent(41, leak("pool with spaces held=90s count=1"));
      sink.onEvent(41, leak("not the documented shape"));
      sink.onEvent(41, leak(" held=1s count=1"));
      sink.onEvent(
          41,
          AgentEvent.newBuilder()
              .setType(AgentEventType.KILL_SWITCH_ON)
              .setDetail("x held=1s count=1")
              .build());
      // An instance without a live session writes nothing.
      sink.onEvent(42, leak("HikariPool-1 held=75s count=2"));
      rows = f.events().stream().filter(e -> JdbcLeakEventSink.TYPE.equals(e.type())).toList();
      assertThat(rows).hasSize(2);
      assertThat(rows.get(1).detailJson())
          .isEqualTo("{\"pool\":\"pool with spaces\",\"held_s\":90,\"count\":1}");
    }
  }

  @Test
  @DisplayName("T-SV-360d: the pool name is cut to 128 characters and JSON-escaped")
  void cutsAndEscapesThePool() {
    JdbcLeakEventSink.Detail d =
        JdbcLeakEventSink.parse("p".repeat(300) + " held=4294967295s count=12");
    assertThat(d).isNotNull();
    assertThat(d.pool()).hasSize(JdbcLeakEventSink.MAX_POOL_CHARS);
    assertThat(d.heldSeconds()).isEqualTo(4_294_967_295L);
    assertThat(d.count()).isEqualTo(12);
    assertThat(JdbcLeakEventSink.parse("a\"<b> held=1s count=1").pool()).isEqualTo("a\"<b>");
    assertThat(JdbcLeakEventSink.parse(null)).isNull();
    assertThat(JdbcLeakEventSink.parse("pool held=-1s count=1")).isNull();
    assertThat(JdbcLeakEventSink.parse("pool held=1s count=1 extra")).isNull();
  }
}
