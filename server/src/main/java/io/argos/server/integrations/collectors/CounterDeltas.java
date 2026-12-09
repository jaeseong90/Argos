/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * Turns cumulative counters of a database (commits, blocks read, checkpoints) into the increases
 * the metric store keeps for {@code COUNTER} points (ADR-0011 C-290: "already corrected for counter
 * resets by the producer"). The first value of a series only sets the baseline; a value below the
 * previous one (a statistics reset or a server restart) sets a new baseline and gives no increase,
 * never a negative one. Series not seen for {@link #STALE_POLLS} polls are forgotten, and at most
 * {@code maxSeries} are kept.
 */
public final class CounterDeltas {

  /** Polls after which a series that did not report is forgotten. */
  public static final int STALE_POLLS = 20;

  private final Map<String, Entry> last = new HashMap<>();
  private final int maxSeries;
  private long poll;

  /** Counters of at most {@code maxSeries} series. */
  public CounterDeltas(int maxSeries) {
    this.maxSeries = maxSeries;
  }

  /**
   * The increase of a series since its previous value, or null for the first value, after a reset,
   * or when the series is over the limit.
   *
   * @param key the series (name and labels)
   */
  public synchronized @Nullable Double increase(String key, double value) {
    if (!Double.isFinite(value)) {
      return null;
    }
    Entry e = last.get(key);
    if (e == null) {
      if (last.size() < maxSeries) {
        last.put(key, new Entry(value, poll));
      }
      return null;
    }
    double previous = e.value;
    e.value = value;
    e.seen = poll;
    if (value < previous) {
      return null;
    }
    return value - previous;
  }

  /** Forgets the baselines of series whose key starts with {@code prefix} (a reset was seen). */
  public synchronized void reset(String prefix) {
    last.keySet().removeIf(k -> k.startsWith(prefix));
  }

  /** Ends a poll: forgets series that did not report for {@link #STALE_POLLS} polls. */
  public synchronized void endPoll() {
    poll++;
    Set<String> stale = new HashSet<>();
    for (Map.Entry<String, Entry> e : last.entrySet()) {
      if (poll - e.getValue().seen > STALE_POLLS) {
        stale.add(e.getKey());
      }
    }
    last.keySet().removeAll(stale);
  }

  /** Series kept (tests). */
  public synchronized int size() {
    return last.size();
  }

  private static final class Entry {
    double value;
    long seen;

    Entry(double value, long seen) {
      this.value = value;
      this.seen = seen;
    }
  }
}
