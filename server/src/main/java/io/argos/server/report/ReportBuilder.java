/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.report;

import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.dashboard.TxSeries;
import io.argos.server.api.dashboard.Values;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.events.Outages;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.QuerySources;
import io.argos.server.api.query.SourcePlan;
import io.argos.server.api.query.SourceSelector;
import io.argos.server.api.query.UntrustedStrings;
import io.argos.server.api.stats.ErrorIssueRules;
import io.argos.server.api.stats.ErrorStatsService;
import io.argos.server.api.stats.ExternalStatsService;
import io.argos.server.api.stats.ServiceStatsService;
import io.argos.server.api.stats.SqlStatsService;
import io.argos.server.api.stats.StatsSupport;
import io.argos.server.api.stats.StatsViews;
import io.argos.server.report.ReportPeriods.Period;
import io.argos.server.storage.postgres.catalog.CatalogRepository;
import io.argos.server.storage.postgres.catalog.CatalogRepository.AppRecord;
import io.argos.server.storage.postgres.report.ReportRepository;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Builds the snapshot of a report (ADR-0010 C-275 (2)) from the rollups and query services the
 * screens use, without new heavy queries and within the query limits:
 *
 * <ul>
 *   <li>transactions of one application: {@link TxSeries} ({@code app_stat_1m} with the raw live
 *       tail, percentiles from the DD states) for the period, on the fine grid of {@link
 *       ReportPeriods#fineStep} (summed into local hours or days), and for the previous period. The
 *       plans use the minute-level family ({@link QuerySources#transactionsMinuteOnly()}), so the
 *       period edges are exact at every UTC offset (C-275 (1): no hour rollup across a local
 *       midnight of a half-hour zone);
 *   <li>Apdex and the top services: the service list ({@link ServiceStatsService}, sorted by total
 *       time, up to 500 services; the Apdex is the request-weighted mean of the services, each with
 *       its own T, D-17); a service needs {@value #MIN_SERVICE_REQUESTS} requests to be listed;
 *   <li>top SQL, error groups (new and regressed flagged) and outgoing call hosts: the statistics
 *       list services with their usual plans;
 *   <li>every application ({@code app_id} null): the overview templates ({@code overview/apps_*}:
 *       one statement per period for at most {@value #MAX_APPS} applications); no percentile or
 *       Apdex over applications (they do not merge), one row per application instead;
 *   <li>collection outages from the state events ({@link Outages}, D-18), alerts and deploys from
 *       PostgreSQL ({@link ReportRepository}).
 * </ul>
 *
 * Figures count the {@code HTTP} transactions (the dashboard's default kind, D-20).
 */
@Component
public class ReportBuilder {

  /** Requests a service needs in the period to be in the top list. */
  public static final int MIN_SERVICE_REQUESTS = 30;

  /** Applications of an all-applications report. */
  public static final int MAX_APPS = 500;

  /** Deploy markers of a report. */
  public static final int MAX_DEPLOYS = 50;

  /** Bytes of a collected name in a snapshot. */
  static final int NAME_MAX_BYTES = 512;

  /** Bytes of a normalized SQL statement in a snapshot. */
  static final int SQL_MAX_BYTES = 2_048;

  /** Bytes of an error message pattern in a snapshot. */
  static final int MESSAGE_MAX_BYTES = 1_024;

  /** Rows of the all-applications trend template ({@code overview/apps_series.outer}). */
  static final int APPS_SERIES_LIMIT = 100_000;

  private static final QueryLimits.TxKind KIND = QueryLimits.TxKind.HTTP;
  private static final String APPS_FRAGMENTS = "overview/apps";

  private final TimeQueries queries;
  private final TxSeries tx;
  private final CatalogRepository catalog;
  private final ServiceStatsService services;
  private final SqlStatsService sql;
  private final ErrorStatsService errors;
  private final ExternalStatsService external;
  private final ReportRepository repository;
  private final ObjectProvider<NetworkReportSection> network;
  private final Clock clock;

  public ReportBuilder(
      TimeQueries queries,
      TxSeries tx,
      CatalogRepository catalog,
      ServiceStatsService services,
      SqlStatsService sql,
      ErrorStatsService errors,
      ExternalStatsService external,
      ReportRepository repository,
      ObjectProvider<NetworkReportSection> network,
      Clock clock) {
    this.queries = queries;
    this.tx = tx;
    this.catalog = catalog;
    this.services = services;
    this.sql = sql;
    this.errors = errors;
    this.external = external;
    this.repository = repository;
    this.network = network;
    this.clock = clock;
  }

  /**
   * What to build.
   *
   * @param kind daily or weekly
   * @param app the application, or null for every application
   * @param env the environment filter of every application, or null (ignored with an application)
   * @param period the period
   * @param zone the display time zone the period was cut in
   */
  public record Request(
      ReportKind kind, @Nullable AppRecord app, @Nullable String env, Period period, ZoneId zone) {

    public Request {
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(period, "period");
      Objects.requireNonNull(zone, "zone");
    }
  }

  /** Builds the snapshot. */
  public ReportBody build(Request r) {
    if (r.app() != null) {
      return buildApp(r, r.app());
    }
    ReportBody body = buildAll(r);
    NetworkReportSection section = network.getIfAvailable();
    return section == null ? body : body.withNetwork(section.build(r.period()));
  }

  // --- one application -------------------------------------------------------------------------

  private ReportBody buildApp(Request r, AppRecord app) {
    int appId = app.id();
    Period p = r.period();
    Period prev = p.previous();
    QuerySources sources = queries.sources();
    SourceSelector.Family family = sources.transactionsMinuteOnly();
    List<Instant> edges = ReportPeriods.bucketEdges(r.kind(), p, r.zone());
    Optional<Duration> fine = ReportPeriods.fineStep(edges);
    SourcePlan current = plan(sources, p, fine.orElse(null), family);
    boolean trendAvailable = fine.isPresent() && current.step().equals(fine.get());
    SourcePlan before = plan(sources, prev, null, family);

    TxSeries.Result now = tx.read(appId, KIND, List.of(), current);
    TxSeries.Aggregate total = now.total();
    TxSeries.Aggregate basis = tx.read(appId, KIND, List.of(), before).total();
    ReportBody.Trend trend = trend(r.kind(), edges, current, now.buckets(), trendAvailable);

    ServiceStatsService.ListAnswer serviceList = serviceList(appId, p);
    ServiceStatsService.ListAnswer previousServices = serviceList(appId, prev);
    List<ReportBody.ServiceRow> topServices = new ArrayList<>();
    for (StatsViews.ServiceRow s : serviceList.rows()) {
      if (topServices.size() == ReportBody.TOP) {
        break;
      }
      if (s.count() >= MIN_SERVICE_REQUESTS) {
        topServices.add(
            new ReportBody.ServiceRow(
                s.serviceId(),
                name(s.service()),
                s.count(),
                s.errors(),
                s.errorRate(),
                s.sumMs(),
                s.avgMs(),
                s.p95Ms(),
                s.apdex()));
      }
    }

    double currentOutages = outageMinutes(appId, p);
    double previousOutages = outageMinutes(appId, prev);
    ReportRepository.Scope scope = new ReportRepository.Scope(appId, null);
    boolean exceeded =
        current.retentionExceeded()
            || before.retentionExceeded()
            || serviceList.plan().retentionExceeded();

    ReportBody.Kpis kpis =
        new ReportBody.Kpis(
            new ReportBody.Count(total.count(), basis.count()),
            new ReportBody.Count(total.errors(), basis.errors()),
            new ReportBody.Value(total.errorRate(), basis.errorRate()),
            new ReportBody.Value(total.p95(), basis.p95()),
            new ReportBody.Value(apdex(serviceList.rows()), apdex(previousServices.rows())),
            new ReportBody.Value(currentOutages, previousOutages));
    return new ReportBody(
        ReportBody.SCHEMA_VERSION,
        r.kind().wire(),
        new ReportBody.Scope(appId, name(app.name()), name(app.env())),
        period(p, r.zone()),
        period(prev, r.zone()),
        KIND.name(),
        kpis,
        trend,
        List.of(),
        topServices,
        topSql(appId, p),
        topErrors(appId, p),
        topHosts(appId, p),
        alerts(scope, p),
        deploys(scope, p),
        new ReportBody.Notes(
            exceeded,
            false,
            serviceList.truncated() || previousServices.truncated(),
            !trendAvailable));
  }

  private ServiceStatsService.ListAnswer serviceList(int appId, Period p) {
    return services.list(
        new ServiceStatsService.ListRequest(
            appId,
            p.from(),
            p.to(),
            KIND,
            new StatsSupport.Sort("sum_ms", "sum_ms", 1),
            StatsSupport.MAX_ROWS,
            false,
            false,
            null));
  }

  /** The request-weighted Apdex of services (each with its own T); null without any. */
  static @Nullable Double apdex(List<StatsViews.ServiceRow> rows) {
    double weighted = 0;
    long count = 0;
    for (StatsViews.ServiceRow s : rows) {
      if (s.apdex() != null && s.count() > 0) {
        weighted += s.apdex() * s.count();
        count += s.count();
      }
    }
    return count == 0 ? null : Values.round(weighted / count, 4);
  }

  private List<ReportBody.SqlRow> topSql(int appId, Period p) {
    List<ReportBody.SqlRow> out = new ArrayList<>();
    for (StatsViews.SqlRow q :
        sql.list(
                appId,
                p.from(),
                p.to(),
                KIND,
                null,
                new StatsSupport.Sort("sum_ms", "sum_ms", 1),
                ReportBody.TOP,
                false,
                null)
            .rows()) {
      UntrustedStrings.Text text = UntrustedStrings.cap(q.sqlNormalized(), SQL_MAX_BYTES);
      out.add(
          new ReportBody.SqlRow(
              q.sqlId(),
              text.value(),
              q.sqlTruncated() || text.truncated(),
              q.db() == null ? null : name(q.db().target()),
              q.count(),
              q.errors(),
              q.sumMs(),
              q.avgMs(),
              q.p95Ms()));
    }
    return out;
  }

  private List<ReportBody.ErrorRow> topErrors(int appId, Period p) {
    List<ReportBody.ErrorRow> out = new ArrayList<>();
    for (StatsViews.ErrorGroupRow g :
        errors
            .list(
                appId,
                p.from(),
                p.to(),
                KIND,
                false,
                ErrorIssueRules.parseFilter(null),
                new StatsSupport.Sort("count", "sort_count", 1),
                ReportBody.TOP,
                false,
                null)
            .rows()) {
      out.add(
          new ReportBody.ErrorRow(
              g.groupId(),
              name(g.errorClass()),
              UntrustedStrings.cap(g.messagePattern(), MESSAGE_MAX_BYTES).value(),
              g.count(),
              g.isNew(),
              g.regressed(),
              g.firstSeenEver(),
              g.lastSeen()));
    }
    return out;
  }

  /** Hosts with errors first (most errors, then most time), then the hosts with the most time. */
  private List<ReportBody.HostRow> topHosts(int appId, Period p) {
    List<StatsViews.ExternalRow> byErrors =
        external
            .list(
                appId,
                p.from(),
                p.to(),
                KIND,
                new StatsSupport.Sort("errors", "err", 1),
                ReportBody.TOP,
                false,
                null)
            .rows();
    List<StatsViews.ExternalRow> byTime =
        external
            .list(
                appId,
                p.from(),
                p.to(),
                KIND,
                new StatsSupport.Sort("sum_ms", "sum_ms", 1),
                ReportBody.TOP,
                false,
                null)
            .rows();
    List<StatsViews.ExternalRow> failing = new ArrayList<>();
    for (StatsViews.ExternalRow h : byErrors) {
      if (h.errors() > 0) {
        failing.add(h);
      }
    }
    failing.sort(
        Comparator.comparingLong(StatsViews.ExternalRow::errors)
            .thenComparingLong(StatsViews.ExternalRow::sumMs)
            .reversed());
    Set<String> seen = new HashSet<>();
    List<ReportBody.HostRow> out = new ArrayList<>();
    for (List<StatsViews.ExternalRow> list : List.of(failing, byTime)) {
      for (StatsViews.ExternalRow h : list) {
        if (out.size() == ReportBody.TOP) {
          return out;
        }
        if (seen.add(h.hostId() + "/" + Objects.requireNonNullElse(h.pathPattern(), ""))) {
          out.add(
              new ReportBody.HostRow(
                  h.hostId(),
                  name(h.host()),
                  h.count(),
                  h.errors(),
                  h.timeouts(),
                  h.connectFailures(),
                  h.sumMs(),
                  h.avgMs(),
                  h.p95Ms()));
        }
      }
    }
    return out;
  }

  // --- every application -----------------------------------------------------------------------

  private ReportBody buildAll(Request r) {
    Period p = r.period();
    Period prev = p.previous();
    String env = r.env();
    List<AppRecord> apps =
        catalog.apps(new CatalogRepository.AppFilter(env, null, null), MAX_APPS + 1);
    boolean appsTruncated = apps.size() > MAX_APPS;
    if (appsTruncated) {
      apps = apps.subList(0, MAX_APPS);
    }
    QuerySources sources = queries.sources();
    SourceSelector.Family family = sources.transactionsMinuteOnly();
    List<Instant> edges = ReportPeriods.bucketEdges(r.kind(), p, r.zone());
    Optional<Duration> fine = ReportPeriods.fineStep(edges);
    SourcePlan current = plan(sources, p, fine.orElse(null), family);
    SourcePlan totals = plan(sources, p, null, family);
    SourcePlan before = plan(sources, prev, null, family);

    Map<Integer, QueryRow> now = new HashMap<>();
    Map<Integer, QueryRow> then = new HashMap<>();
    long[] counts = new long[edges.size() - 1];
    long[] errorCounts = new long[edges.size() - 1];
    boolean trendAvailable = fine.isPresent() && current.step().equals(fine.get());
    if (!apps.isEmpty()) {
      QueryParams params =
          QueryParams.create().int64Array("apps", apps.stream().mapToLong(AppRecord::id).toArray());
      TimeQueries.kinds(params, KIND);
      for (QueryRow row :
          queries.run("overview/apps_totals.outer", APPS_FRAGMENTS, totals, params)) {
        now.put((int) row.getLong("a"), row);
      }
      for (QueryRow row :
          queries.run("overview/apps_totals.outer", APPS_FRAGMENTS, before, params)) {
        then.put((int) row.getLong("a"), row);
      }
      if (trendAvailable) {
        int rows = 0;
        for (QueryRow row :
            queries.run("overview/apps_series.outer", APPS_FRAGMENTS, current, params)) {
          rows++;
          int i = ReportPeriods.bucketOf(edges, row.getInstant("b"));
          if (i >= 0) {
            counts[i] += row.getLong("cnt");
            errorCounts[i] += row.getLong("err");
          }
        }
        trendAvailable = rows < APPS_SERIES_LIMIT;
      }
    }
    List<ReportBody.Bucket> buckets = new ArrayList<>();
    if (trendAvailable) {
      for (int i = 0; i + 1 < edges.size(); i++) {
        buckets.add(
            new ReportBody.Bucket(
                edges.get(i),
                edges.get(i + 1),
                counts[i],
                errorCounts[i],
                Values.ratio(errorCounts[i], counts[i], 6),
                null));
      }
    }

    ReportRepository.Scope scope = new ReportRepository.Scope(null, env);
    Map<Integer, Long> firings = repository.firingsByApp(scope, p.from(), p.to());
    List<ReportBody.AppRow> rows = new ArrayList<>(apps.size());
    long requests = 0;
    long failed = 0;
    long previousRequests = 0;
    long previousFailed = 0;
    double outageMinutes = 0;
    double previousOutageMinutes = 0;
    Set<String> serverOutages = new LinkedHashSet<>();
    Set<String> previousServerOutages = new LinkedHashSet<>();
    for (AppRecord app : apps) {
      QueryRow c = now.get(app.id());
      QueryRow b = then.get(app.id());
      long count = c == null ? 0 : c.getLong("cnt");
      long err = c == null ? 0 : c.getLong("err");
      long prevCount = b == null ? 0 : b.getLong("cnt");
      long prevErr = b == null ? 0 : b.getLong("err");
      requests += count;
      failed += err;
      previousRequests += prevCount;
      previousFailed += prevErr;
      List<Outages.Outage> outages = outages(app.id(), prev.from(), p.to());
      double appMinutes = instanceMinutes(outages, p, serverOutages);
      outageMinutes += appMinutes;
      previousOutageMinutes += instanceMinutes(outages, prev, previousServerOutages);
      rows.add(
          new ReportBody.AppRow(
              app.id(),
              Objects.requireNonNullElse(name(app.name()), ""),
              Objects.requireNonNullElse(name(app.env()), ""),
              new ReportBody.Count(count, prevCount),
              err,
              new ReportBody.Value(
                  Values.ratio(err, count, 6), Values.ratio(prevErr, prevCount, 6)),
              new ReportBody.Value(
                  c == null || count == 0 ? null : Values.quantile(c, "q", 1),
                  b == null || prevCount == 0 ? null : Values.quantile(b, "q", 1)),
              round1(appMinutes),
              firings.getOrDefault(app.id(), 0L)));
    }
    outageMinutes += minutesOf(serverOutages);
    previousOutageMinutes += minutesOf(previousServerOutages);
    rows.sort(
        Comparator.comparingLong((ReportBody.AppRow a) -> a.requests().current())
            .reversed()
            .thenComparing(ReportBody.AppRow::appName)
            .thenComparingInt(ReportBody.AppRow::appId));

    ReportBody.Kpis kpis =
        new ReportBody.Kpis(
            new ReportBody.Count(requests, previousRequests),
            new ReportBody.Count(failed, previousFailed),
            new ReportBody.Value(
                Values.ratio(failed, requests, 6),
                Values.ratio(previousFailed, previousRequests, 6)),
            new ReportBody.Value(null, null),
            new ReportBody.Value(null, null),
            new ReportBody.Value(round1(outageMinutes), round1(previousOutageMinutes)));
    return new ReportBody(
        ReportBody.SCHEMA_VERSION,
        r.kind().wire(),
        new ReportBody.Scope(null, null, name(env)),
        period(p, r.zone()),
        period(prev, r.zone()),
        KIND.name(),
        kpis,
        new ReportBody.Trend(r.kind() == ReportKind.DAILY ? "1h" : "1d", buckets),
        rows,
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        alerts(scope, p),
        deploys(scope, p),
        new ReportBody.Notes(
            totals.retentionExceeded() || before.retentionExceeded(),
            appsTruncated,
            false,
            !trendAvailable));
  }

  // --- shared parts ----------------------------------------------------------------------------

  /**
   * The plan of a period on the minute-level family with {@code step} (null: automatic); when the
   * planner refuses the step, the automatic one (the trend is then left out).
   */
  private static SourcePlan plan(
      QuerySources sources, Period p, @Nullable Duration step, SourceSelector.Family family) {
    if (step != null) {
      try {
        return sources.plan(
            p.from(),
            p.to(),
            TimeQueries.stepText(step),
            QueryLimits.SERIES_RANGE_MAX,
            family,
            null);
      } catch (ApiException e) {
        // the trend is left out below (its step differs from the fine step)
      }
    }
    return sources.plan(p.from(), p.to(), null, QueryLimits.SERIES_RANGE_MAX, family, null);
  }

  /** Sums the fine buckets of {@code plan} into the report buckets of {@code edges}. */
  static ReportBody.Trend trend(
      ReportKind kind,
      List<Instant> edges,
      SourcePlan plan,
      Map<Integer, TxSeries.Aggregate> fine,
      boolean available) {
    String bucket = kind == ReportKind.DAILY ? "1h" : "1d";
    if (!available) {
      return new ReportBody.Trend(bucket, List.of());
    }
    int n = edges.size() - 1;
    long[] count = new long[n];
    long[] errors = new long[n];
    long[] sum = new long[n];
    for (Map.Entry<Integer, TxSeries.Aggregate> e : fine.entrySet()) {
      Instant start = plan.firstBucket().plus(plan.step().multipliedBy(e.getKey()));
      int i = ReportPeriods.bucketOf(edges, start);
      if (i >= 0) {
        count[i] += e.getValue().count();
        errors[i] += e.getValue().errors();
        sum[i] += e.getValue().sumMs();
      }
    }
    List<ReportBody.Bucket> out = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      out.add(
          new ReportBody.Bucket(
              edges.get(i),
              edges.get(i + 1),
              count[i],
              errors[i],
              Values.ratio(errors[i], count[i], 6),
              Values.ratio(sum[i], count[i], 3)));
    }
    return new ReportBody.Trend(bucket, out);
  }

  private ReportBody.Alerts alerts(ReportRepository.Scope scope, Period p) {
    ReportRepository.AlertCounts counts = repository.alertCounts(scope, p.from(), p.to());
    ReportRepository.AlertCounts previous =
        repository.alertCounts(scope, p.previous().from(), p.from());
    List<ReportBody.AlertRule> rules = new ArrayList<>();
    for (ReportRepository.RuleCount rule : repository.topRules(scope, p.from(), p.to())) {
      rules.add(
          new ReportBody.AlertRule(
              rule.ruleId().toString(),
              Objects.requireNonNullElse(name(rule.name()), ""),
              rule.firings()));
    }
    return new ReportBody.Alerts(
        counts.critical(),
        counts.warn(),
        previous.critical() + previous.warn(),
        rules,
        Values.round(counts.avgTimeToAckS(), 1),
        Values.round(counts.avgTimeToResolveS(), 1),
        repository.openAlerts(scope, p.to()));
  }

  private List<ReportBody.Deploy> deploys(ReportRepository.Scope scope, Period p) {
    List<ReportBody.Deploy> out = new ArrayList<>();
    for (ReportRepository.DeployRow d : repository.deploys(scope, p.from(), p.to(), MAX_DEPLOYS)) {
      out.add(
          new ReportBody.Deploy(
              d.ts(),
              d.appId(),
              Objects.requireNonNullElse(name(d.appName()), ""),
              name(d.version()),
              name(d.title())));
    }
    return out;
  }

  /** The collection outage minutes of one application (instances' and the server's). */
  private double outageMinutes(int appId, Period p) {
    Set<String> server = new LinkedHashSet<>();
    double minutes = instanceMinutes(outages(appId, p.from(), p.to()), p, server);
    return round1(minutes + minutesOf(server));
  }

  private List<Outages.Outage> outages(int appId, Instant from, Instant to) {
    return Outages.derive(
        catalog.stateEvents(appId, from, to, 20_000), from, to, Set.of(), clock.instant());
  }

  /**
   * The instance outage minutes of {@code outages} clipped to {@code p}; server outages (no
   * instance) go to {@code server} as {@code from/to} keys, so that each counts once.
   */
  private static double instanceMinutes(
      List<Outages.Outage> outages, Period p, Set<String> server) {
    double ms = 0;
    for (Outages.Outage o : outages) {
      Instant end = o.to() == null ? p.to() : o.to();
      Instant a = o.from().isBefore(p.from()) ? p.from() : o.from();
      Instant b = end.isAfter(p.to()) ? p.to() : end;
      if (!a.isBefore(b)) {
        continue;
      }
      if (o.instanceId() == null) {
        server.add(a.toEpochMilli() + "/" + b.toEpochMilli());
      } else {
        ms += Duration.between(a, b).toMillis();
      }
    }
    return ms / 60_000.0;
  }

  private static double minutesOf(Set<String> spans) {
    double ms = 0;
    for (String span : spans) {
      int slash = span.indexOf('/');
      ms += Long.parseLong(span.substring(slash + 1)) - Long.parseLong(span.substring(0, slash));
    }
    return ms / 60_000.0;
  }

  private static double round1(double value) {
    return Math.round(value * 10) / 10.0;
  }

  private static ReportBody.Period period(Period p, ZoneId zone) {
    return new ReportBody.Period(
        p.from(),
        p.to(),
        zone.getId(),
        ReportPeriods.firstDay(p, zone).toString(),
        ReportPeriods.lastDay(p, zone).toString());
  }

  /** A collected name for a snapshot: control characters replaced, at most 512 bytes. */
  private static @Nullable String name(@Nullable String value) {
    return UntrustedStrings.cap(value, NAME_MAX_BYTES).value();
  }
}
