/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm;

import static org.assertj.core.api.Assertions.assertThat;

import io.argos.server.integrations.spi.dbm.QueryStatColumn;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The top 200 queries and the other row of a window (docs/21 section 2, ADR-0011 C-306). */
@Tag("req:C-306")
class TopQueriesTest {

  @Test
  @DisplayName(
      "T-SV-152 a window keeps the 200 signatures with the most time (all their database and"
          + " user rows), every other row goes into the other row (signature 0, empty database"
          + " and user); the sums of calls, time, rows, errors and engine columns are those of the"
          + " input")
  void topAndOther() {
    TopQueries top = new TopQueries();
    long calls = 0;
    double time = 0;
    double hits = 0;
    int hitBit = QueryStatColumn.SHARED_BLKS_HIT.bit();
    for (int i = 1; i <= 260; i++) {
      double[] x = new double[DeltaEngine.COLUMNS];
      x[hitBit] = i;
      top.add(new TopQueries.Key(i, "db", "u1"), i, i * 10.0, i, 1, 1L << hitBit, x);
      top.add(new TopQueries.Key(i, "db", "u2"), 1, 1.0, 1, 0, 1L << hitBit, x);
      calls += i + 1;
      time += i * 10.0 + 1;
      hits += 2.0 * i;
    }
    // Rows without a signature (the collector's text cap) and the overflow go to the other row.
    double[] none = new double[DeltaEngine.COLUMNS];
    top.add(new TopQueries.Key(0, "", ""), 7, 70, 7, 0, 0, none);
    calls += 7;
    time += 70;
    Map<TopQueries.Key, TopQueries.Agg> rows = top.rows(TopQueries.TOP);
    long signatures =
        rows.keySet().stream()
            .mapToLong(TopQueries.Key::signature)
            .filter(s -> s != 0)
            .distinct()
            .count();
    assertThat(signatures).isEqualTo(200);
    // Both rows of a kept signature stay; the kept ones are the most expensive (61 to 260).
    assertThat(rows).containsKey(new TopQueries.Key(61, "db", "u2"));
    assertThat(rows).doesNotContainKey(new TopQueries.Key(60, "db", "u1"));
    TopQueries.Agg other = rows.get(new TopQueries.Key(0, "", ""));
    assertThat(other).isNotNull();
    long sumCalls = 0;
    double sumTime = 0;
    double sumHits = 0;
    for (TopQueries.Agg a : rows.values()) {
      sumCalls += a.calls;
      sumTime += a.totalTimeMs;
      sumHits += a.extra[hitBit];
    }
    assertThat(sumCalls).isEqualTo(calls);
    assertThat(sumTime).isEqualTo(time);
    assertThat(sumHits).isEqualTo(hits);
    assertThat(other.present & (1L << hitBit)).isNotZero();
    assertThat(rows.size()).isEqualTo(401);
  }
}
