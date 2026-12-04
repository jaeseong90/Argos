/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.logs;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * The quotas of the log component (ADR-0010 C-280 (6)): a token bucket per instance ({@code
 * argos.logs.instance-rows-per-second}) and one per application ({@code
 * argos.logs.app-rows-per-second}), capacity twice the rate, a new bucket full. Lines beyond either
 * bucket are dropped from the end of a set, whatever the intake. Memory is bounded ({@value
 * #MAX_BUCKETS} buckets, idle ones evicted after {@link #IDLE_EXPIRY}). Thread-safe.
 */
final class LogQuotas {

  /** Upper bound of buckets held. */
  static final long MAX_BUCKETS = 50_000;

  /** Buckets unused for this long are dropped. */
  static final Duration IDLE_EXPIRY = Duration.ofMinutes(10);

  private final double instanceRate;
  private final double appRate;
  private final LongSupplier nanoTime;
  private final Cache<Long, Bucket> buckets =
      Caffeine.newBuilder().maximumSize(MAX_BUCKETS).expireAfterAccess(IDLE_EXPIRY).build();

  LogQuotas(int instanceRowsPerSecond, int appRowsPerSecond, LongSupplier nanoTime) {
    this.instanceRate = instanceRowsPerSecond;
    this.appRate = appRowsPerSecond;
    this.nanoTime = nanoTime;
  }

  /**
   * Takes tokens for {@code count} lines of {@code instanceId} of {@code appId}: the lines both
   * buckets cover. Tokens the application bucket refuses go back to the instance bucket.
   *
   * @return how many leading lines are kept ({@code 0..count})
   */
  int take(int appId, int instanceId, int count) {
    if (count <= 0) {
      return 0;
    }
    long now = nanoTime.getAsLong();
    Bucket instance = bucket(instanceKey(instanceId), instanceRate, now);
    int kept = instance.take(count, now);
    int appKept = bucket(appKey(appId), appRate, now).take(kept, now);
    if (appKept < kept) {
      instance.giveBack(kept - appKept);
    }
    return appKept;
  }

  private Bucket bucket(long key, double rate, long now) {
    return buckets.get(key, k -> new Bucket(rate, 2.0 * rate, now));
  }

  private static long instanceKey(int instanceId) {
    return Integer.toUnsignedLong(instanceId);
  }

  private static long appKey(int appId) {
    return (1L << 32) | Integer.toUnsignedLong(appId);
  }

  /** A token bucket. */
  private static final class Bucket {
    private final double ratePerNano;
    private final double capacity;
    private double tokens;
    private long last;

    Bucket(double ratePerSecond, double capacity, long now) {
      this.ratePerNano = ratePerSecond / 1e9;
      this.capacity = capacity;
      this.tokens = capacity;
      this.last = now;
    }

    synchronized int take(int count, long now) {
      long elapsed = Math.max(0, now - last);
      last = now;
      tokens = Math.min(capacity, tokens + elapsed * ratePerNano);
      int granted = (int) Math.min(count, Math.floor(tokens));
      tokens -= granted;
      return granted;
    }

    synchronized void giveBack(int count) {
      tokens = Math.min(capacity, tokens + count);
    }
  }
}
