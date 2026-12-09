/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors;

import java.time.Duration;
import java.time.Instant;

/**
 * A token bucket: at most {@code perSecond} takes per second on average with a burst of {@code
 * burst} (docs/21 section 3.3: EXPLAIN at most once a second per target).
 */
public final class TokenBucket {

  private final double perSecond;
  private final double burst;
  private double tokens;
  private Instant refilledAt;

  /** A full bucket at {@code now}. */
  public TokenBucket(double perSecond, int burst, Instant now) {
    if (perSecond <= 0 || burst < 1) {
      throw new IllegalArgumentException("rate and burst must be positive");
    }
    this.perSecond = perSecond;
    this.burst = burst;
    this.tokens = burst;
    this.refilledAt = now;
  }

  /** Takes one token if there is one. */
  public synchronized boolean tryTake(Instant now) {
    refill(now);
    if (tokens >= 1) {
      tokens -= 1;
      return true;
    }
    return false;
  }

  /** Tokens available now (tests). */
  public synchronized double available(Instant now) {
    refill(now);
    return tokens;
  }

  private void refill(Instant now) {
    if (now.isAfter(refilledAt)) {
      double seconds = Duration.between(refilledAt, now).toNanos() / 1e9;
      tokens = Math.min(burst, tokens + seconds * perSecond);
      refilledAt = now;
    }
  }
}
