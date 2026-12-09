/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The rows of one statistics window (docs/21 section 2, "상위 200 + 기타"): the increases of a poll
 * summed per query signature, database and user; the {@value #TOP} signatures with the most total
 * time keep their rows, every other row is added into the "other queries" row (signature 0, empty
 * database and user). Nothing is dropped: the sums of the window equal the sums of the input.
 */
final class TopQueries {

  /** Signatures with their own rows per window. */
  static final int TOP = 200;

  /** The key of a row. */
  record Key(long signature, String database, String user) {}

  /** The sums of a row. */
  static final class Agg {
    long calls;
    double totalTimeMs;
    long rows;
    long errors;
    long present;
    final double[] extra = new double[DeltaEngine.COLUMNS];

    void add(long c, double t, long r, long e, long p, double[] x) {
      calls += c;
      totalTimeMs += t;
      rows += r;
      errors += e;
      present |= p;
      for (int i = 0; i < extra.length; i++) {
        extra[i] += x[i];
      }
    }

    void add(Agg o) {
      add(o.calls, o.totalTimeMs, o.rows, o.errors, o.present, o.extra);
    }
  }

  private final Map<Key, Agg> rows = new HashMap<>();

  /** Adds one increase. */
  void add(Key key, long calls, double time, long rowCount, long errors, long present, double[] x) {
    rows.computeIfAbsent(key, k -> new Agg()).add(calls, time, rowCount, errors, present, x);
  }

  boolean isEmpty() {
    return rows.isEmpty();
  }

  /** The window's rows: the top {@code top} signatures, then the other row if any. */
  Map<Key, Agg> rows(int top) {
    Map<Long, Double> bySignature = new HashMap<>();
    for (Map.Entry<Key, Agg> e : rows.entrySet()) {
      if (e.getKey().signature() != 0) {
        bySignature.merge(e.getKey().signature(), e.getValue().totalTimeMs, Double::sum);
      }
    }
    List<Map.Entry<Long, Double>> ranked = new ArrayList<>(bySignature.entrySet());
    ranked.sort(
        Map.Entry.<Long, Double>comparingByValue(Comparator.reverseOrder())
            .thenComparing(Map.Entry.comparingByKey()));
    Set<Long> kept = new HashSet<>();
    for (int i = 0; i < Math.min(top, ranked.size()); i++) {
      kept.add(ranked.get(i).getKey());
    }
    Map<Key, Agg> out = new LinkedHashMap<>();
    Agg other = null;
    for (Map.Entry<Key, Agg> e : rows.entrySet()) {
      if (kept.contains(e.getKey().signature())) {
        out.put(e.getKey(), e.getValue());
      } else {
        if (other == null) {
          other = new Agg();
        }
        other.add(e.getValue());
      }
    }
    if (other != null) {
      out.put(new Key(0, "", ""), other);
    }
    return out;
  }
}
