/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.agent.core.metric;

import java.util.concurrent.atomic.AtomicLong;

/**
 * A count of things in progress with the largest value of each metrics interval (ADR-0010 C-277
 * (5), C-279 (7)): {@code argos_http_inflight_max} counts the HTTP transactions between their begin
 * and their end. {@link #increment} and {@link #decrement} run on application threads (two atomic
 * operations, no lock); {@link #drain} runs on the metrics thread every interval and starts the
 * next interval at the count in progress, so a peak that lasts across intervals is reported in
 * each. A decrement below zero (an end without its begin) is clamped at zero.
 */
public final class PeakGauge {
  private final AtomicLong current = new AtomicLong();
  private final AtomicLong peak = new AtomicLong();
  private volatile boolean seen;

  /** One more in progress; raises the interval's peak. */
  public void increment() {
    long value = current.incrementAndGet();
    if (!seen) {
      seen = true;
    }
    while (true) {
      long max = peak.get();
      if (value <= max || peak.compareAndSet(max, value)) {
        return;
      }
    }
  }

  /** One less in progress. */
  public void decrement() {
    long value = current.decrementAndGet();
    if (value < 0) {
      current.compareAndSet(value, 0);
    }
  }

  /** The count in progress now. */
  public long current() {
    return Math.max(0L, current.get());
  }

  /** True once anything was counted (until then no series is reported). */
  public boolean seen() {
    return seen;
  }

  /**
   * The largest count since the previous call (at least the count in progress now); the next
   * interval starts at the count in progress.
   */
  public long drain() {
    long now = current();
    long max = peak.getAndSet(now);
    return Math.max(max, now);
  }
}
