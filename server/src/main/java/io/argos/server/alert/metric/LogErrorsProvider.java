/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.alert.metric;

import io.argos.server.alert.rule.RuleSpec.TargetType;
import io.argos.server.storage.query.QueryExecutor;
import io.argos.server.storage.query.QueryOptions;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryResult;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The alert metric {@code log_errors} (ADR-0010 C-280 (8)): ERROR log lines per minute of an
 * application or one instance, counted in the {@code logs} table over the rule window ending now
 * (template {@code sql/alerts/log_errors}, read as {@code argos_reader}). Zero lines is the value
 * 0, not missing data: an application whose agents collect no logs never fires. A result is reused
 * for {@value #CACHE_MS} ms (the engine evaluates every 10 s; ingest lags by seconds).
 *
 * <p>Read from the alert engine's thread only; a failed query is no data (logged at debug).
 */
public final class LogErrorsProvider implements MetricProvider {

  /** How long a result is reused. */
  static final long CACHE_MS = 10_000;

  /** Query timeout (the evaluation thread waits for it). */
  static final int TIMEOUT_SECONDS = 5;

  /** Cached results at most. */
  static final int MAX_CACHE = 2_000;

  private static final Logger LOG = LoggerFactory.getLogger(LogErrorsProvider.class);

  private final QueryExecutor executor;
  private final Map<String, Cached> cache =
      new LinkedHashMap<>(64, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
          return size() > MAX_CACHE;
        }
      };

  public LogErrorsProvider(QueryExecutor executor) {
    this.executor = executor;
  }

  @Override
  public MetricValue read(MetricRequest r) {
    if (r.appId() == null || r.metric() != AlertMetric.LOG_ERRORS) {
      return MetricValue.unavailable();
    }
    boolean instance = r.targetType() == TargetType.INSTANCE && r.targetId() != null;
    String key =
        r.appId()
            + "|"
            + (instance ? r.targetId() : "")
            + "|"
            + r.windowSeconds()
            + "|"
            + r.excludedInstances();
    Cached c = cache.get(key);
    if (c != null && r.nowMs() - c.atMs < CACHE_MS) {
      return c.value;
    }
    MetricValue v;
    try {
      Instant to = Instant.ofEpochMilli(r.nowMs());
      Instant from = to.minusSeconds(r.windowSeconds());
      QueryResult rows =
          executor.query(
              "alerts/log_errors",
              QueryParams.create()
                  .uint32("app", r.appId())
                  .int64("all", instance ? 0 : 1)
                  .uint32("instance", instance ? r.targetIdAsLong() : 0)
                  .int64Array(
                      "excluded",
                      r.excludedInstances().stream().mapToLong(Integer::longValue).toArray())
                  .dateTime64("from", from)
                  .dateTime64("to", to),
              QueryOptions.defaults().withTimeoutSeconds(TIMEOUT_SECONDS));
      long count = rows.isEmpty() || rows.single().isNull("c") ? 0 : rows.single().getLong("c");
      v = MetricValue.of(perMinute(count, r.windowSeconds()));
    } catch (RuntimeException e) {
      LOG.debug("The log_errors query failed: {}", e.toString());
      v = MetricValue.noData(0);
    }
    cache.put(key, new Cached(r.nowMs(), v));
    return v;
  }

  /** Lines per minute of {@code count} lines in {@code windowSeconds}. */
  static double perMinute(long count, long windowSeconds) {
    return count * 60.0 / Math.max(1, windowSeconds);
  }

  private record Cached(long atMs, MetricValue value) {}
}
