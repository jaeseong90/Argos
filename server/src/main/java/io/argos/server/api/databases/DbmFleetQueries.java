/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import io.argos.server.api.active.ActiveThresholds;
import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.query.SourcePlan;
import io.argos.server.api.query.SourceSelector;
import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.entity.api.EntityView;
import io.argos.server.integrations.IntegrationTarget;
import io.argos.server.integrations.embedded.IntegrationTargetService;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.metricstore.MetricSeriesIds;
import io.argos.server.storage.postgres.dbm.DbmFleetRepository;
import io.argos.server.storage.postgres.dbm.DbmRepository;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The reads of the Database Monitoring area screens that span several databases (docs/26 section
 * 2.1, ADR-0011 C-326): the status band and the recent change band, the load of the most loaded
 * databases with their alert intervals, the live sessions of every database (the newest snapshot of
 * each, at most 60 seconds before the time asked for), the queries of every database, the area
 * columns of the database list, and the plan changes of one database (docs/26 section 2.2). Every
 * read takes the databases of a {@link DbmFleetScope.Resolved}: a database the caller may not see
 * is never read (SEC-134). Stored data only: nothing new is collected (docs/26 section 0.3).
 */
@Component
public class DbmFleetQueries {

  /** How old the newest point of a "now" figure may be. */
  static final Duration NOW_WINDOW = Duration.ofSeconds(60);

  /** How old the newest replication lag may be. */
  static final Duration LAG_WINDOW = Duration.ofMinutes(15);

  /** The recent change band. */
  static final Duration CHANGE_WINDOW = Duration.ofHours(24);

  /** How far back the state of an alert unit at the range start is looked for. */
  static final Duration ALERT_LOOKBACK = Duration.ofDays(30);

  /** Points of the list's small load trend. */
  static final int TREND_POINTS = 24;

  /** Databases of the load chart. */
  static final int TOP_LOAD = 10;

  /** Seconds a statement runs before the live screen highlights it (docs/26 section 0.5). */
  public static final int LONG_RUNNING_SECONDS = 30;

  /** Rows of each live session table. */
  static final int LIVE_ROWS = 50;

  /** Root blockers of the live screen at most. */
  static final int BLOCKER_ROWS = 100;

  /** Rows of the queries screen at most. */
  public static final int MAX_QUERY_ROWS = 200;

  /** Groups of the grouped queries view at most, and queries per group. */
  static final int MAX_GROUPS = 50;

  static final int PER_GROUP = 5;

  /** Rows the grouped view ranks its groups from. */
  static final int GROUP_SCAN = 5_000;

  /** Signatures of a text search at most. */
  static final int MAX_SEARCH = 1_000;

  /** Plan changes of one database at most, plans per change shown. */
  static final int MAX_PLAN_CHANGES = 100;

  static final int PLANS_PER_CHANGE = 10;

  /** The window before and after a plan change at most. */
  static final Duration CHANGE_COMPARE_MAX = Duration.ofHours(24);

  /** Rows of the plan sample read (per database, query and plan). */
  static final int PLAN_ROWS = 20_000;

  /** The wait groups of the area, in API order (none is counted as cpu, as the list does). */
  static final List<String> WAIT_GROUPS = DbmQueries.WAIT_GROUPS;

  private static final List<String> SERIES_GROUPS =
      List.of("none", "cpu", "io", "lock", "commit_log", "network", "other");

  private static final Map<String, Integer> SEVERITY_RANK = Map.of("warn", 1, "critical", 2);

  private final TimeQueries time;
  private final DbmQueries queries;
  private final ObjectProvider<DbmRepository> dbm;
  private final ObjectProvider<DbmFleetRepository> fleet;
  private final ObjectProvider<IntegrationTargetService> targets;
  private final ActiveThresholds thresholds;

  public DbmFleetQueries(
      TimeQueries time,
      DbmQueries queries,
      ObjectProvider<DbmRepository> dbm,
      ObjectProvider<DbmFleetRepository> fleet,
      ObjectProvider<IntegrationTargetService> targets,
      ActiveThresholds thresholds) {
    this.time = time;
    this.queries = queries;
    this.dbm = dbm;
    this.fleet = fleet;
    this.targets = targets;
    this.thresholds = thresholds;
  }

  /** The current time of the reads. */
  public Instant now() {
    return time.now();
  }

  /** The operator's default elapsed thresholds (the APM active screen's). */
  public List<Integer> defaultThresholds() {
    return thresholds.values();
  }

  // --- status ----------------------------------------------------------------------------------

  /** The alert state of a database: the highest severity of its firing units. */
  record AlertState(String severity, int firing, @Nullable UUID eventId) {}

  /** The firing or acknowledged alerts of the databases, per database. */
  Map<Long, AlertState> alerts(Collection<Long> ids) {
    DbmFleetRepository r = fleet.getIfAvailable();
    Map<Long, AlertState> out = new HashMap<>();
    if (r == null || ids.isEmpty()) {
      return out;
    }
    for (DbmFleetRepository.ActiveUnit u : r.activeUnits(ids, 20 * Math.max(1, ids.size()))) {
      AlertState prev = out.get(u.entityId());
      if (prev == null) {
        out.put(u.entityId(), new AlertState(u.severity(), 1, u.eventId()));
        continue;
      }
      boolean higher = rank(u.severity()) > rank(prev.severity());
      out.put(
          u.entityId(),
          new AlertState(
              higher ? u.severity() : prev.severity(),
              prev.firing() + 1,
              higher ? u.eventId() : prev.eventId()));
    }
    return out;
  }

  private static int rank(@Nullable String severity) {
    return severity == null ? 0 : SEVERITY_RANK.getOrDefault(severity, 0);
  }

  /** The worst collection status of the enabled targets of each database (or its cluster). */
  Map<Long, String> collection(Collection<Long> ids) {
    Map<Long, ItemStatus> worst = new HashMap<>();
    IntegrationTargetService service = targets.getIfAvailable();
    if (service != null) {
      Set<Long> wanted = new HashSet<>(ids);
      for (IntegrationTargetService.View v : service.list()) {
        IntegrationTarget t = v.target();
        if (!t.enabled()) {
          continue;
        }
        Long cluster = t.placement().clusterEntityId(t.spec().vendor());
        for (Long e :
            cluster == null
                ? List.of(t.spec().entityId())
                : List.of(t.spec().entityId(), cluster)) {
          if (wanted.contains(e)) {
            ItemStatus s = v.health().overall();
            worst.merge(e, s, ItemStatus::worse);
          }
        }
      }
    }
    Map<Long, String> out = new HashMap<>();
    for (long id : ids) {
      out.put(id, worst.getOrDefault(id, ItemStatus.UNKNOWN).key());
    }
    return out;
  }

  /**
   * The status of a database (docs/26 section 2.1.1): the highest severity of its firing alerts;
   * without one, a stopped collection, a reduced one, else ok.
   */
  static String status(@Nullable AlertState alert, String collection) {
    if (alert != null) {
      return "critical".equals(alert.severity()) ? "critical" : "warning";
    }
    return switch (collection) {
      case "critical" -> "collection_failed";
      case "warning" -> "warning";
      default -> "ok";
    };
  }

  /** The newest value of each metric of {@code names} per database in {@code [since, at]}. */
  Map<Long, Map<String, Double>> nowValues(
      Collection<Long> ids, Collection<String> names, Instant since, Instant at) {
    Map<Long, Map<String, Double>> out = new HashMap<>();
    if (ids.isEmpty()) {
      return out;
    }
    QueryParams p =
        QueryParams.create()
            .uint64Array("entities", ids)
            .stringArray("names", names)
            .dateTime("since", since)
            .dateTime("at", at)
            .uint32("limit", (long) ids.size() * names.size() + 1);
    for (QueryRow r : time.run("dbm/fleet_now", p)) {
      Double v = r.getDoubleOrNull("v");
      if (v != null) {
        out.computeIfAbsent(r.getLong("en"), k -> new HashMap<>()).put(r.getString("name"), v);
      }
    }
    return out;
  }

  /** {@code GET /databases/dbm/fleet/status}. */
  public DbmFleetViews.Status status(DbmFleetScope.Resolved scope) {
    List<Long> ids = scope.ids();
    Instant now = time.now();
    Map<Long, AlertState> alerts = alerts(ids);
    Map<Long, String> collection = collection(ids);
    Map<String, Integer> counts = new LinkedHashMap<>();
    DbmFleetViews.STATUSES.forEach(s -> counts.put(s, 0));
    for (long id : ids) {
      counts.merge(status(alerts.get(id), collection.get(id)), 1, Integer::sum);
    }
    Map<Long, Map<String, Double>> values =
        nowValues(ids, List.of("db_blocking_duration_max_seconds"), now.minus(NOW_WINDOW), now);
    Double longest = null;
    Long longestId = null;
    for (long id : ids) {
      Double v = values.getOrDefault(id, Map.of()).get("db_blocking_duration_max_seconds");
      if (v != null && v > 0 && (longest == null || v > longest)) {
        longest = v;
        longestId = id;
      }
    }
    EntityView longestDb = longestId == null ? null : scope.byId().get(longestId);
    return new DbmFleetViews.Status(
        ids.size(),
        counts,
        scope.unmonitored(),
        scope.truncated(),
        longest,
        longestId == null ? null : Long.toUnsignedString(longestId),
        longestDb == null ? null : longestDb.name(),
        changes(ids, now.minus(CHANGE_WINDOW), now));
  }

  /** The change counts of the databases in {@code [from, to)}. */
  DbmFleetViews.Changes changes(List<Long> ids, Instant from, Instant to) {
    DbmFleetRepository r = fleet.getIfAvailable();
    Map<String, Long> events = r == null ? Map.of() : r.eventCounts(ids, from, to);
    long settings =
        r == null ? 0 : r.settingChanges(ids, from, to).values().stream().mapToLong(x -> x).sum();
    long deadlocks = 0;
    if (!ids.isEmpty()) {
      QueryParams p =
          QueryParams.create()
              .uint64Array("entities", ids)
              .string("name", "db_deadlocks")
              .dateTime("from", from)
              .dateTime("to", to)
              .uint32("limit", ids.size() + 1L);
      for (QueryRow row : time.run("dbm/fleet_counter_sum", p)) {
        Double v = row.getDoubleOrNull("v");
        deadlocks += v == null ? 0 : Math.round(Math.max(0, v));
      }
    }
    return new DbmFleetViews.Changes(
        from,
        to,
        events.getOrDefault("role_change", 0L),
        events.getOrDefault("plan_cost_change", 0L),
        settings,
        deadlocks,
        events.getOrDefault("aws_event", 0L));
  }

  // --- the database list -----------------------------------------------------------------------

  /**
   * The list rows with the area columns (docs/26 section 2.1.1): status, alerts, the longest
   * running statement and blocking now, the replication lag and the small load trend.
   */
  public List<DbmViews.Summary> enrich(
      List<DbmViews.Summary> rows, Instant from, Instant to, @Nullable HttpServletRequest request) {
    if (rows.isEmpty()) {
      return rows;
    }
    List<Long> ids = new ArrayList<>(rows.size());
    rows.forEach(r -> ids.add(Long.parseUnsignedLong(r.entityId())));
    Instant now = time.now();
    Map<Long, AlertState> alerts = alerts(ids);
    Map<Long, Map<String, Double>> current =
        nowValues(
            ids,
            List.of("db_longest_query_seconds", "db_blocking_duration_max_seconds"),
            now.minus(NOW_WINDOW),
            now);
    Map<Long, Map<String, Double>> lag =
        nowValues(ids, List.of("db_replication_lag_seconds"), now.minus(LAG_WINDOW), now);
    Map<Long, List<@Nullable Double>> trends = trends(ids, from, to, request);
    List<DbmViews.Summary> out = new ArrayList<>(rows.size());
    for (DbmViews.Summary row : rows) {
      long id = Long.parseUnsignedLong(row.entityId());
      AlertState alert = alerts.get(id);
      Map<String, Double> c = current.getOrDefault(id, Map.of());
      out.add(
          row.withArea(
              status(alert, row.collectionStatus()),
              alert == null ? null : alert.severity(),
              alert == null ? 0 : alert.firing(),
              alert == null || alert.eventId() == null ? null : alert.eventId().toString(),
              c.get("db_longest_query_seconds"),
              c.get("db_blocking_duration_max_seconds"),
              lag.getOrDefault(id, Map.of()).get("db_replication_lag_seconds"),
              trends.getOrDefault(id, List.of())));
    }
    return out;
  }

  /** The small load trends (24 steps of the range) of the databases. */
  Map<Long, List<@Nullable Double>> trends(
      List<Long> ids, Instant from, Instant to, @Nullable HttpServletRequest request) {
    Map<Long, List<@Nullable Double>> out = new HashMap<>();
    SourcePlan plan = metricPlan(from, to, null, request);
    long step = Math.max(1, plan.stepSeconds());
    long span = Math.max(step, Duration.between(from, to).toSeconds());
    long trend = Math.max(step, ((span / TREND_POINTS + step - 1) / step) * step);
    int points = (int) Math.min(TREND_POINTS, Math.max(1, (span + trend - 1) / trend));
    // The last point is the bucket of the range's end (the newest load) and the others go back one
    // bucket each: a start off the bucket grid does not add a 25th point (docs/26 2.1.1).
    long origin = Math.floorDiv(to.getEpochSecond() - 1, trend) * trend - (points - 1L) * trend;
    QueryParams p =
        QueryParams.create()
            .uint64Array("entities", ids)
            .uint32("trend_seconds", trend)
            .uint32("max_rows", (long) ids.size() * (points + 1) + 1);
    for (QueryRow r : time.run("dbm/fleet_load_trend.outer", "dbm/fleet_load", plan, p)) {
      int i = (int) ((r.getInstant("tb").getEpochSecond() - origin) / trend);
      if (i < 0 || i >= points) {
        continue;
      }
      List<@Nullable Double> values = out.computeIfAbsent(r.getLong("en"), k -> nulls(points));
      values.set(i, r.getDoubleOrNull("l"));
    }
    return out;
  }

  /** The metrics plan of a range (raw, 1-minute and 1-hour metric points). */
  public SourcePlan metricPlan(
      Instant from, Instant to, @Nullable String step, @Nullable HttpServletRequest request) {
    return time.sources()
        .plan(from, to, step, SourceSelector.SERIES_MAX, time.sources().metrics(), request);
  }

  // --- load --------------------------------------------------------------------------------

  /** {@code GET /databases/dbm/fleet/load}. */
  public DbmFleetViews.Load load(DbmFleetScope.Resolved scope, SourcePlan plan) {
    List<Long> ids = scope.ids();
    int n = plan.buckets();
    Map<String, List<@Nullable Double>> byGroup = new LinkedHashMap<>();
    WAIT_GROUPS.forEach(g -> byGroup.put(g, nulls(n)));
    if (ids.isEmpty()) {
      return new DbmFleetViews.Load(plan.bucketStarts(), plan.stepSeconds(), List.of(), byGroup, 0);
    }
    QueryParams rank =
        QueryParams.create().uint64Array("entities", ids).uint32("limit", ids.size() + 1L);
    List<long[]> order = new ArrayList<>();
    Map<Long, double[]> figures = new HashMap<>();
    int ranked = 0;
    for (QueryRow r : time.run("dbm/fleet_load_rank.outer", "dbm/fleet_load", plan, rank)) {
      ranked++;
      long en = r.getLong("en");
      if (order.size() < TOP_LOAD) {
        order.add(new long[] {en});
        figures.put(en, new double[] {r.getDouble("load"), r.getDouble("peak")});
      }
    }
    List<Long> top = new ArrayList<>();
    order.forEach(o -> top.add(o[0]));
    Map<Long, List<@Nullable Double>> totals = new HashMap<>();
    if (!top.isEmpty()) {
      List<Long> sids = new ArrayList<>();
      List<String> groups = new ArrayList<>();
      for (long en : top) {
        for (String g : SERIES_GROUPS) {
          sids.add(MetricSeriesIds.of(en, "db_active_sessions", Map.of("wait_group", g)));
          groups.add("none".equals(g) ? "cpu" : g);
        }
      }
      QueryParams p =
          QueryParams.create()
              .uint64Array("entities", top)
              .uint64Array("sids", sids)
              .stringArray("groups", groups)
              .uint32("trend_seconds", Math.max(1, plan.stepSeconds()))
              .uint32("max_rows", (long) top.size() * WAIT_GROUPS.size() * (n + 1) + 1);
      for (QueryRow r : time.run("dbm/fleet_load_series.outer", "dbm/fleet_load", plan, p)) {
        int i = plan.bucketIndex(r.getInstant("tb"));
        Double v = r.getDoubleOrNull("l");
        if (i < 0 || v == null) {
          continue;
        }
        List<@Nullable Double> total = totals.computeIfAbsent(r.getLong("en"), k -> nulls(n));
        Double before = total.get(i);
        total.set(i, before == null ? v : before + v);
        List<@Nullable Double> g = byGroup.get(r.getString("g"));
        if (g != null) {
          Double gb = g.get(i);
          g.set(i, gb == null ? v : gb + v);
        }
      }
    }
    Map<Long, List<DbmFleetViews.AlertBand>> bands = alertBands(top, plan.from(), plan.to());
    Map<Long, EntityView> byId = scope.byId();
    List<DbmFleetViews.LoadSeries> series = new ArrayList<>();
    for (long en : top) {
      EntityView v = byId.get(en);
      double[] f = figures.get(en);
      series.add(
          new DbmFleetViews.LoadSeries(
              Long.toUnsignedString(en),
              v == null ? Long.toUnsignedString(en) : v.name(),
              scope.vendor(en),
              f == null ? null : finite(f[0]),
              f == null ? null : finite(f[1]),
              totals.getOrDefault(en, nulls(n)),
              bands.getOrDefault(en, List.of())));
    }
    return new DbmFleetViews.Load(plan.bucketStarts(), plan.stepSeconds(), series, byGroup, ranked);
  }

  /**
   * The alert intervals of the databases in {@code [from, to)}: a unit's FIRING or ACKED stretch,
   * started before the range when its last earlier transition left it firing, open while it still
   * fires.
   */
  Map<Long, List<DbmFleetViews.AlertBand>> alertBands(
      Collection<Long> ids, Instant from, Instant to) {
    Map<Long, List<DbmFleetViews.AlertBand>> out = new HashMap<>();
    DbmFleetRepository r = fleet.getIfAvailable();
    if (r == null || ids.isEmpty()) {
      return out;
    }
    record Open(long entity, String rule, Instant since, String severity) {}
    Map<String, Open> open = new LinkedHashMap<>();
    for (DbmFleetRepository.AlertTransition t :
        r.alertStatesBefore(
            ids, from.minus(ALERT_LOOKBACK), from, DbmFleetRepository.MAX_ALERT_EVENTS)) {
      if (firing(t.toState())) {
        open.put(
            t.ruleId() + "|" + t.unit(),
            new Open(t.entityId(), t.ruleId().toString(), from, severityOf(t.severity())));
      }
    }
    for (DbmFleetRepository.AlertTransition t :
        r.alertTransitions(ids, from, to, DbmFleetRepository.MAX_ALERT_EVENTS)) {
      String key = t.ruleId() + "|" + t.unit();
      Open o = open.get(key);
      if (firing(t.toState())) {
        String severity = severityOf(t.severity());
        if (o == null) {
          open.put(key, new Open(t.entityId(), t.ruleId().toString(), t.ts(), severity));
        } else if (!o.severity().equals(severity)) {
          out.computeIfAbsent(o.entity(), k -> new ArrayList<>())
              .add(new DbmFleetViews.AlertBand(o.since(), t.ts(), o.severity(), o.rule()));
          open.put(key, new Open(o.entity(), o.rule(), t.ts(), severity));
        }
      } else if (o != null && !"PENDING".equals(t.toState())) {
        out.computeIfAbsent(o.entity(), k -> new ArrayList<>())
            .add(new DbmFleetViews.AlertBand(o.since(), t.ts(), o.severity(), o.rule()));
        open.remove(key);
      }
    }
    // Still firing at the range's end: open (null end) when the range reaches now, else cut at
    // the end (what happened after the range is not read).
    boolean current = !to.isBefore(now().minus(NOW_WINDOW));
    for (Open o : open.values()) {
      out.computeIfAbsent(o.entity(), k -> new ArrayList<>())
          .add(new DbmFleetViews.AlertBand(o.since(), current ? null : to, o.severity(), o.rule()));
    }
    out.values().forEach(l -> l.sort(Comparator.comparing(DbmFleetViews.AlertBand::from)));
    return out;
  }

  private static boolean firing(String state) {
    return "FIRING".equals(state) || "ACKED".equals(state);
  }

  private static String severityOf(@Nullable String severity) {
    return "critical".equals(severity) ? "critical" : "warn";
  }

  // --- live sessions -----------------------------------------------------------------------

  /** {@code GET /databases/dbm/fleet/live}. */
  public DbmFleetViews.Live live(
      DbmFleetScope.Resolved scope, Instant at, List<Integer> bucketThresholds) {
    List<Long> ids = scope.ids();
    Instant asked = at.truncatedTo(ChronoUnit.SECONDS);
    Instant since = asked.minus(NOW_WINDOW);
    Map<Long, EntityView> byId = scope.byId();
    Map<Long, QueryRow> rows = new HashMap<>();
    List<DbmFleetViews.LiveSession> blockers = new ArrayList<>();
    List<DbmFleetViews.LiveSession> longRunning = new ArrayList<>();
    List<DbmFleetViews.LiveSession> idle = new ArrayList<>();
    if (!ids.isEmpty()) {
      QueryParams base =
          QueryParams.create()
              .uint64Array("entities", ids)
              .dateTime("since", since)
              .dateTime("at", asked);
      QueryParams d =
          base.copy()
              .uint32("t1", bucketThresholds.get(0))
              .uint32("t2", bucketThresholds.get(1))
              .uint32("t3", bucketThresholds.get(2))
              .uint32("limit", ids.size() + 1L);
      for (QueryRow r : time.run("dbm/fleet_live_databases", d)) {
        rows.put(r.getLong("en"), r);
      }
      List<QueryRow> blockerRows = new ArrayList<>();
      for (QueryRow r :
          time.run("dbm/fleet_live_blockers", base.copy().uint32("limit", BLOCKER_ROWS))) {
        blockerRows.add(r);
      }
      List<QueryRow> longRows = new ArrayList<>();
      for (QueryRow r :
          time.run(
              "dbm/fleet_live_sessions",
              base.copy()
                  .uint32("idle", 0)
                  .uint32("long_ms", LONG_RUNNING_SECONDS * 1000L)
                  .uint32("limit", LIVE_ROWS))) {
        longRows.add(r);
      }
      List<QueryRow> idleRows = new ArrayList<>();
      for (QueryRow r :
          time.run(
              "dbm/fleet_live_sessions",
              base.copy()
                  .uint32("idle", 1)
                  .uint32("long_ms", LONG_RUNNING_SECONDS * 1000L)
                  .uint32("limit", LIVE_ROWS))) {
        idleRows.add(r);
      }
      Map<Long, Set<Long>> sigs = new HashMap<>();
      for (List<QueryRow> list : List.of(blockerRows, longRows, idleRows)) {
        for (QueryRow r : list) {
          long s = r.getLong("s");
          if (s != 0) {
            sigs.computeIfAbsent(r.getLong("en"), k -> new HashSet<>()).add(s);
          }
        }
      }
      Map<String, DbmRepository.TextRow> texts = texts(sigs);
      for (QueryRow r : blockerRows) {
        blockers.add(session(r, byId, texts, true));
      }
      for (QueryRow r : longRows) {
        longRunning.add(session(r, byId, texts, false));
      }
      for (QueryRow r : idleRows) {
        idle.add(session(r, byId, texts, false));
      }
    }
    List<DbmFleetViews.LiveDatabase> databases = new ArrayList<>();
    for (EntityView v : scope.databases()) {
      QueryRow r = rows.get(v.id());
      String id = Long.toUnsignedString(v.id());
      if (r == null) {
        databases.add(
            new DbmFleetViews.LiveDatabase(
                id,
                v.name(),
                scope.vendor(v.id()),
                null,
                null,
                0,
                0,
                List.of(0, 0, 0, 0),
                0,
                null,
                null,
                0,
                null,
                false));
        continue;
      }
      Instant ts = r.getInstant("snap_ts");
      databases.add(
          new DbmFleetViews.LiveDatabase(
              id,
              v.name(),
              scope.vendor(v.id()),
              ts,
              Math.max(0, Duration.between(ts, asked).toSeconds()),
              (int) r.getLong("n_sessions"),
              (int) r.getLong("n_active"),
              List.of(
                  (int) r.getLong("b0"),
                  (int) r.getLong("b1"),
                  (int) r.getLong("b2"),
                  (int) r.getLong("b3")),
              (int) r.getLong("lock_waits"),
              seconds(r.getLong("longest_ms")),
              seconds(r.getLong("longest_wait_ms")),
              (int) r.getLong("idle_in_tx"),
              seconds(r.getLong("idle_in_tx_ms")),
              r.getLong("n_truncated") != 0));
    }
    // Lock waits first, then the longest bucket, then active sessions (docs/26 section 2.1.2).
    databases.sort(
        Comparator.comparingInt(DbmFleetViews.LiveDatabase::lockWaits)
            .reversed()
            .thenComparing(
                Comparator.comparingInt((DbmFleetViews.LiveDatabase x) -> x.buckets().get(3))
                    .reversed())
            .thenComparing(Comparator.comparingInt(DbmFleetViews.LiveDatabase::active).reversed())
            .thenComparing(DbmFleetViews.LiveDatabase::name, String.CASE_INSENSITIVE_ORDER));
    return new DbmFleetViews.Live(
        asked,
        bucketThresholds,
        thresholds.values(),
        databases,
        blockers,
        longRunning,
        idle,
        LONG_RUNNING_SECONDS);
  }

  private Map<String, DbmRepository.TextRow> texts(Map<Long, Set<Long>> sigs) {
    Map<String, DbmRepository.TextRow> out = new HashMap<>();
    DbmRepository r = dbm.getIfAvailable();
    if (r == null) {
      return out;
    }
    for (Map.Entry<Long, Set<Long>> e : sigs.entrySet()) {
      for (Map.Entry<Long, DbmRepository.TextRow> t :
          r.texts(e.getKey(), e.getValue()).entrySet()) {
        out.put(e.getKey() + ":" + t.getKey(), t.getValue());
      }
    }
    return out;
  }

  private static DbmFleetViews.LiveSession session(
      QueryRow r,
      Map<Long, EntityView> byId,
      Map<String, DbmRepository.TextRow> texts,
      boolean blocker) {
    long en = r.getLong("en");
    long s = r.getLong("s");
    EntityView v = byId.get(en);
    DbmRepository.TextRow text = s == 0 ? null : texts.get(en + ":" + s);
    return new DbmFleetViews.LiveSession(
        Long.toUnsignedString(en),
        v == null ? Long.toUnsignedString(en) : v.name(),
        r.getInstant("ts"),
        r.getString("sid"),
        blankToNull(r.getString("database")),
        blankToNull(r.getString("user")),
        blankToNull(r.getString("application")),
        blankToNull(r.getString("client")),
        r.getString("state"),
        r.getString("wait_group"),
        s == 0 ? null : SqlSignatures.format(s),
        text == null ? null : text.text(),
        seconds(r.getLong("statement_ms")),
        seconds(r.getLong("transaction_ms")),
        blocker ? (int) r.getLong("blocked") : null,
        blocker ? seconds(r.getLong("longest_wait_ms")) : null,
        !blocker && r.getLong("waiting") != 0);
  }

  // --- queries -----------------------------------------------------------------------------

  /** The filter of {@code GET /databases/dbm/fleet/queries}. */
  public record QueryFilter(
      String sort,
      boolean descending,
      int limit,
      String database,
      String user,
      @Nullable Long signature,
      @Nullable String search,
      boolean split,
      List<String> group) {}

  /** {@code GET /databases/dbm/fleet/queries}. */
  public DbmFleetViews.Queries queries(
      DbmFleetScope.Resolved scope, SourcePlan plan, QueryFilter f) {
    List<Long> ids = scope.ids();
    if (ids.isEmpty()) {
      return new DbmFleetViews.Queries(List.of(), List.of(), 0, 0, 0, 0);
    }
    Collection<Long> sigs = null;
    if (f.signature() != null) {
      sigs = List.of(f.signature());
    } else if (f.search() != null && !f.search().isBlank()) {
      DbmFleetRepository r = fleet.getIfAvailable();
      sigs = r == null ? List.of() : r.searchTexts(ids, f.search().strip(), MAX_SEARCH);
      if (sigs.isEmpty()) {
        return new DbmFleetViews.Queries(List.of(), List.of(), 0, 0, 0, ids.size());
      }
    }
    boolean grouped = !f.group().isEmpty();
    boolean byEntity = f.split() || f.group().contains("db") || f.group().contains("engine");
    QueryParams p = statParams(ids, f, sigs);
    // Totals of the scope (the share of each row and the other row).
    double totalTime = 0;
    long totalCalls = 0;
    long totalRows = 0;
    long totalErrors = 0;
    long totalPresent = 0;
    long signatures = 0;
    for (QueryRow r : time.run("dbm/fleet_stat_total.outer", "dbm/fleet_stat", plan, p)) {
      totalTime = r.getDouble("t");
      totalCalls = r.getLong("c");
      totalRows = r.getLong("r");
      totalErrors = r.getLong("e");
      totalPresent = r.getLong("pr");
      signatures = r.getLong("signatures");
    }
    QueryParams q =
        p.copy()
            .int64("by_en", byEntity ? 1 : 0)
            .int64("by_db", f.group().contains("database") ? 1 : 0)
            .int64("by_user", f.group().contains("user") ? 1 : 0)
            .string("sort", f.sort())
            .float64("dir", f.descending() ? 1 : -1)
            .uint32("limit", grouped ? GROUP_SCAN : f.limit());
    List<QueryRow> rows = new ArrayList<>();
    for (QueryRow r : time.run("dbm/fleet_stat.outer", "dbm/fleet_stat", plan, q)) {
      rows.add(r);
    }
    Set<Long> rowSigs = new HashSet<>();
    rows.forEach(r -> rowSigs.add(r.getLong("s")));
    DbmFleetRepository fr = fleet.getIfAvailable();
    Map<Long, DbmFleetRepository.SignatureText> texts =
        fr == null ? Map.of() : fr.texts(ids, rowSigs);
    Map<Long, Long> firstEntity = firstEntities(ids, plan, f, rowSigs, byEntity);
    double seconds = Math.max(1, Duration.between(plan.from(), plan.to()).toSeconds());
    Map<Long, EntityView> byId = scope.byId();
    List<DbmFleetViews.QueryRow> out = new ArrayList<>();
    for (QueryRow r : rows) {
      out.add(queryRow(r, texts, firstEntity, byId, scope, totalTime, seconds, byEntity, f));
    }
    List<DbmFleetViews.QueryGroup> groups = List.of();
    List<DbmFleetViews.QueryRow> shown = out;
    if (grouped) {
      groups = group(out, f.group(), totalTime, byId);
      shown = List.of();
    } else {
      double shownTime = 0;
      long shownCalls = 0;
      long shownRows = 0;
      long shownErrors = 0;
      for (DbmFleetViews.QueryRow row : out) {
        shownTime += row.totalTimeMs();
        shownCalls += row.calls();
        shownRows += row.rows();
        shownErrors += row.errors() == null ? 0 : row.errors();
      }
      double otherTime = totalTime - shownTime;
      long otherCalls = totalCalls - shownCalls;
      if (otherCalls > 0 || otherTime > 0.0005) {
        shown = new ArrayList<>(out);
        shown.add(
            new DbmFleetViews.QueryRow(
                "0",
                true,
                null,
                false,
                null,
                null,
                null,
                null,
                null,
                0,
                null,
                Math.max(0, otherCalls),
                Math.max(0, otherCalls) / seconds,
                Math.max(0, otherTime),
                otherCalls <= 0 ? null : Math.max(0, otherTime) / otherCalls,
                Math.max(0, totalRows - shownRows),
                (totalPresent & (1L << 63)) != 0 ? Math.max(0, totalErrors - shownErrors) : null,
                totalTime > 0 ? Math.max(0, otherTime) / totalTime : null));
      }
    }
    return new DbmFleetViews.Queries(shown, groups, totalTime, totalCalls, signatures, ids.size());
  }

  /** For rows not split by database: one database each signature ran on (the row's link). */
  private Map<Long, Long> firstEntities(
      List<Long> ids, SourcePlan plan, QueryFilter f, Set<Long> sigs, boolean byEntity) {
    Map<Long, Long> out = new HashMap<>();
    if (byEntity || sigs.isEmpty()) {
      return out;
    }
    QueryParams q =
        statParams(ids, f, sigs)
            .int64("by_en", 1)
            .int64("by_db", 0)
            .int64("by_user", 0)
            .string("sort", "total_time_ms")
            .float64("dir", 1)
            .uint32("limit", Math.min(GROUP_SCAN, (long) sigs.size() * ids.size()));
    for (QueryRow r : time.run("dbm/fleet_stat.outer", "dbm/fleet_stat", plan, q)) {
      out.putIfAbsent(r.getLong("s"), r.getLong("gen"));
    }
    return out;
  }

  /** The filter values of the query statistic fragments (null signatures: every query). */
  private static QueryParams statParams(
      List<Long> ids, QueryFilter f, @Nullable Collection<Long> sigs) {
    return QueryParams.create()
        .uint64Array("entities", ids)
        .string("database", f.database())
        .string("user", f.user())
        .int64("sig_all", sigs == null ? 1 : 0)
        .uint64Array("sigs", sigs == null ? List.of() : sigs);
  }

  private static DbmFleetViews.QueryRow queryRow(
      QueryRow r,
      Map<Long, DbmFleetRepository.SignatureText> texts,
      Map<Long, Long> firstEntity,
      Map<Long, EntityView> byId,
      DbmFleetScope.Resolved scope,
      double totalTime,
      double seconds,
      boolean byEntity,
      QueryFilter f) {
    long s = r.getLong("s");
    long c = r.getLong("c");
    double t = r.getDouble("t");
    long en = byEntity ? r.getLong("gen") : 0;
    EntityView v = byEntity ? byId.get(en) : null;
    DbmFleetRepository.SignatureText text = texts.get(s);
    Long first = byEntity ? Long.valueOf(en) : firstEntity.get(s);
    return new DbmFleetViews.QueryRow(
        SqlSignatures.format(s),
        false,
        text == null ? null : text.text(),
        text != null && text.truncated(),
        byEntity ? Long.toUnsignedString(en) : null,
        v == null ? null : v.name(),
        byEntity ? scope.vendor(en) : null,
        f.group().contains("database") ? r.getString("gd") : null,
        f.group().contains("user") ? r.getString("gu") : null,
        (int) r.getLong("dbs"),
        first == null ? null : Long.toUnsignedString(first),
        c,
        c / seconds,
        t,
        c == 0 ? null : t / c,
        r.getLong("r"),
        (r.getLong("pr") & (1L << 63)) != 0 ? r.getLong("e") : null,
        totalTime > 0 ? t / totalTime : null);
  }

  /** The groups of the grouped view: groups by total time, the top queries of each. */
  private static List<DbmFleetViews.QueryGroup> group(
      List<DbmFleetViews.QueryRow> rows,
      List<String> keys,
      double totalTime,
      Map<Long, EntityView> byId) {
    Map<String, GroupAcc> groups = new LinkedHashMap<>();
    for (DbmFleetViews.QueryRow row : rows) {
      Map<String, String> key = new LinkedHashMap<>();
      for (String k : keys) {
        key.put(
            k,
            switch (k) {
              case "engine" -> row.engine() == null ? "other" : row.engine();
              case "db" -> row.entityId() == null ? "" : row.entityId();
              case "database" -> row.database() == null ? "" : row.database();
              case "user" -> row.user() == null ? "" : row.user();
              default -> "";
            });
      }
      GroupAcc acc = groups.computeIfAbsent(key.toString(), x -> new GroupAcc(key));
      acc.rows.add(row);
      acc.time += row.totalTimeMs();
      acc.calls += row.calls();
    }
    List<GroupAcc> ordered = new ArrayList<>(groups.values());
    ordered.sort(Comparator.comparingDouble((GroupAcc a) -> a.time).reversed());
    List<DbmFleetViews.QueryGroup> out = new ArrayList<>();
    for (GroupAcc a : ordered.subList(0, Math.min(MAX_GROUPS, ordered.size()))) {
      String db = a.key.get("db");
      EntityView v = db == null || db.isEmpty() ? null : byId.get(Long.parseUnsignedLong(db));
      out.add(
          new DbmFleetViews.QueryGroup(
              a.key,
              v == null ? null : v.name(),
              a.calls,
              a.time,
              totalTime > 0 ? a.time / totalTime : null,
              List.copyOf(a.rows.subList(0, Math.min(PER_GROUP, a.rows.size()))),
              Math.max(0, a.rows.size() - PER_GROUP)));
    }
    return out;
  }

  /** One group being summed. */
  private static final class GroupAcc {
    final Map<String, String> key;
    final List<DbmFleetViews.QueryRow> rows = new ArrayList<>();
    double time;
    long calls;

    GroupAcc(Map<String, String> key) {
      this.key = key;
    }
  }

  // --- plan changes of one database ----------------------------------------------------------

  /** {@code GET /databases/{entityId}/dbm/plan-changes}. */
  public List<DbmFleetViews.PlanChange> planChanges(
      long entity, Instant from, Instant to, @Nullable HttpServletRequest request) {
    // The plans of [from - 30 days, to) of the queries that ran more than one plan and ran in
    // [from, to) (the DB-ANALYSIS lane's template dbm/fleet_plan_changes, one database here).
    Instant lookback = to.minus(Duration.ofDays(30));
    QueryParams p =
        QueryParams.create()
            .uint64Array("entities", List.of(entity))
            .dateTime("lookback", lookback.isBefore(from) ? lookback : from)
            .dateTime("from", from)
            .dateTime("to", to)
            .uint32("limit", PLAN_ROWS);
    Map<Long, List<DbmFleetViews.ChangePlan>> plans = new LinkedHashMap<>();
    for (QueryRow r : time.run("dbm/fleet_plan_changes", p)) {
      plans
          .computeIfAbsent(r.getLong("s"), k -> new ArrayList<>())
          .add(
              new DbmFleetViews.ChangePlan(
                  SqlSignatures.format(r.getLong("ps")),
                  r.getInstant("first_seen"),
                  r.getInstant("last_seen"),
                  r.getLong("samples"),
                  r.getDoubleOrNull("cost"),
                  r.getDoubleOrNull("est_rows")));
    }
    record Change(
        long signature,
        DbmFleetViews.ChangePlan before,
        DbmFleetViews.ChangePlan after,
        List<DbmFleetViews.ChangePlan> plans) {}
    List<Change> changes = new ArrayList<>();
    for (Map.Entry<Long, List<DbmFleetViews.ChangePlan>> e : plans.entrySet()) {
      List<DbmFleetViews.ChangePlan> list = new ArrayList<>(e.getValue());
      list.sort(Comparator.comparing(DbmFleetViews.ChangePlan::firstSeen));
      // The newest plan first seen in [from, to) that follows another plan.
      DbmFleetViews.ChangePlan after = null;
      for (int i = list.size() - 1; i >= 1; i--) {
        DbmFleetViews.ChangePlan c = list.get(i);
        if (!c.firstSeen().isBefore(from) && c.firstSeen().isBefore(to)) {
          after = c;
          break;
        }
      }
      if (after == null) {
        continue;
      }
      DbmFleetViews.ChangePlan pivot = after;
      DbmFleetViews.ChangePlan before =
          list.stream()
              .filter(c -> !c.equals(pivot) && c.firstSeen().isBefore(pivot.firstSeen()))
              .max(
                  Comparator.comparing(DbmFleetViews.ChangePlan::lastSeen)
                      .thenComparingLong(DbmFleetViews.ChangePlan::samples))
              .orElse(null);
      if (before == null) {
        continue;
      }
      List<DbmFleetViews.ChangePlan> newest = new ArrayList<>(list);
      newest.sort(Comparator.comparing(DbmFleetViews.ChangePlan::firstSeen).reversed());
      changes.add(
          new Change(
              e.getKey(),
              before,
              after,
              newest.subList(0, Math.min(PLANS_PER_CHANGE, newest.size()))));
    }
    changes.sort(Comparator.comparing((Change c) -> c.after().firstSeen()).reversed());
    if (changes.size() > MAX_PLAN_CHANGES) {
      changes = changes.subList(0, MAX_PLAN_CHANGES);
    }
    if (changes.isEmpty()) {
      return List.of();
    }
    // Average latency before and after each change: one series read over the range and as much
    // before it as the range is long (at most 24 hours each side).
    Duration span = Duration.between(from, to);
    Duration window = span.compareTo(CHANGE_COMPARE_MAX) > 0 ? CHANGE_COMPARE_MAX : span;
    Instant seriesFrom = from.minus(window);
    SourcePlan plan = queries.plan(seriesFrom, to, null, request);
    List<Long> sigs = new ArrayList<>();
    changes.forEach(c -> sigs.add(c.signature()));
    QueryParams s =
        QueryParams.create()
            .uint64("entity", entity)
            .uint64Array("sigs", sigs)
            .uint32("max_rows", (long) sigs.size() * (plan.buckets() + 1) + 1);
    Map<Long, List<long[]>> calls = new HashMap<>();
    Map<Long, List<double[]>> spent = new HashMap<>();
    for (QueryRow r : time.run("dbm/fleet_sig_series.outer", "dbm/fleet_sig_series", plan, s)) {
      long sig = r.getLong("s");
      long b = r.getInstant("b").getEpochSecond();
      calls.computeIfAbsent(sig, k -> new ArrayList<>()).add(new long[] {b, r.getLong("c")});
      spent.computeIfAbsent(sig, k -> new ArrayList<>()).add(new double[] {b, r.getDouble("t")});
    }
    DbmRepository repo = dbm.getIfAvailable();
    Map<Long, DbmRepository.TextRow> texts = repo == null ? Map.of() : repo.texts(entity, sigs);
    Map<Long, String> events = planEvents(entity, from, to, sigs);
    List<DbmFleetViews.PlanChange> out = new ArrayList<>();
    for (Change c : changes) {
      long at = c.after().firstSeen().getEpochSecond();
      long w = Math.max(plan.stepSeconds(), Math.min(window.toSeconds(), to.getEpochSecond() - at));
      long[] before = new long[1];
      long[] after = new long[1];
      double[] beforeT = new double[1];
      double[] afterT = new double[1];
      List<long[]> cl = calls.getOrDefault(c.signature(), List.of());
      List<double[]> tl = spent.getOrDefault(c.signature(), List.of());
      for (int i = 0; i < cl.size(); i++) {
        long b = cl.get(i)[0];
        if (b >= at - w && b < at) {
          before[0] += cl.get(i)[1];
          beforeT[0] += tl.get(i)[1];
        } else if (b >= at && b < at + w) {
          after[0] += cl.get(i)[1];
          afterT[0] += tl.get(i)[1];
        }
      }
      Double beforeAvg = before[0] == 0 ? null : beforeT[0] / before[0];
      Double afterAvg = after[0] == 0 ? null : afterT[0] / after[0];
      DbmRepository.TextRow text = texts.get(c.signature());
      Double bc = c.before().cost();
      Double ac = c.after().cost();
      out.add(
          new DbmFleetViews.PlanChange(
              SqlSignatures.format(c.signature()),
              text == null ? null : text.text(),
              c.after().firstSeen(),
              c.before(),
              c.after(),
              c.plans(),
              bc == null || ac == null || bc <= 0 ? null : ac / bc,
              beforeAvg,
              afterAvg,
              before[0],
              after[0],
              beforeAvg == null || afterAvg == null || beforeAvg <= 0 ? null : afterAvg / beforeAvg,
              w,
              events.get(c.signature())));
    }
    return out;
  }

  /** The newest plan cost change event of each signature in the range. */
  private Map<Long, String> planEvents(long entity, Instant from, Instant to, List<Long> sigs) {
    Map<Long, String> out = new HashMap<>();
    DbmRepository r = dbm.getIfAvailable();
    if (r == null) {
      return out;
    }
    Set<Long> wanted = new HashSet<>(sigs);
    for (DbmRepository.EventRow e : r.events(List.of(entity), "plan_cost_change", from, to, 500)) {
      Long sig = e.querySignature();
      if (sig != null && wanted.contains(sig)) {
        out.putIfAbsent(sig, Long.toString(e.id()));
      }
    }
    return out;
  }

  // --- helpers -------------------------------------------------------------------------------

  /** Parses the bucket thresholds of the live screen (three ascending positive milliseconds). */
  public List<Integer> bucketThresholds(@Nullable String value) {
    if (value == null || value.isBlank()) {
      return thresholds.values();
    }
    String[] parts = value.split(",", -1);
    List<Integer> out = new ArrayList<>();
    try {
      for (String p : parts) {
        out.add(Integer.parseInt(p.strip()));
      }
    } catch (NumberFormatException e) {
      throw invalidThresholds();
    }
    if (out.size() != 3) {
      throw invalidThresholds();
    }
    int previous = 0;
    for (int v : out) {
      if (v <= previous || v > 86_400_000) {
        throw invalidThresholds();
      }
      previous = v;
    }
    return List.copyOf(out);
  }

  private static ApiException invalidThresholds() {
    return new ApiException(
            ErrorCode.INVALID_REQUEST, "thresholds are three ascending positive milliseconds")
        .detail("thresholds", "invalid");
  }

  /** A query signature parameter. */
  static long signature(String field, String value) {
    try {
      return SqlSignatures.parse(value.strip());
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "invalid");
    }
  }

  private static @Nullable Double seconds(long ms) {
    return ms <= 0 ? null : ms / 1000.0;
  }

  private static @Nullable Double finite(double v) {
    return Double.isFinite(v) ? v : null;
  }

  private static @Nullable String blankToNull(@Nullable String v) {
    return v == null || v.isEmpty() ? null : v;
  }

  private static List<@Nullable Double> nulls(int n) {
    List<@Nullable Double> out = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      out.add(null);
    }
    return out;
  }
}
