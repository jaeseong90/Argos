/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.hostagent.otlp;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The baselines of cumulative series, turning each cumulative value into its increase since the
 * previous one (the host agent's custom and self pipelines, ADR-0011 C-343). Bounded: at most
 * {@code maxSeries} series, a series idle for 30 minutes is forgotten (its next value is a new
 * baseline). A first value, a reset (a lower value or a new start time) and an out-of-order value
 * give no increase.
 */
final class CumulativeBaselines {

  private record Key(long entityId, String name, Map<String, String> labels) {}

  private record Baseline(long startNanos, long timeNanos, double value) {}

  private final Cache<Key, Baseline> baselines;

  CumulativeBaselines(int maxSeries) {
    this.baselines =
        Caffeine.newBuilder()
            .maximumSize(maxSeries)
            .expireAfterAccess(Duration.ofMinutes(30))
            .build();
  }

  /**
   * The increase of a cumulative series since its baseline, or null when there is none.
   *
   * @param start the start time of the series (0 when unknown)
   * @param time the time of the value
   */
  @Nullable Double increase(
      long entityId, String name, Map<String, String> labels, long start, long time, double v) {
    Double[] result = {null};
    baselines
        .asMap()
        .compute(
            new Key(entityId, name, labels),
            (k, prev) -> {
              if (prev == null) {
                return new Baseline(start, time, v);
              }
              if (time <= prev.timeNanos()) {
                return prev;
              }
              boolean reset = v < prev.value() || (start != 0 && start != prev.startNanos());
              if (!reset) {
                result[0] = v - prev.value();
              }
              return new Baseline(start, time, v);
            });
    return result[0];
  }

  /** Series with a baseline (tests). */
  long size() {
    baselines.cleanUp();
    return baselines.estimatedSize();
  }
}
