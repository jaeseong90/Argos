/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;

/**
 * A log line and byte budget per key (ADR-0011 C-340 with the C-339 (3) limits: one per host token,
 * one per host): two token buckets that hold {@value #BURST_SECONDS} seconds' worth and refill at
 * the configured rates. A request takes both or neither; {@link #giveBack} returns what an
 * all-or-nothing request across several keys took before one of them refused. Times are
 * milliseconds of the intake's clock. Bounded memory: at most {@code maxKeys} keys, an idle one is
 * forgotten after 10 minutes (it starts full again). Thread-safe.
 *
 * @param <K> the key (a token id, a host name)
 */
final class LogBudget<K> {

  /** The buckets hold this many seconds of the rate. */
  static final long BURST_SECONDS = 60;

  private final double linesPerMs;
  private final double bytesPerMs;
  private final double lineCapacity;
  private final double byteCapacity;
  private final Cache<K, Bucket> buckets;

  /** The lines and bytes available to one key and the time of its last refill. */
  private static final class Bucket {
    double lines;
    double bytes;
    long lastMs;

    Bucket(double lines, double bytes, long lastMs) {
      this.lines = lines;
      this.bytes = bytes;
      this.lastMs = lastMs;
    }
  }

  /**
   * @param linesPerSecond the line refill rate (at least 1)
   * @param bytesPerSecond the byte refill rate (at least 1)
   * @param maxKeys keys tracked at most
   */
  LogBudget(long linesPerSecond, long bytesPerSecond, long maxKeys) {
    if (linesPerSecond < 1 || bytesPerSecond < 1) {
      throw new IllegalArgumentException("a log budget rate is at least 1");
    }
    this.linesPerMs = linesPerSecond / 1000.0;
    this.bytesPerMs = bytesPerSecond / 1000.0;
    this.lineCapacity = (double) linesPerSecond * BURST_SECONDS;
    this.byteCapacity = (double) bytesPerSecond * BURST_SECONDS;
    this.buckets =
        Caffeine.newBuilder()
            .maximumSize(maxKeys)
            .expireAfterAccess(Duration.ofMinutes(10))
            .build();
  }

  /** Whether a request of this size can ever fit (a full bucket holds it). */
  boolean everFits(long lines, long bytes) {
    return (double) lines <= lineCapacity && (double) bytes <= byteCapacity;
  }

  /**
   * Takes {@code lines} and {@code bytes} from the bucket of {@code key} when both fit.
   *
   * @return whether they fit (and were taken)
   */
  boolean take(K key, long lines, long bytes, long nowMs) {
    Bucket bucket = buckets.get(key, k -> new Bucket(lineCapacity, byteCapacity, nowMs));
    synchronized (bucket) {
      long elapsed = Math.max(0, nowMs - bucket.lastMs);
      bucket.lines = Math.min(lineCapacity, bucket.lines + (double) elapsed * linesPerMs);
      bucket.bytes = Math.min(byteCapacity, bucket.bytes + (double) elapsed * bytesPerMs);
      bucket.lastMs = Math.max(bucket.lastMs, nowMs);
      if ((double) lines > bucket.lines || (double) bytes > bucket.bytes) {
        return false;
      }
      bucket.lines -= (double) lines;
      bucket.bytes -= (double) bytes;
      return true;
    }
  }

  /** Returns what {@link #take} took for {@code key} (capped at the capacity). */
  void giveBack(K key, long lines, long bytes) {
    Bucket bucket = buckets.getIfPresent(key);
    if (bucket == null) {
      return;
    }
    synchronized (bucket) {
      bucket.lines = Math.min(lineCapacity, bucket.lines + (double) lines);
      bucket.bytes = Math.min(byteCapacity, bucket.bytes + (double) bytes);
    }
  }
}
