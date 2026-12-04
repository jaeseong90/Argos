/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.metric;

import io.argos.proto.v1.GcEvent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * The cap of GC events (ADR-0010 C-282 (1)): at most {@value #MAX_PER_MINUTE} events an instance
 * and wall-clock minute (by grid point). The selection runs at each metric collection over the
 * events that waited since the previous one:
 *
 * <ol>
 *   <li>Important events (a major collection, or a pause of at least {@value #LONG_PAUSE_MS} ms)
 *       come first, longest first, and may use all of what is left of the minute.
 *   <li>Other events, longest first, get a fair share of what is left: the rest divided by the
 *       collections left in the minute (this one included), so that a burst early in a minute
 *       leaves room for the major collections that follow.
 * </ol>
 *
 * The events sent keep their start order; the caller counts the others as dropped (D-13). Not
 * thread-safe: the metrics thread only.
 */
final class GcEventSelector {
  /** Events an instance and minute at most. */
  static final int MAX_PER_MINUTE = 120;

  /** A pause this long is always important (the screen highlights it as well). */
  static final int LONG_PAUSE_MS = 1_000;

  private static final long MINUTE_MS = 60_000L;

  private static final Comparator<GcEvent> LONGEST_FIRST =
      new Comparator<GcEvent>() {
        @Override
        public int compare(GcEvent a, GcEvent b) {
          int c = Integer.compare(b.getDurationMs(), a.getDurationMs());
          return c != 0 ? c : Long.compare(a.getStartMs(), b.getStartMs());
        }
      };

  private static final Comparator<GcEvent> BY_START =
      new Comparator<GcEvent>() {
        @Override
        public int compare(GcEvent a, GcEvent b) {
          int c = Long.compare(a.getStartMs(), b.getStartMs());
          return c != 0 ? c : Long.compare(a.getGcId(), b.getGcId());
        }
      };

  private long minute = Long.MIN_VALUE;
  private int sentThisMinute;

  /** True for a major collection or a pause of at least {@value #LONG_PAUSE_MS} ms. */
  static boolean important(GcEvent e) {
    return e.getMajor() || (e.getPause() && e.getDurationMs() >= LONG_PAUSE_MS);
  }

  /**
   * The events of {@code waiting} sent with the batch of grid point {@code gridTsMs}.
   *
   * @param intervalMs the metric interval; the collections left in the minute follow from it
   */
  List<GcEvent> select(List<GcEvent> waiting, long gridTsMs, long intervalMs) {
    long m = Math.floorDiv(gridTsMs, MINUTE_MS);
    if (m != minute) {
      minute = m;
      sentThisMinute = 0;
    }
    if (waiting.isEmpty()) {
      return new ArrayList<GcEvent>(0);
    }
    int remaining = Math.max(0, MAX_PER_MINUTE - sentThisMinute);
    if (waiting.size() <= remaining && waiting.size() <= share(remaining, gridTsMs, intervalMs)) {
      sentThisMinute += waiting.size();
      List<GcEvent> all = new ArrayList<GcEvent>(waiting);
      Collections.sort(all, BY_START);
      return all;
    }
    List<GcEvent> important = new ArrayList<GcEvent>();
    List<GcEvent> others = new ArrayList<GcEvent>();
    for (GcEvent e : waiting) {
      (important(e) ? important : others).add(e);
    }
    Collections.sort(important, LONGEST_FIRST);
    Collections.sort(others, LONGEST_FIRST);
    List<GcEvent> out = new ArrayList<GcEvent>();
    for (GcEvent e : important) {
      if (out.size() >= remaining) {
        break;
      }
      out.add(e);
    }
    int share = share(remaining, gridTsMs, intervalMs);
    int room = Math.min(remaining - out.size(), Math.max(0, share - out.size()));
    for (int i = 0; i < others.size() && i < room; i++) {
      out.add(others.get(i));
    }
    sentThisMinute += out.size();
    Collections.sort(out, BY_START);
    return out;
  }

  /** What is left of the minute divided by the collections left in it (this one included). */
  static int share(int remaining, long gridTsMs, long intervalMs) {
    long interval = Math.max(1_000L, intervalMs);
    long left = MINUTE_MS - Math.floorMod(gridTsMs, MINUTE_MS);
    long collections = Math.max(1L, (left + interval - 1) / interval);
    return (int) ((remaining + collections - 1) / collections);
  }
}
