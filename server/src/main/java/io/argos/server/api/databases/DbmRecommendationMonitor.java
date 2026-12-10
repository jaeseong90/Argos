/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.metricstore.api.MetricKind;
import io.argos.server.metricstore.api.MetricPoint;
import io.argos.server.metricstore.api.MetricSink;
import io.argos.server.storage.postgres.dbm.DbmRecommendationStore;
import io.argos.server.storage.postgres.dbm.DbmRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The recommendation monitor (ADR-0011 C-323, docs/21 §5.5): every 5 minutes, per database with
 * Database Monitoring data, the recommendations of the tab ({@link DbmQueries#recommendations}, the
 * same computation, so the numbers match) become metrics of the database entity:
 *
 * <ul>
 *   <li>{@code db_recommendations{kind, severity, db_entity}}: how many there are now (a kind and
 *       severity that had some in the previous run is written as 0 when it has none);
 *   <li>{@code db_recommendations_new{kind, db_entity}}: the warning and critical ones that were
 *       not in this server's previous run of the database, every kind every run (0 mostly), so the
 *       "new high-impact recommendation" alert fires once and resolves after its window. The first
 *       run of a database after a server start is the baseline: nothing is new.
 * </ul>
 *
 * A recommendation is identified by its kind, database, schema, table, index, query signature and
 * evidence source. At most {@value #MAX_DATABASES} databases and {@link #BUDGET} per run; a failure
 * of one database is one DEBUG line and the next database runs.
 *
 * <p>Every evaluation is also stored ({@link DbmRecommendationStore}, V043, docs/26 section 2.6,
 * ADR-0011 C-326): new recommendations are inserted with their first-seen time, found ones move
 * their last-seen time, ones no longer found are resolved (deleted 90 days later by the nightly
 * clean-up). The fleet list and the database detail read those times. A failure to store is one
 * DEBUG line; the metrics of the run are written anyway.
 */
@Component
public class DbmRecommendationMonitor {

  /** The kinds of recommendations (the order of the tab). */
  public static final List<String> KINDS =
      List.of(
          "long_running",
          "high_impact_blocker",
          "many_rows",
          "missing_index",
          "unused_index",
          "duplicate_index",
          "temp_spill",
          "query_regression",
          "disk_queue_depth",
          "low_storage");

  /** Databases of one run at most. */
  static final int MAX_DATABASES = 1_000;

  /** Time one run may take; the remaining databases wait for the next run. */
  static final Duration BUDGET = Duration.ofMinutes(4);

  /** Recommendation keys remembered per database. */
  static final int MAX_KEYS = 2_000;

  private static final Logger LOG = LoggerFactory.getLogger(DbmRecommendationMonitor.class);

  private final DbmQueries queries;
  private final ObjectProvider<DbmRepository> repository;
  private final ObjectProvider<MetricSink> metrics;
  private final ObjectProvider<DbmRecommendationStore> store;
  private final Clock clock;
  private final Map<Long, Previous> previous = new HashMap<>();

  /** What the previous run saw of a database. */
  record Previous(Set<String> highImpact, Set<String> counted) {}

  /**
   * What one run did.
   *
   * @param databases databases evaluated
   * @param recommendations recommendations counted
   * @param fresh new warning and critical recommendations
   * @param failed databases whose evaluation failed
   */
  public record Run(int databases, int recommendations, int fresh, int failed) {}

  public DbmRecommendationMonitor(
      DbmQueries queries,
      ObjectProvider<DbmRepository> repository,
      ObjectProvider<MetricSink> metrics,
      ObjectProvider<DbmRecommendationStore> store,
      Clock clock) {
    this.queries = queries;
    this.repository = repository;
    this.metrics = metrics;
    this.store = store;
    this.clock = clock;
  }

  /** The scheduled run. */
  @Scheduled(fixedDelayString = "PT5M", initialDelayString = "PT3M")
  public void scheduled() {
    try {
      run();
    } catch (RuntimeException e) {
      LOG.warn("The database recommendation monitor failed: {}", e.getClass().getSimpleName());
    }
  }

  /** One run at the server clock's now. */
  public synchronized Run run() {
    DbmRepository r = repository.getIfAvailable();
    MetricSink sink = metrics.getIfAvailable();
    if (r == null || sink == null) {
      return new Run(0, 0, 0, 0);
    }
    DbmRecommendationStore stored = store.getIfAvailable();
    Instant start = clock.instant();
    int databases = 0;
    int counted = 0;
    int fresh = 0;
    int failed = 0;
    for (long entity : r.entitiesWithTexts(MAX_DATABASES)) {
      if (Duration.between(start, clock.instant()).compareTo(BUDGET) > 0) {
        break;
      }
      Instant now = clock.instant();
      List<DbmViews.Recommendation> recs;
      try {
        recs = queries.recommendations(entity, now, null);
      } catch (RuntimeException e) {
        failed++;
        LOG.debug(
            "The recommendations of database {} could not be computed: {}",
            Long.toUnsignedString(entity),
            e.getClass().getSimpleName());
        continue;
      }
      databases++;
      counted += recs.size();
      Evaluation ev = evaluate(entity, recs, previous.get(entity), now);
      fresh += ev.fresh();
      previous.put(entity, ev.next());
      sink.write(ev.points());
      if (stored != null) {
        try {
          stored.apply(entity, current(recs), now);
        } catch (RuntimeException e) {
          LOG.debug(
              "The recommendations of database {} could not be stored: {}",
              Long.toUnsignedString(entity),
              e.getClass().getSimpleName());
        }
      }
    }
    if (previous.size() > MAX_DATABASES * 2) {
      previous.clear();
    }
    return new Run(databases, counted, fresh, failed);
  }

  /**
   * The points of one database's run.
   *
   * @param points the metric points
   * @param next what to remember for the next run
   * @param fresh the new warning and critical recommendations
   */
  record Evaluation(List<MetricPoint> points, Previous next, int fresh) {}

  /** The metric points of one database's recommendations against the previous run. */
  static Evaluation evaluate(
      long entity, List<DbmViews.Recommendation> recs, @Nullable Previous before, Instant at) {
    String db = Long.toUnsignedString(entity);
    Map<String, Integer> counts = new TreeMap<>();
    Map<String, Integer> newByKind = new LinkedHashMap<>();
    Set<String> highImpact = new HashSet<>();
    for (DbmViews.Recommendation rec : recs) {
      counts.merge(rec.kind() + "\u0000" + rec.severity(), 1, Integer::sum);
      if (!rec.severity().equals("warning") && !rec.severity().equals("critical")) {
        continue;
      }
      String key = key(rec);
      if (highImpact.size() < MAX_KEYS) {
        highImpact.add(key);
      }
      if (before != null && !before.highImpact().contains(key)) {
        newByKind.merge(rec.kind(), 1, Integer::sum);
      }
    }
    List<MetricPoint> points = new ArrayList<>();
    Set<String> written = new HashSet<>(counts.keySet());
    if (before != null) {
      for (String k : before.counted()) {
        counts.putIfAbsent(k, 0);
      }
    }
    for (Map.Entry<String, Integer> e : counts.entrySet()) {
      int sep = e.getKey().indexOf('\u0000');
      Map<String, String> labels = new LinkedHashMap<>();
      labels.put("kind", e.getKey().substring(0, sep));
      labels.put("severity", e.getKey().substring(sep + 1));
      labels.put("db_entity", db);
      points.add(
          new MetricPoint(
              entity, "db_recommendations", labels, MetricKind.GAUGE, "1", at, e.getValue()));
    }
    int fresh = 0;
    for (String kind : KINDS) {
      int n = newByKind.getOrDefault(kind, 0);
      fresh += n;
      points.add(
          new MetricPoint(
              entity,
              "db_recommendations_new",
              Map.of("kind", kind, "db_entity", db),
              MetricKind.GAUGE,
              "1",
              at,
              n));
    }
    return new Evaluation(points, new Previous(highImpact, written), fresh);
  }

  /** The recommendations of one run as the store keeps them (at most {@value #MAX_KEYS}). */
  static List<DbmRecommendationStore.Current> current(List<DbmViews.Recommendation> recs) {
    List<DbmRecommendationStore.Current> out = new ArrayList<>();
    for (DbmViews.Recommendation rec : recs) {
      if (out.size() >= MAX_KEYS) {
        break;
      }
      Object source = rec.detail() == null ? null : rec.detail().get("source");
      Long signature = null;
      if (rec.signature() != null) {
        try {
          signature = SqlSignatures.parse(rec.signature());
        } catch (IllegalArgumentException e) {
          signature = null;
        }
      }
      out.add(
          new DbmRecommendationStore.Current(
              rec.kind(),
              rec.severity(),
              key(rec),
              rec.database(),
              rec.schema(),
              rec.table(),
              rec.index(),
              signature,
              source == null ? null : source.toString(),
              rec.detail() == null ? Map.of() : rec.detail()));
    }
    return out;
  }

  /** The identity of a recommendation. */
  public static String key(DbmViews.Recommendation r) {
    Object source = r.detail() == null ? null : r.detail().get("source");
    return String.join(
        "\u0000",
        r.kind(),
        Objects.toString(r.database(), ""),
        Objects.toString(r.schema(), ""),
        Objects.toString(r.table(), ""),
        Objects.toString(r.index(), ""),
        Objects.toString(r.signature(), ""),
        Objects.toString(source, ""));
  }
}
