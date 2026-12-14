/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.kafka;

import java.time.Duration;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * The end offset history of one partition and the estimated time lag of a consumer position
 * (docs/27 section 3.2.3, the method of Datadog's {@code estimated_consumer_lag}): a ring of the
 * last {@value #CAPACITY} distinct end offsets with the last time each was the end. The time a
 * committed offset {@code c} was produced is interpolated between the newest sample whose end is at
 * most {@code c} and the next one; the lag is the time since then. A position older than the ring
 * gives a lower bound (the time since the oldest sample).
 *
 * <p>An end offset that goes back (the topic was recreated) clears the ring. Not thread-safe (one
 * poll of a cluster at a time).
 */
final class OffsetHistory {

  /** Distinct end offsets kept. */
  static final int CAPACITY = 60;

  private final long[] times = new long[CAPACITY];
  private final long[] ends = new long[CAPACITY];
  private int start;
  private int size;

  /**
   * The estimated lag of a position.
   *
   * @param seconds the estimated seconds since the oldest unconsumed record was produced
   * @param lowerBound whether the position is older than the history (the true lag is longer)
   */
  record Estimate(double seconds, boolean lowerBound) {}

  /** Adds the end offset seen at {@code at}. */
  void add(Instant at, long end) {
    long t = at.toEpochMilli();
    if (size > 0) {
      int newest = index(size - 1);
      if (end == ends[newest]) {
        times[newest] = Math.max(times[newest], t);
        return;
      }
      if (end < ends[newest]) {
        size = 0;
        start = 0;
      }
    }
    if (size == CAPACITY) {
      start = (start + 1) % CAPACITY;
      size--;
    }
    int i = index(size);
    times[i] = t;
    ends[i] = end;
    size++;
  }

  /** The samples kept. */
  int size() {
    return size;
  }

  /** The newest end offset, or -1 without samples. */
  long newestEnd() {
    return size == 0 ? -1 : ends[index(size - 1)];
  }

  /**
   * The estimated lag of committed offset {@code committed} at {@code now}, or null without
   * samples.
   */
  @Nullable Estimate estimate(long committed, Instant now) {
    if (size == 0) {
      return null;
    }
    long nowMs = now.toEpochMilli();
    if (committed >= ends[index(size - 1)]) {
      return new Estimate(0, false);
    }
    int j = -1;
    for (int k = size - 1; k >= 0; k--) {
      if (ends[index(k)] <= committed) {
        j = k;
        break;
      }
    }
    if (j < 0) {
      return new Estimate(seconds((double) (nowMs - times[index(0)])), true);
    }
    int a = index(j);
    int b = index(j + 1);
    double span = (double) (ends[b] - ends[a]);
    double fraction = span <= 0 ? 1.0 : (committed + 1 - ends[a]) / span;
    fraction = Math.max(0.0, Math.min(1.0, fraction));
    double produced = times[a] + fraction * (times[b] - times[a]);
    return new Estimate(seconds(nowMs - produced), false);
  }

  /** The age of the oldest sample at {@code now}, or zero without samples. */
  Duration span(Instant now) {
    return size == 0 ? Duration.ZERO : Duration.ofMillis(now.toEpochMilli() - times[index(0)]);
  }

  private int index(int k) {
    return (start + k) % CAPACITY;
  }

  private static double seconds(double millis) {
    return Math.max(0.0, millis / 1000.0);
  }
}
