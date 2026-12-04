/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.metric;

import io.argos.server.alert.rule.RuleSpec.TargetType;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The alert metric {@code jvm_crashes} (ADR-0010 C-282 (2)): the JVM crash reports of an
 * application, or of one instance, whose crash time is in the rule window ending now (PostgreSQL
 * {@code crash_reports}). No report is the value 0, not missing data. A result is reused for
 * {@value #CACHE_MS} ms (the engine evaluates every 10 s; reports arrive a minute after the next
 * agent start at the earliest).
 *
 * <p>Read from the alert engine's thread only; a failed query is no data (logged at debug).
 */
public final class JvmCrashesProvider implements MetricProvider {

  /** The count of the crash reports in a window. */
  @FunctionalInterface
  public interface Counter {
    /** Reports of {@code appId} (one instance when {@code instanceId} is not null). */
    long count(int appId, Integer instanceId, Instant from, Instant to);
  }

  /** How long a result is reused. */
  static final long CACHE_MS = 10_000;

  /** Cached results at most. */
  static final int MAX_CACHE = 2_000;

  private static final Logger LOG = LoggerFactory.getLogger(JvmCrashesProvider.class);

  private final Counter counter;
  private final Map<String, Cached> cache =
      new LinkedHashMap<>(64, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
          return size() > MAX_CACHE;
        }
      };

  public JvmCrashesProvider(Counter counter) {
    this.counter = counter;
  }

  @Override
  public MetricValue read(MetricRequest r) {
    if (r.appId() == null || r.metric() != AlertMetric.JVM_CRASHES) {
      return MetricValue.unavailable();
    }
    boolean instance = r.targetType() == TargetType.INSTANCE && r.targetId() != null;
    String key = r.appId() + "|" + (instance ? r.targetId() : "") + "|" + r.windowSeconds();
    Cached c = cache.get(key);
    if (c != null && r.nowMs() - c.atMs < CACHE_MS) {
      return c.value;
    }
    MetricValue v;
    try {
      Instant to = Instant.ofEpochMilli(r.nowMs());
      Instant from = to.minusSeconds(r.windowSeconds());
      Integer instanceId = instance ? (int) r.targetIdAsLong() : null;
      v = MetricValue.of((double) counter.count(r.appId(), instanceId, from, to));
    } catch (RuntimeException e) {
      LOG.debug("The jvm_crashes query failed: {}", e.toString());
      v = MetricValue.noData(0);
    }
    cache.put(key, new Cached(r.nowMs(), v));
    return v;
  }

  private record Cached(long atMs, MetricValue value) {}
}
