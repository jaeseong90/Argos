/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.dbm;

import io.argos.server.integrations.spi.dbm.QueryStatColumn;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The increase of cumulative statement counters between two polls of one target (docs/21 section
 * 3.2, ADR-0011 C-306). Not thread-safe: one instance per target and kind of row, used under the
 * target's lock.
 *
 * <ul>
 *   <li>The first poll (after a server start or a new target) only sets the baseline.
 *   <li>A change of the store's reset time ({@code statsResetAt}) or a gap of more than {@link
 *       #MAX_GAP} since the previous poll sets the baseline again and reports nothing.
 *   <li>A row seen before: the increase of each counter (a counter that went down is 0). A row
 *       whose {@code entrySince} changed or whose execution count went down was recreated: its
 *       current values are the increase (never negative).
 *   <li>A row not seen before: when the engine says it was created after the previous poll ({@code
 *       entrySince}), or when neither poll was cut at the row limit and the engine has no creation
 *       time, its values are the increase (a statement that ran once and left the cache still
 *       counts); otherwise it only sets its baseline.
 *   <li>A row missing from a poll keeps its baseline (it did not run, or the poll only reads recent
 *       rows); a baseline not seen for {@link #IDLE_EXPIRY} is forgotten.
 *   <li>At most {@link #MAX_ROWS} baselines per target: a new row beyond it is not tracked and its
 *       increase is lost (counted as {@link Result#untracked()}).
 * </ul>
 */
final class DeltaEngine {

  /** The longest gap between two polls that still yields increases. */
  static final Duration MAX_GAP = Duration.ofMinutes(15);

  /** How long a baseline stays without its row being seen. */
  static final Duration IDLE_EXPIRY = Duration.ofMinutes(30);

  /** Baselines per target and kind of row. */
  static final int MAX_ROWS = 20_000;

  /** The number of engine columns. */
  static final int COLUMNS = QueryStatColumn.values().length;

  /** One row of a poll, as the engine reports it (cumulative). */
  record Input(
      String sourceId,
      @Nullable Instant entrySince,
      long calls,
      double totalTimeMs,
      long rows,
      @Nullable Long errors,
      Map<QueryStatColumn, Double> extra) {}

  /**
   * The increase of one row in the window.
   *
   * @param present bit i set when the engine reported {@link QueryStatColumn} ordinal i, bit 63
   *     when it reported errors
   * @param extra the increase per {@link QueryStatColumn} ordinal (0 where not present)
   */
  @SuppressWarnings("ArrayRecordComponent") // an internal carrier, never compared or hashed
  record Delta(
      String sourceId,
      long calls,
      double totalTimeMs,
      long rows,
      long errors,
      long present,
      double[] extra) {}

  /**
   * The outcome of one poll.
   *
   * @param deltas the rows that ran in the window (calls or time increased)
   * @param baseline whether the poll only set the baseline
   * @param untracked rows not tracked because of {@link #MAX_ROWS}
   */
  record Result(List<Delta> deltas, boolean baseline, int untracked) {}

  private static final class Prev {
    @Nullable Instant entrySince;
    long calls;
    double totalTimeMs;
    long rows;
    long errors;
    final double[] extra = new double[COLUMNS];
    long seenMs;
  }

  private final Map<String, Prev> rows = new HashMap<>();
  private @Nullable Instant lastPoll;
  private @Nullable Instant lastReset;
  private boolean lastTruncated;

  /** Baselines held. */
  int size() {
    return rows.size();
  }

  /** Forgets everything (a reset or a removed target). */
  void clear() {
    rows.clear();
    lastPoll = null;
    lastReset = null;
    lastTruncated = false;
  }

  /**
   * Applies one poll.
   *
   * @param at when the poll ran
   * @param statsResetAt the store's reset time, if the engine reports one
   * @param truncated whether the poll was cut at the row limit
   */
  Result apply(Instant at, @Nullable Instant statsResetAt, List<Input> inputs, boolean truncated) {
    Instant prevPoll = lastPoll;
    boolean baseline =
        prevPoll == null
            || !at.isAfter(prevPoll)
            || Duration.between(prevPoll, at).compareTo(MAX_GAP) > 0
            || (statsResetAt != null && lastReset != null && !statsResetAt.equals(lastReset));
    if (baseline && prevPoll != null) {
      rows.clear();
    }
    boolean prevTruncated = lastTruncated;
    lastPoll = at;
    if (statsResetAt != null) {
      lastReset = statsResetAt;
    }
    lastTruncated = truncated;
    long nowMs = at.toEpochMilli();
    List<Delta> deltas = new ArrayList<>();
    int untracked = 0;
    for (Input in : inputs) {
      if (in == null || in.sourceId() == null || in.calls() < 0 || !(in.totalTimeMs() >= 0)) {
        continue;
      }
      Prev prev = rows.get(in.sourceId());
      if (prev == null) {
        if (rows.size() >= MAX_ROWS) {
          untracked++;
          continue;
        }
        prev = new Prev();
        rows.put(in.sourceId(), prev);
        if (!baseline) {
          boolean createdInWindow =
              in.entrySince() != null
                  ? in.entrySince().isAfter(prevPoll)
                  : !truncated && !prevTruncated;
          if (createdInWindow) {
            add(deltas, in, null);
          }
        }
      } else if (!baseline) {
        boolean recreated =
            in.calls() < prev.calls
                || (in.entrySince() != null
                    && prev.entrySince != null
                    && !in.entrySince().equals(prev.entrySince));
        add(deltas, in, recreated ? null : prev);
      }
      store(prev, in, nowMs);
    }
    expire(nowMs);
    return new Result(deltas, baseline, untracked);
  }

  private static void add(List<Delta> out, Input in, @Nullable Prev prev) {
    long calls = in.calls() - (prev == null ? 0 : prev.calls);
    double time = in.totalTimeMs() - (prev == null ? 0 : prev.totalTimeMs);
    long rowCount = Math.max(0, in.rows() - (prev == null ? 0 : prev.rows));
    long errors = 0;
    long present = 0;
    if (in.errors() != null) {
      present |= 1L << 63;
      errors = Math.max(0, in.errors() - (prev == null ? 0 : prev.errors));
    }
    calls = Math.max(0, calls);
    time = time > 0 && Double.isFinite(time) ? time : 0;
    if (calls == 0 && time == 0) {
      return;
    }
    double[] extra = new double[COLUMNS];
    for (Map.Entry<QueryStatColumn, Double> e : in.extra().entrySet()) {
      int i = e.getKey().bit();
      double v = e.getValue();
      if (!Double.isFinite(v)) {
        continue;
      }
      present |= 1L << i;
      double d = v - (prev == null ? 0 : prev.extra[i]);
      extra[i] = d > 0 ? d : 0;
    }
    out.add(new Delta(in.sourceId(), calls, time, rowCount, errors, present, extra));
  }

  private static void store(Prev prev, Input in, long nowMs) {
    prev.entrySince = in.entrySince();
    prev.calls = in.calls();
    prev.totalTimeMs = in.totalTimeMs();
    prev.rows = in.rows();
    prev.errors = in.errors() == null ? 0 : in.errors();
    for (int i = 0; i < COLUMNS; i++) {
      prev.extra[i] = 0;
    }
    for (Map.Entry<QueryStatColumn, Double> e : in.extra().entrySet()) {
      double v = e.getValue();
      if (Double.isFinite(v)) {
        prev.extra[e.getKey().bit()] = v;
      }
    }
    prev.seenMs = nowMs;
  }

  private void expire(long nowMs) {
    long before = nowMs - IDLE_EXPIRY.toMillis();
    for (Iterator<Prev> it = rows.values().iterator(); it.hasNext(); ) {
      if (it.next().seenMs < before) {
        it.remove();
      }
    }
  }
}
