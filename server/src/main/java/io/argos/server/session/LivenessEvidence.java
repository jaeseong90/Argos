/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.session;

import java.util.Arrays;

/**
 * The busy evidence of one instance (12 §4.2 E1 to E4, ADR-0011 C-320): when each kind of evidence
 * was last seen, from the heartbeat fields of a new agent ({@code gc_pause_max_ms}, {@code
 * gc_pause_total_ms}, {@code heap_after_gc_permille}, {@code stall_max_ms}) and from the JVM
 * counters every agent sends ({@code jvm_gc_pause_seconds_total}, {@code
 * jvm_memory_used_bytes/max_bytes{area="heap"}}, C-212 (1)). E5 (a heap dump or GC command in
 * flight) is asked of the command router at decision time.
 *
 * <ul>
 *   <li>E1: a single GC pause of at least {@value #PAUSE_EVIDENCE_MS} ms (a heartbeat's longest
 *       pause, or the pause time of one 5-second counter sample);
 *   <li>E2: a watch tick delay of at least {@value #STALL_EVIDENCE_MS} ms;
 *   <li>E3: heap after GC at least {@value #HEAP_FULL_PERMILLE}‰ in {@value #HEAP_FULL_REPORTS}
 *       consecutive heartbeats (the counters' heap used/max when the agent reports no heap after
 *       GC);
 *   <li>E4: GC pauses at least {@value #RATIO_PERCENT}% of the last minute (heartbeats, or the
 *       counters when the agent sends no pause totals).
 * </ul>
 *
 * Fixed size: two rings ({@value #HB_RING} heartbeat and {@value #COUNTER_RING} counter entries of
 * two longs) and {@value #MINUTES} one-minute buckets for the 10-minute maxima of the API {@code
 * liveness} values, about 1 KiB per instance. Not thread-safe: guarded by the tracker's
 * per-instance lock.
 */
final class LivenessEvidence {

  /** E1: a single GC pause from this long on (ms). */
  static final long PAUSE_EVIDENCE_MS = 2_000;

  /** E2: a watch tick delay from this long on (ms). */
  static final long STALL_EVIDENCE_MS = 2_000;

  /** E3: heap after GC from this per mille on. */
  static final int HEAP_FULL_PERMILLE = 900;

  /** E3: in this many consecutive reports. */
  static final int HEAP_FULL_REPORTS = 2;

  /** E4: GC pause share of the last minute, in percent. */
  static final int RATIO_PERCENT = 30;

  /** E4: the window of the pause share (ms). */
  static final long RATIO_WINDOW_MS = 60_000;

  /** Heartbeat pause totals kept (a 2 s interval, the smallest allowed, covers 64 s). */
  static final int HB_RING = 32;

  /** Counter pause samples kept (5 s samples cover 80 s). */
  static final int COUNTER_RING = 16;

  /** One-minute buckets of the 10-minute maxima. */
  static final int MINUTES = 10;

  private static final long NEVER = InstanceStateMachine.NEVER;
  private static final long MINUTE_MS = 60_000;

  private long lastPauseMs = NEVER;
  private long lastStallMs = NEVER;
  private long lastHeapFullMs = NEVER;
  private long lastRatioMs = NEVER;

  private int heartbeatHeapFull;
  private int counterHeapFull;
  private boolean heartbeatReportsHeap;
  private boolean heartbeatReportsPauses;
  private boolean heartbeatReportsStalls;
  private int heapAfterGcPermille;

  private final long[] hbAt = new long[HB_RING];
  private final long[] hbPause = new long[HB_RING];
  private int hbNext;

  private final long[] counterAt = new long[COUNTER_RING];
  private final long[] counterPause = new long[COUNTER_RING];
  private int counterNext;

  private final long[] minute = new long[MINUTES];
  private final long[] minutePauseMax = new long[MINUTES];
  private final long[] minuteStallMax = new long[MINUTES];

  LivenessEvidence() {
    Arrays.fill(hbAt, NEVER);
    Arrays.fill(counterAt, NEVER);
    Arrays.fill(minute, NEVER);
  }

  /**
   * The busy evidence fields of a heartbeat received at {@code nowMs} (0 = none or unknown; an
   * agent older than these fields sends zeros, which say nothing: a kind of value counts once the
   * agent reported a non-zero one).
   *
   * @param gcPauseMaxMs longest single stop-the-world pause since the previous heartbeat
   * @param gcPauseTotalMs pause total since the previous heartbeat
   * @param heapAfterGcPermille heap usage after the last GC, 1..1000, 0 unknown
   * @param stallMaxMs longest watch tick delay since the previous heartbeat
   */
  void heartbeat(
      long nowMs,
      long gcPauseMaxMs,
      long gcPauseTotalMs,
      int heapAfterGcPermille,
      long stallMaxMs) {
    if (gcPauseMaxMs >= PAUSE_EVIDENCE_MS) {
      lastPauseMs = nowMs;
    }
    if (stallMaxMs >= STALL_EVIDENCE_MS) {
      lastStallMs = nowMs;
    }
    if (heapAfterGcPermille > 0) {
      heartbeatReportsHeap = true;
      this.heapAfterGcPermille = Math.min(1000, heapAfterGcPermille);
      heartbeatHeapFull = heapAfterGcPermille >= HEAP_FULL_PERMILLE ? heartbeatHeapFull + 1 : 0;
      if (heartbeatHeapFull >= HEAP_FULL_REPORTS) {
        lastHeapFullMs = nowMs;
      }
    }
    if (gcPauseTotalMs > 0 || gcPauseMaxMs > 0) {
      heartbeatReportsPauses = true;
    }
    if (stallMaxMs > 0) {
      heartbeatReportsStalls = true;
    }
    if (heartbeatReportsPauses) {
      hbAt[hbNext] = nowMs;
      hbPause[hbNext] = Math.max(0, gcPauseTotalMs);
      hbNext = (hbNext + 1) % HB_RING;
      if (share(hbAt, hbPause, nowMs)) {
        lastRatioMs = nowMs;
      }
    }
    bucket(
        nowMs,
        heartbeatReportsPauses ? Math.max(0, gcPauseMaxMs) : -1,
        heartbeatReportsStalls ? Math.max(0, stallMaxMs) : -1);
  }

  /**
   * The JVM counters of one 5-second metric sample received at {@code nowMs}: the pause time of the
   * sample ({@code jvm_gc_pause_seconds_total} increase, in ms; negative = not in the batch), heap
   * used and max ({@code area="heap"}, bytes; negative = not in the batch).
   */
  void counters(long nowMs, long pauseMs, double heapUsed, double heapMax) {
    if (pauseMs >= 0) {
      if (pauseMs >= PAUSE_EVIDENCE_MS) {
        lastPauseMs = nowMs;
      }
      counterAt[counterNext] = nowMs;
      counterPause[counterNext] = pauseMs;
      counterNext = (counterNext + 1) % COUNTER_RING;
      if (!heartbeatReportsPauses && share(counterAt, counterPause, nowMs)) {
        lastRatioMs = nowMs;
      }
      bucket(nowMs, pauseMs, -1);
    }
    if (!heartbeatReportsHeap && heapUsed >= 0 && heapMax > 0) {
      counterHeapFull = heapUsed * 1000 >= heapMax * HEAP_FULL_PERMILLE ? counterHeapFull + 1 : 0;
      if (counterHeapFull >= HEAP_FULL_REPORTS) {
        lastHeapFullMs = nowMs;
      }
    }
  }

  /**
   * The busy cause that holds at {@code nowMs} with evidence valid for {@code windowMs} ({@code
   * busy-evidence-window}), or null: {@link InstanceStateMachine#COMMAND} while {@code
   * commandPending}, else {@link InstanceStateMachine#GC_PRESSURE} (E1, E3, E4), else {@link
   * InstanceStateMachine#STALL} (E2).
   */
  String cause(long nowMs, long windowMs, boolean commandPending) {
    if (commandPending) {
      return InstanceStateMachine.COMMAND;
    }
    if (within(lastPauseMs, nowMs, windowMs)
        || within(lastHeapFullMs, nowMs, windowMs)
        || within(lastRatioMs, nowMs, windowMs)) {
      return InstanceStateMachine.GC_PRESSURE;
    }
    if (within(lastStallMs, nowMs, windowMs)) {
      return InstanceStateMachine.STALL;
    }
    return null;
  }

  /**
   * The longest GC pause of the last 10 minutes (ms; a counter sample's pause time when the agent
   * reports no heartbeat fields), null when nothing was reported.
   */
  Long pauseMax10m(long nowMs) {
    return max10m(minutePauseMax, nowMs);
  }

  /** The longest watch tick delay of the last 10 minutes (ms), null when none was reported. */
  Long stallMax10m(long nowMs) {
    return max10m(minuteStallMax, nowMs);
  }

  /** The last heap usage after GC in percent (one decimal), null when the agent reports none. */
  Double heapAfterGcPercent() {
    return heartbeatReportsHeap ? heapAfterGcPermille / 10.0 : null;
  }

  private static boolean within(long atMs, long nowMs, long windowMs) {
    return atMs != NEVER && nowMs - atMs < windowMs;
  }

  /** Whether the pauses of the last minute in {@code at}/{@code pause} reach the E4 share. */
  private static boolean share(long[] at, long[] pause, long nowMs) {
    long sum = 0;
    for (int i = 0; i < at.length; i++) {
      if (at[i] != NEVER && nowMs - at[i] < RATIO_WINDOW_MS) {
        sum += pause[i];
      }
    }
    return sum * 100 >= RATIO_WINDOW_MS * RATIO_PERCENT;
  }

  private void bucket(long nowMs, long pauseMs, long stallMs) {
    long m = Math.floorDiv(nowMs, MINUTE_MS);
    int i = (int) Math.floorMod(m, (long) MINUTES);
    if (minute[i] != m) {
      minute[i] = m;
      minutePauseMax[i] = -1;
      minuteStallMax[i] = -1;
    }
    // -1: no value of that kind in this sample
    minutePauseMax[i] = Math.max(minutePauseMax[i], pauseMs);
    minuteStallMax[i] = Math.max(minuteStallMax[i], stallMs);
  }

  private Long max10m(long[] values, long nowMs) {
    long m = Math.floorDiv(nowMs, MINUTE_MS);
    long best = -1;
    for (int i = 0; i < MINUTES; i++) {
      if (minute[i] != NEVER && m - minute[i] < MINUTES && m >= minute[i]) {
        best = Math.max(best, values[i]);
      }
    }
    return best < 0 ? null : best;
  }
}
