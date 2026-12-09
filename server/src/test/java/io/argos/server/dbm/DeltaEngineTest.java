/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.spi.dbm.QueryStatColumn;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The increases of cumulative statement statistics (docs/21 section 3.2, ADR-0011 C-306). */
@Tag("req:C-306")
class DeltaEngineTest {

  private static final Instant T0 = Instant.parse("2026-12-08T00:00:00Z");

  private static DeltaEngine.Input in(String id, long calls, double time) {
    return in(id, null, calls, time, Map.of());
  }

  private static DeltaEngine.Input in(
      String id,
      @Nullable Instant since,
      long calls,
      double time,
      Map<QueryStatColumn, Double> extra) {
    return new DeltaEngine.Input(id, since, calls, time, calls * 2, null, extra);
  }

  private static DeltaEngine.Delta only(DeltaEngine.Result r) {
    assertThat(r.deltas()).hasSize(1);
    return r.deltas().get(0);
  }

  @Test
  @DisplayName(
      "T-SV-151a the first poll only sets the baseline; the next one reports the increases of"
          + " the rows that ran (a row without change reports nothing)")
  void baselineThenIncrease() {
    DeltaEngine e = new DeltaEngine();
    DeltaEngine.Result first = e.apply(T0, null, List.of(in("a", 10, 100), in("b", 5, 50)), false);
    assertThat(first.baseline()).isTrue();
    assertThat(first.deltas()).isEmpty();
    DeltaEngine.Result next =
        e.apply(T0.plusSeconds(60), null, List.of(in("a", 15, 160), in("b", 5, 50)), false);
    assertThat(next.baseline()).isFalse();
    DeltaEngine.Delta d = only(next);
    assertThat(d.sourceId()).isEqualTo("a");
    assertThat(d.calls()).isEqualTo(5);
    assertThat(d.totalTimeMs()).isEqualTo(60.0);
    assertThat(d.rows()).isEqualTo(10);
  }

  @Test
  @DisplayName(
      "T-SV-151b a recreated row (calls went down, or entrySince changed) counts its current"
          + " values, never a negative increase")
  void recreated() {
    DeltaEngine e = new DeltaEngine();
    e.apply(T0, null, List.of(in("a", T0.minusSeconds(600), 100, 1000, Map.of())), false);
    DeltaEngine.Delta d =
        only(
            e.apply(
                T0.plusSeconds(60),
                null,
                List.of(in("a", T0.minusSeconds(600), 3, 30, Map.of())),
                false));
    assertThat(d.calls()).isEqualTo(3);
    assertThat(d.totalTimeMs()).isEqualTo(30.0);
    DeltaEngine.Delta d2 =
        only(
            e.apply(
                T0.plusSeconds(120),
                null,
                List.of(in("a", T0.plusSeconds(100), 7, 70, Map.of())),
                false));
    assertThat(d2.calls()).isEqualTo(7);
  }

  @Test
  @DisplayName(
      "T-SV-151c a changed statistics reset time or a gap of more than 15 minutes sets the"
          + " baseline again and reports nothing")
  void resetAndGap() {
    DeltaEngine e = new DeltaEngine();
    Instant reset = T0.minusSeconds(3600);
    e.apply(T0, reset, List.of(in("a", 10, 100)), false);
    DeltaEngine.Result r =
        e.apply(T0.plusSeconds(60), reset.plusSeconds(30), List.of(in("a", 12, 120)), false);
    assertThat(r.baseline()).isTrue();
    assertThat(r.deltas()).isEmpty();
    DeltaEngine.Result gap =
        e.apply(
            T0.plusSeconds(60).plus(DeltaEngine.MAX_GAP).plusSeconds(1),
            reset.plusSeconds(30),
            List.of(in("a", 20, 200)),
            false);
    assertThat(gap.baseline()).isTrue();
    assertThat(gap.deltas()).isEmpty();
    // A poll at or before the previous one is a baseline too (a clock step back).
    assertThat(e.apply(T0, reset.plusSeconds(30), List.of(in("a", 30, 300)), false).baseline())
        .isTrue();
  }

  @Test
  @DisplayName(
      "T-SV-151d a new row counts whole when the engine says it was created after the previous"
          + " poll, or when neither poll was cut and the engine has no creation time; otherwise"
          + " it only sets its baseline")
  void newRows() {
    DeltaEngine e = new DeltaEngine();
    e.apply(T0, null, List.of(in("a", 1, 1)), false);
    DeltaEngine.Result r =
        e.apply(
            T0.plusSeconds(60),
            null,
            List.of(
                in("a", 1, 1),
                in("created", T0.plusSeconds(30), 4, 40, Map.of()),
                in("old", T0.minusSeconds(30), 9, 90, Map.of()),
                in("unknown", 2, 20)),
            false);
    assertThat(r.deltas())
        .extracting(DeltaEngine.Delta::sourceId)
        .containsExactlyInAnyOrder("created", "unknown");
    // After a cut poll, a row without a creation time may have been there before: baseline only.
    e.apply(T0.plusSeconds(120), null, List.of(in("a", 1, 1)), true);
    DeltaEngine.Result afterCut =
        e.apply(T0.plusSeconds(180), null, List.of(in("late", 3, 30)), false);
    assertThat(afterCut.deltas()).isEmpty();
  }

  @Test
  @DisplayName(
      "T-SV-151e engine columns: increases and presence bits per column (bit() = position),"
          + " errors only when reported (bit 63), decreasing and non-finite values never negative")
  void columns() {
    DeltaEngine e = new DeltaEngine();
    Map<QueryStatColumn, Double> x0 =
        Map.of(QueryStatColumn.SHARED_BLKS_HIT, 100.0, QueryStatColumn.DIRECT_WRITES, 5.0);
    e.apply(T0, null, List.of(new DeltaEngine.Input("a", null, 1, 1, 1, 2L, x0)), false);
    Map<QueryStatColumn, Double> x1 =
        Map.of(
            QueryStatColumn.SHARED_BLKS_HIT,
            130.0,
            QueryStatColumn.DIRECT_WRITES,
            4.0,
            QueryStatColumn.SPILLS,
            Double.NaN);
    DeltaEngine.Delta d =
        only(
            e.apply(
                T0.plusSeconds(60),
                null,
                List.of(new DeltaEngine.Input("a", null, 2, 3, 1, 5L, x1)),
                false));
    assertThat(d.extra()[QueryStatColumn.SHARED_BLKS_HIT.bit()]).isEqualTo(30.0);
    assertThat(d.extra()[QueryStatColumn.DIRECT_WRITES.bit()]).isEqualTo(0.0);
    assertThat(d.present() & (1L << QueryStatColumn.SHARED_BLKS_HIT.bit())).isNotZero();
    assertThat(d.present() & (1L << QueryStatColumn.DIRECT_WRITES.bit())).isNotZero();
    assertThat(d.present() & (1L << QueryStatColumn.SPILLS.bit())).isZero();
    assertThat(d.present() & (1L << 63)).isNotZero();
    assertThat(d.errors()).isEqualTo(3);
    assertThat(d.rows()).isZero();
    assertThat(QueryStatColumn.values().length).isLessThan(63);
  }

  @Test
  @DisplayName(
      "T-SV-151f bounded state: rows not seen for 30 minutes are forgotten, at most 20,000"
          + " baselines (the rest counted as untracked), clear() forgets everything")
  void bounded() {
    DeltaEngine e = new DeltaEngine();
    e.apply(T0, null, List.of(in("a", 1, 1), in("b", 1, 1)), false);
    Instant t = T0;
    for (int i = 0; i < 4; i++) {
      t = t.plus(Duration.ofMinutes(10));
      e.apply(t, null, List.of(in("a", 1, 1)), false);
    }
    assertThat(e.size()).isEqualTo(1);
    List<DeltaEngine.Input> many = new ArrayList<>();
    for (int i = 0; i < DeltaEngine.MAX_ROWS + 5; i++) {
      many.add(in("r" + i, 1, 1));
    }
    DeltaEngine.Result r = e.apply(t.plusSeconds(60), null, many, false);
    assertThat(e.size()).isEqualTo(DeltaEngine.MAX_ROWS);
    assertThat(r.untracked()).isEqualTo(6);
    e.clear();
    assertThat(e.size()).isZero();
  }
}
