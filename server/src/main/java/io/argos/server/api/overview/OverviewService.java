/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.overview;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.argos.server.alert.AlertStatusService;
import io.argos.server.alert.engine.ActiveAlert;
import io.argos.server.api.alerts.AlertViews;
import io.argos.server.api.apps.InstanceStates;
import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.dashboard.Values;
import io.argos.server.api.health.HealthService;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.auth.VisibleApps;
import io.argos.server.storage.postgres.catalog.CatalogRepository;
import io.argos.server.storage.postgres.catalog.CatalogRepository.AppRecord;
import io.argos.server.storage.postgres.catalog.CatalogRepository.DeployRecord;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import io.argos.server.storage.query.TableLevel;
import io.argos.server.storage.query.TimeSegment;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.stereotype.Service;

/**
 * The overview (14 §4.2, 13 §6.2, F-U17): every application with its instance counts and state, the
 * TPS, p95 and error rate of the last 5 minutes and the last hour per minute ({@code app_stat_1m}
 * with the raw live tail of 14 §3), live values from the session registry, the last deploy marker
 * and the server summary.
 *
 * <p>The state of an application is the worst state of its instances that are not archived and its
 * up count those in {@code UP} or {@code WARN} ({@link InstanceStates#summarize}: the instance
 * state machine of 12 §4.2, ADR-0010 C-216 (3)); the instance ids of every listed application are
 * read in one query.
 *
 * <p>The result is kept for {@value #CACHE_SECONDS} s per filter (14 §4.2 "5초 캐시"): the overview
 * reads every application at once and a wall of screens refreshes it every few seconds. The
 * response itself stays {@code Cache-Control: no-store} (SEC-45). A user of the {@code listed}
 * application scope (ADR-0010 C-276) gets the applications it sees, cached under its visible set:
 * the rows, {@code alerts_firing_total} and the firing alerts count those applications only, and
 * server self alerts are for the {@code all} scope.
 *
 * <p>Firing alerts come from the alert engine's active alerts (FIRING and ACKED; WO-25, ADR-0010
 * C-212 (2)): {@code firing} per application by severity, {@code alerts_firing_total} the rows of
 * {@link #alerts} with the same {@code env} (server self alerts included).
 */
@Service
public class OverviewService {

  /** Most applications (14 §4.2). */
  public static final int MAX_APPS = 500;

  /** Cache time of a result (14 §4.2). */
  public static final int CACHE_SECONDS = 5;

  /** Sparkline minutes (14 §4.2: 1 hour, 60 points). */
  static final int SPARKLINE_POINTS = 60;

  /** The window of the tiles. */
  static final Duration TILE_WINDOW = Duration.ofMinutes(5);

  private static final String FRAGMENTS = "overview/apps";

  private final TimeQueries queries;
  private final CatalogRepository catalog;
  private final InstanceStates states;
  private final HealthService health;
  private final AlertStatusService alerts;
  private final Cache<Key, Result> cache =
      Caffeine.newBuilder()
          .expireAfterWrite(Duration.ofSeconds(CACHE_SECONDS))
          .maximumSize(256)
          .build();

  public OverviewService(
      TimeQueries queries,
      CatalogRepository catalog,
      InstanceStates states,
      HealthService health,
      AlertStatusService alerts) {
    this.queries = queries;
    this.catalog = catalog;
    this.states = states;
    this.health = health;
    this.alerts = alerts;
  }

  /** Most rows of {@link #alerts} (14 §4.2). */
  public static final int MAX_ALERTS = 1_000;

  /**
   * The active alerts of every application.
   *
   * @param rows the alerts, newest first, at most {@value #MAX_ALERTS}
   * @param truncated whether there were more
   */
  public record Alerts(List<AlertViews.AlertEventItem> rows, boolean truncated) {}

  /**
   * The active (FIRING and ACKED) alerts of every application and of the server, newest first.
   *
   * @param env only this environment's application alerts (server self alerts always), or null
   * @param severity {@code warn} or {@code critical}, or null
   * @param state {@code FIRING} or {@code ACKED}, or null
   */
  public Alerts alerts(String env, String severity, String state) {
    return alerts(env, severity, state, VisibleApps.ALL);
  }

  /** The active alerts that {@code visible} contains (a server self alert needs every one). */
  public Alerts alerts(String env, String severity, String state, VisibleApps visible) {
    return alerts(env, severity, state, visible, a -> Set.of());
  }

  /**
   * The active alerts that {@code visible} contains, plus those of no application whose event
   * {@code teamEvents} keeps (ADR-0011 C-339 (8): the alerts of an incident of the user's team).
   *
   * @param teamEvents given the event ids of the active alerts of no application, the ones to show;
   *     asked only when {@code visible} is not every application
   */
  public Alerts alerts(
      String env,
      String severity,
      String state,
      VisibleApps visible,
      Function<List<UUID>, Set<UUID>> teamEvents) {
    Instant now = alerts.now();
    List<ActiveAlert> active = alerts.active();
    Set<UUID> extra = Set.of();
    if (!visible.all()) {
      List<UUID> appless = new ArrayList<>();
      for (ActiveAlert a : active) {
        if (a.appId() == null && a.eventId() != null) {
          appless.add(a.eventId());
        }
      }
      extra = appless.isEmpty() ? Set.of() : teamEvents.apply(appless);
    }
    List<AlertViews.AlertEventItem> out = new ArrayList<>();
    boolean truncated = false;
    for (ActiveAlert a : active) {
      boolean shown =
          visible.containsOrAll(a.appId()) || (a.appId() == null && extra.contains(a.eventId()));
      if (!shown
          || !inEnv(a, env)
          || (severity != null && !severity.equals(a.severity()))
          || (state != null && !state.equals(a.state()))) {
        continue;
      }
      if (out.size() == MAX_ALERTS) {
        truncated = true;
        break;
      }
      out.add(AlertViews.AlertEventItem.of(a, now == null ? queries.now() : now));
    }
    return new Alerts(Collections.unmodifiableList(out), truncated);
  }

  private static boolean inEnv(ActiveAlert a, String env) {
    return env == null || a.appId() == null || env.equals(a.env());
  }

  private record Key(String env, String group, QueryLimits.TxKind kind, VisibleApps visible) {}

  /**
   * An overview.
   *
   * @param overview the data
   * @param truncated whether there were more than {@value #MAX_APPS} applications
   */
  public record Result(OverviewViews.Overview overview, boolean truncated) {}

  /** The overview of the applications matching the filters (cached for 5 s). */
  public Result overview(String env, String group, QueryLimits.TxKind kind) {
    return overview(env, group, kind, VisibleApps.ALL);
  }

  /**
   * The overview of the applications matching the filters that {@code visible} contains (cached for
   * 5 s per filter and visible set, ADR-0010 C-276).
   */
  public Result overview(String env, String group, QueryLimits.TxKind kind, VisibleApps visible) {
    Key key = new Key(env, group, kind, visible);
    Result cached = cache.getIfPresent(key);
    if (cached != null) {
      return cached;
    }
    Result r = compute(env, group, kind, visible);
    cache.put(key, r);
    return r;
  }

  private Result compute(String env, String group, QueryLimits.TxKind kind, VisibleApps visible) {
    CatalogRepository.AppFilter filter = new CatalogRepository.AppFilter(env, group, null);
    List<AppRecord> apps =
        catalog.apps(visible.all() ? filter : filter.only(visible.ids()), MAX_APPS + 1);
    boolean truncated = apps.size() > MAX_APPS;
    if (truncated) {
      apps = apps.subList(0, MAX_APPS);
    }
    Instant now = queries.now();
    Instant minute = now.truncatedTo(ChronoUnit.MINUTES);
    Instant first = minute.minus(Duration.ofMinutes(SPARKLINE_POINTS - 1));
    Instant tail = minute.minus(Duration.ofMinutes(2));
    Instant tileFrom = minute.minus(TILE_WINDOW);
    List<Integer> ids = apps.stream().map(AppRecord::id).toList();

    Map<Integer, Map<Instant, QueryRow>> minutes = new HashMap<>();
    Map<Integer, QueryRow> tiles = new HashMap<>();
    if (!ids.isEmpty()) {
      QueryParams params =
          QueryParams.create()
              .int64Array("apps", ids.stream().mapToLong(Integer::longValue).toArray());
      TimeQueries.kinds(params, kind);
      for (QueryRow r :
          queries.run(
              "overview/apps_series.outer", FRAGMENTS, segments(first, tail, now), 60, params)) {
        minutes
            .computeIfAbsent((int) r.getLong("a"), a -> new HashMap<>())
            .put(r.getInstant("b"), r);
      }
      for (QueryRow r :
          queries.run(
              "overview/apps_totals.outer", FRAGMENTS, segments(tileFrom, tail, now), 60, params)) {
        tiles.put((int) r.getLong("a"), r);
      }
    }
    Map<Integer, DeployRecord> deploys = catalog.lastDeploys(ids);
    Map<Integer, List<Integer>> instanceIds =
        catalog.instanceIdsByApp(ids, InstanceStates.SUMMARY_INSTANCES_MAX);
    double tileSeconds = Math.max(1, Duration.between(tileFrom, now).toMillis() / 1000.0);
    List<ActiveAlert> active = alerts.active();
    Map<Integer, AlertStatusService.FiringCounts> firing = AlertStatusService.countByApp(active);
    long firingTotal =
        active.stream().filter(a -> visible.containsOrAll(a.appId()) && inEnv(a, env)).count();
    List<OverviewViews.App> out = new ArrayList<>(apps.size());
    for (AppRecord a : apps) {
      InstanceStates.Summary summary =
          states.summarize(instanceIds.getOrDefault(a.id(), List.of()));
      InstanceStates.Live live = states.live(a.id(), Set.of(), now);
      QueryRow t = tiles.get(a.id());
      long count = t == null ? 0 : t.getLong("cnt");
      long errors = t == null ? 0 : t.getLong("err");
      DeployRecord d = deploys.get(a.id());
      out.add(
          new OverviewViews.App(
              a.id(),
              a.name(),
              a.env(),
              a.group(),
              summary.status(),
              new OverviewViews.Instances(summary.up(), a.instancesTotal()),
              Values.tps(count, tileSeconds),
              t == null || count == 0 ? null : Values.quantile(t, "q", 1),
              Values.ratio(errors, count, 6),
              live.active(),
              live.batchRunning(),
              firingCounts(firing.get(a.id())),
              d == null ? null : new OverviewViews.Deploy(d.ts(), d.version()),
              sparkline(first, now, minutes.getOrDefault(a.id(), Map.of()))));
    }
    return new Result(
        new OverviewViews.Overview(Collections.unmodifiableList(out), firingTotal, health.server()),
        truncated);
  }

  private static AlertViews.FiringCounts firingCounts(AlertStatusService.FiringCounts c) {
    return c == null
        ? new AlertViews.FiringCounts(0, 0)
        : new AlertViews.FiringCounts(c.critical(), c.warn());
  }

  /** Minute rollups up to the live tail, raw rows after it (14 §3). */
  static List<TimeSegment> segments(Instant from, Instant tail, Instant now) {
    List<TimeSegment> out = new ArrayList<>(2);
    if (tail.isAfter(from)) {
      out.add(new TimeSegment(TableLevel.MINUTE, from, tail));
      out.add(new TimeSegment(TableLevel.RAW, tail, now));
    } else {
      out.add(new TimeSegment(TableLevel.RAW, from, now));
    }
    return out;
  }

  private static OverviewViews.Sparkline sparkline(
      Instant first, Instant now, Map<Instant, QueryRow> rows) {
    List<Instant> ts = new ArrayList<>(SPARKLINE_POINTS);
    List<Double> tps = new ArrayList<>(SPARKLINE_POINTS);
    List<Double> p95 = new ArrayList<>(SPARKLINE_POINTS);
    List<Double> err = new ArrayList<>(SPARKLINE_POINTS);
    for (int i = 0; i < SPARKLINE_POINTS; i++) {
      Instant m = first.plus(Duration.ofMinutes(i));
      ts.add(m);
      QueryRow r = rows.get(m);
      long count = r == null ? 0 : r.getLong("cnt");
      double seconds = Math.min(60.0, Duration.between(m, now).toMillis() / 1000.0);
      tps.add(seconds <= 0 ? null : Values.tps(count, seconds));
      p95.add(r == null || count == 0 ? null : Values.quantile(r, "q", 1));
      err.add(r == null ? null : Values.ratio(r.getLong("err"), count, 6));
    }
    return new OverviewViews.Sparkline(ts, tps, p95, err);
  }
}
