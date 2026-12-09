/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.entity.api.DatabaseIdentity;
import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.RowReader;
import io.argos.server.integrations.spi.SqlSession;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * T-SV-190: the engine-neutral collector helpers (ADR-0011 C-306, docs/21 section 3.3): counter
 * increases, the 1% self-cost budget, the EXPLAIN rate limit, metric point building and the
 * per-target state map.
 */
class CollectorHelpersTest {

  private static final Instant T0 = Instant.parse("2026-12-08T00:00:00Z");

  private static final FixedSql ONE = FixedSql.of("SELECT 1");

  @Test
  @DisplayName(
      "T-SV-190a counters: no increase for the first value or after a decrease (reset), the"
          + " increase otherwise; series cap; reset by key prefix; series silent for 20 polls"
          + " forgotten")
  void counterDeltas() {
    CounterDeltas c = new CounterDeltas(2);
    assertThat(c.increase("a", 10)).isNull();
    assertThat(c.increase("a", 15)).isEqualTo(5.0);
    assertThat(c.increase("a", 3)).as("decrease = reset: new baseline").isNull();
    assertThat(c.increase("a", 7)).isEqualTo(4.0);
    assertThat(c.increase("a", Double.NaN)).isNull();
    assertThat(c.increase("b", 1)).isNull();
    assertThat(c.increase("c", 1)).as("over the cap: never kept").isNull();
    assertThat(c.increase("c", 2)).isNull();
    assertThat(c.size()).isEqualTo(2);
    c.reset("a");
    assertThat(c.increase("a", 100)).isNull();
    for (int i = 0; i <= CounterDeltas.STALE_POLLS; i++) {
      c.endPoll();
    }
    assertThat(c.size()).isZero();
  }

  @Test
  @DisplayName(
      "T-SV-190b cost budget: 1% of a 5-minute window (3 s); over it the interval stretches (at"
          + " most 8x) and a run is skipped until the stretched interval passed; old samples"
          + " expire; the metered session records each statement's time")
  void costBudget() throws Exception {
    CostBudget b = new CostBudget();
    assertThat(CostBudget.budgetMillis()).isEqualTo(3_000);
    assertThat(b.stretch(T0)).isEqualTo(1);
    // every run is due while the budget holds
    assertThat(b.due("x", T0)).isTrue();
    b.ran("x", T0);
    assertThat(b.due("x", T0.plusSeconds(10))).isTrue();
    b.ran("x", T0.plusSeconds(10));
    // 7.5 s of own queries: stretch 3
    b.record(T0.plusSeconds(10), Duration.ofMillis(7_500).toNanos());
    assertThat(b.usedMillis(T0.plusSeconds(11))).isEqualTo(7_500);
    assertThat(b.stretch(T0.plusSeconds(11))).isEqualTo(3);
    assertThat(b.due("x", T0.plusSeconds(20))).as("interval 10 s x 3 not yet passed").isFalse();
    assertThat(b.due("x", T0.plusSeconds(30))).isFalse();
    assertThat(b.due("x", T0.plusSeconds(40))).isTrue();
    b.record(T0.plusSeconds(40), Duration.ofMinutes(2).toNanos());
    assertThat(b.stretch(T0.plusSeconds(41))).isEqualTo(CostBudget.MAX_STRETCH);
    assertThat(b.stretch(T0.plusSeconds(10).plus(CostBudget.WINDOW).plusSeconds(60)))
        .as("samples older than the window expire")
        .isEqualTo(1);

    CostBudget m = new CostBudget();
    SqlSession slow =
        new SqlSession() {
          @Override
          public DatabaseIdentity.Vendor vendor() {
            return DatabaseIdentity.Vendor.POSTGRESQL;
          }

          @Override
          public <T> List<T> query(
              FixedSql sql, int maxRows, RowReader<T> reader, Object... parameters) {
            try {
              Thread.sleep(30);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return List.of();
          }

          @Override
          public String productVersion() {
            return "16.4";
          }
        };
    Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
    m.meter(slow, clock).query(ONE, 1, r -> r.getInt(1));
    assertThat(m.usedMillis(T0)).isBetween(25L, 2_000L);
  }

  @Test
  @DisplayName("T-SV-190c EXPLAIN rate: a burst of 5, then one a second")
  void tokenBucket() {
    TokenBucket t = new TokenBucket(1.0, 5, T0);
    for (int i = 0; i < 5; i++) {
      assertThat(t.tryTake(T0)).isTrue();
    }
    assertThat(t.tryTake(T0)).isFalse();
    assertThat(t.tryTake(T0.plusMillis(500))).isFalse();
    assertThat(t.tryTake(T0.plusMillis(1_000))).isTrue();
    assertThat(t.available(T0.plusSeconds(60))).isEqualTo(5.0);
  }

  @Test
  @DisplayName(
      "T-SV-190d points: gauges as read, counters as increases (none for the first poll), null"
          + " and non-finite values and null labels dropped, label values cut at 256")
  void points() {
    CounterDeltas c = new CounterDeltas(100);
    Points first = new Points(7, T0, c);
    first.gauge("pg_x", "1", 3, "database", "shop");
    first.counter("pg_c", "1", 10L, "database", "shop");
    first.gauge("pg_null", "1", null);
    first.gauge("pg_nan", "1", Double.NaN);
    first.gauge("pg_label", "1", 1, "database", null, "schema", "x".repeat(300));
    List<MetricPoint> p1 = first.list();
    assertThat(p1).extracting(MetricPoint::name).containsExactly("pg_x", "pg_label");
    assertThat(p1.get(0).kind()).isEqualTo(MetricKind.GAUGE);
    assertThat(p1.get(0).entityId()).isEqualTo(7);
    assertThat(p1.get(0).labels()).isEqualTo(Map.of("database", "shop"));
    assertThat(p1.get(1).labels()).containsOnlyKeys("schema");
    assertThat(p1.get(1).labels().get("schema")).hasSize(256);

    Points second = new Points(7, T0.plusSeconds(15), c);
    second.counter("pg_c", "1", 25L, "database", "shop");
    assertThat(second.list())
        .singleElement()
        .satisfies(
            p -> {
              assertThat(p.kind()).isEqualTo(MetricKind.COUNTER);
              assertThat(p.value()).isEqualTo(15.0);
              assertThat(p.ts()).isEqualTo(T0.plusSeconds(15));
            });
    assertThat(Points.key("pg_c", Map.of("database", "shop"))).isEqualTo("pg_c\u0000database=shop");
  }

  @Test
  @DisplayName(
      "T-SV-190e per-target state: one per target, created on demand, the least recently used"
          + " dropped over the cap, idle ones dropped after 3 hours")
  void targetStates() {
    TargetStates<StringBuilder> s = new TargetStates<>(StringBuilder::new, 2);
    UUID a = UUID.randomUUID();
    UUID b = UUID.randomUUID();
    UUID c = UUID.randomUUID();
    StringBuilder sa = s.get(a, T0);
    assertThat(s.get(a, T0.plusSeconds(1))).isSameAs(sa);
    s.get(b, T0.plusSeconds(2));
    s.get(a, T0.plusSeconds(3));
    s.get(c, T0.plusSeconds(4));
    assertThat(s.size()).isEqualTo(2);
    assertThat(s.get(a, T0.plusSeconds(5))).as("a was used last").isSameAs(sa);
    // a third target four hours later: both idle ones go, not only the oldest
    s.get(UUID.randomUUID(), T0.plusSeconds(5).plus(TargetStates.IDLE).plusSeconds(1));
    assertThat(s.size()).isEqualTo(1);
    s.remove(a);
    assertThat(s.get(a, T0.plus(Duration.ofHours(4)))).isNotSameAs(sa);
  }
}
