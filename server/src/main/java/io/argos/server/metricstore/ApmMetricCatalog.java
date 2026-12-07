/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.metricstore;

import io.argos.server.api.metrics.MetricNames;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.storage.query.QueryExecutor;
import io.argos.server.storage.query.QueryOptions;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The catalog of the APM metric read adapter (ADR-0011 C-291, 13 §6.5): which agent metric series
 * ({@code metric}: instance, stored name with labels) exist, read from the hour rollup of the last
 * {@value #LOOKBACK_HOURS} hours at most every {@link #REFRESH} (lazily, by the first caller after
 * that; the others keep the previous snapshot), never per request. It answers the metric pickers
 * (names, label keys and values of the instances a user may see) and tells the metric store which
 * names belong to the agents, so a generic series never shadows an APM metric.
 *
 * <p>Bounded: at most {@value #MAX_ROWS} (instance, series) pairs; beyond, the snapshot is marked
 * truncated and the rest is not offered in the pickers (queries still find every series of a named
 * metric: they read ClickHouse, not this cache).
 */
@Component
public class ApmMetricCatalog {

  /** How far back the catalog looks. */
  static final int LOOKBACK_HOURS = 24;

  /** How long a snapshot is used. */
  static final Duration REFRESH = Duration.ofMinutes(5);

  /** (instance, series) pairs at most. */
  static final int MAX_ROWS = 150_000;

  private static final Logger LOG = LoggerFactory.getLogger(ApmMetricCatalog.class);

  private final QueryExecutor executor;
  private final Clock clock;
  private final AtomicBoolean refreshing = new AtomicBoolean();
  private volatile Snapshot snapshot = Snapshot.EMPTY;

  public ApmMetricCatalog(QueryExecutor executor, Clock clock) {
    this.executor = executor;
    this.clock = clock;
  }

  /**
   * One stored series name of the agents: the stored name with labels ({@code
   * jvm_memory_used_bytes{area="heap"}}), the base name, the labels and the instance ids reporting
   * it (sorted; an array, not a list, to keep the cache small).
   */
  static final class StoredSeries {
    private final String stored;
    private final String base;
    private final Map<String, String> labels;
    private final int[] instances;

    StoredSeries(String stored, String base, Map<String, String> labels, int[] instances) {
      this.stored = stored;
      this.base = base;
      this.labels = labels;
      this.instances = instances.clone();
    }

    String stored() {
      return stored;
    }

    String base() {
      return base;
    }

    Map<String, String> labels() {
      return labels;
    }

    /** A copy of the instance ids. */
    int[] instances() {
      return instances.clone();
    }

    /** Whether one of {@code visible} reports the series (null: every instance). */
    boolean reportedBy(@Nullable Set<Integer> visible) {
      if (visible == null) {
        return true;
      }
      for (int id : instances) {
        if (visible.contains(id)) {
          return true;
        }
      }
      return false;
    }

    /** The instances of {@code visible} that report the series (null: every instance). */
    long countIn(@Nullable Set<Integer> visible) {
      if (visible == null) {
        return instances.length;
      }
      long n = 0;
      for (int id : instances) {
        if (visible.contains(id)) {
          n++;
        }
      }
      return n;
    }
  }

  /**
   * One base name.
   *
   * @param name the base name
   * @param kind gauge or counter
   * @param unit the unit its suffix names, or null
   * @param series the stored series of the name
   */
  record BaseName(String name, MetricKind kind, @Nullable String unit, List<StoredSeries> series) {}

  /**
   * A snapshot of the catalog.
   *
   * @param names base names, sorted
   * @param readAt when it was read (null: never)
   * @param truncated whether the read was cut at {@link #MAX_ROWS}
   */
  record Snapshot(Map<String, BaseName> names, @Nullable Instant readAt, boolean truncated) {
    static final Snapshot EMPTY = new Snapshot(Map.of(), null, false);
  }

  /** The current snapshot, refreshed when older than {@link #REFRESH}. */
  Snapshot snapshot() {
    Snapshot s = snapshot;
    Instant now = clock.instant();
    if (s.readAt() == null || !now.isBefore(s.readAt().plus(REFRESH))) {
      if (refreshing.compareAndSet(false, true)) {
        try {
          s = read(now);
          snapshot = s;
        } catch (RuntimeException e) {
          LOG.warn("The APM metric catalog could not be read: {}", e.getClass().getSimpleName());
          // Keep the previous snapshot; try again after a minute, not on every call.
          snapshot =
              new Snapshot(
                  s.names(), now.minus(REFRESH).plus(Duration.ofMinutes(1)), s.truncated());
        } finally {
          refreshing.set(false);
        }
      }
    }
    return snapshot;
  }

  /**
   * Whether {@code name} is the base name of an agent metric in the current snapshot (no read: the
   * metric store asks on its write path).
   */
  public boolean isApmName(String name) {
    return snapshot.names().containsKey(name);
  }

  /** The base name, or null when the agents do not report it. */
  @Nullable BaseName base(String name) {
    return snapshot().names().get(name);
  }

  /**
   * Refreshes the snapshot when it is due (the metric store's writer calls it every few minutes, so
   * {@link #isApmName} knows the agents' names without a query on the write path). Never throws.
   */
  void refreshQuietly() {
    try {
      snapshot();
    } catch (RuntimeException e) {
      LOG.debug("APM metric catalog refresh failed: {}", e.getClass().getSimpleName());
    }
  }

  /** Forgets the snapshot (tests). */
  void invalidate() {
    snapshot = Snapshot.EMPTY;
  }

  private Snapshot read(Instant now) {
    Instant since = now.minus(LOOKBACK_HOURS, ChronoUnit.HOURS).truncatedTo(ChronoUnit.HOURS);
    QueryParams params =
        QueryParams.create().dateTime("since", since).int64("limit", MAX_ROWS + 1L);
    Map<String, Map<String, List<Integer>>> byBase = new TreeMap<>();
    Map<String, String> kinds = new HashMap<>();
    int rows = 0;
    boolean truncated = false;
    for (QueryRow r :
        executor.query(
            "metricstore/apm_names",
            params,
            QueryOptions.defaults().withMaxResultRows(MAX_ROWS + 1L))) {
      if (++rows > MAX_ROWS) {
        truncated = true;
        break;
      }
      String stored = r.getString("name");
      String base = MetricNames.base(stored);
      if (!io.argos.server.metricstore.api.MetricTags.NAME.matcher(base).matches()) {
        continue;
      }
      kinds.putIfAbsent(base, r.getString("kind"));
      byBase
          .computeIfAbsent(base, k -> new TreeMap<>())
          .computeIfAbsent(stored, k -> new ArrayList<>())
          .add((int) r.getLong("instance_id"));
    }
    Map<String, BaseName> names = new TreeMap<>();
    for (Map.Entry<String, Map<String, List<Integer>>> e : byBase.entrySet()) {
      List<StoredSeries> series = new ArrayList<>();
      for (Map.Entry<String, List<Integer>> s : e.getValue().entrySet()) {
        int[] ids = s.getValue().stream().mapToInt(Integer::intValue).sorted().toArray();
        series.add(
            new StoredSeries(
                s.getKey(), e.getKey(), Map.copyOf(MetricNames.labels(s.getKey())), ids));
      }
      String kind = kinds.getOrDefault(e.getKey(), "gauge");
      names.put(
          e.getKey(),
          new BaseName(
              e.getKey(),
              "counter".equals(kind) ? MetricKind.COUNTER : MetricKind.GAUGE,
              MetricNames.unit(e.getKey()),
              List.copyOf(series)));
    }
    if (truncated) {
      LOG.warn("The APM metric catalog holds the first {} (instance, series) pairs only", MAX_ROWS);
    }
    return new Snapshot(Map.copyOf(names), now, truncated);
  }

  /** The series of {@code base} reported by one of {@code instances} (null: every instance). */
  static List<StoredSeries> visibleSeries(BaseName base, @Nullable Set<Integer> instances) {
    List<StoredSeries> out = new ArrayList<>();
    for (StoredSeries s : base.series()) {
      if (s.reportedBy(instances)) {
        out.add(s);
      }
    }
    return out;
  }
}
