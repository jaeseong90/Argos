/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.UUID;

/**
 * The data point budget of each host token (ADR-0011 C-339 (3), {@code
 * argos.host-agent.points-per-second}): a token bucket per token that holds a minute's worth of
 * points and refills at the configured rate, so a token may send in bursts (the pipelines of its
 * hosts scrape on aligned 15 s ticks) but not more than the rate over a minute. A request that does
 * not fit is refused as a whole (the bucket keeps its points). Times are milliseconds of the
 * intake's clock. Bounded memory: at most {@value #MAX_TOKENS} tokens, an idle one is forgotten
 * after 10 minutes (it starts full again). Thread-safe.
 */
final class TokenPointBudget {

  /** Tokens tracked at most. */
  static final long MAX_TOKENS = 10_000;

  /** The bucket holds the points of this many seconds. */
  static final long BURST_SECONDS = 60;

  private final double perMs;
  private final double capacity;
  private final Cache<UUID, Bucket> buckets =
      Caffeine.newBuilder()
          .maximumSize(MAX_TOKENS)
          .expireAfterAccess(Duration.ofMinutes(10))
          .build();

  /** The points available to one token and the time of its last refill. */
  private static final class Bucket {
    double points;
    long lastMs;

    Bucket(double points, long lastMs) {
      this.points = points;
      this.lastMs = lastMs;
    }
  }

  /**
   * @param pointsPerSecond the refill rate (at least 1)
   */
  TokenPointBudget(int pointsPerSecond) {
    if (pointsPerSecond < 1) {
      throw new IllegalArgumentException("pointsPerSecond < 1: " + pointsPerSecond);
    }
    this.perMs = pointsPerSecond / 1000.0;
    this.capacity = (double) pointsPerSecond * BURST_SECONDS;
  }

  /**
   * Takes {@code points} from the bucket of {@code token} when they fit.
   *
   * @return whether the points fit (and were taken)
   */
  boolean take(UUID token, long points, long nowMs) {
    Bucket bucket = buckets.get(token, t -> new Bucket(capacity, nowMs));
    synchronized (bucket) {
      long elapsed = Math.max(0, nowMs - bucket.lastMs);
      bucket.points = Math.min(capacity, bucket.points + (double) elapsed * perMs);
      bucket.lastMs = Math.max(bucket.lastMs, nowMs);
      if ((double) points > bucket.points) {
        return false;
      }
      bucket.points -= (double) points;
      return true;
    }
  }
}
