/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.query.QuerySources;
import io.argos.server.api.query.SourcePlan;
import io.argos.server.api.query.SourceSelector;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.dbm.DbmCore;
import io.argos.server.dbm.DbmJobs;
import io.argos.server.dbm.text.PlanDocuments;
import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.integrations.embedded.IntegrationTargetService;
import io.argos.server.integrations.spi.ItemStatus;
import io.argos.server.integrations.spi.dbm.PlanFormat;
import io.argos.server.integrations.spi.dbm.QueryStatColumn;
import io.argos.server.storage.postgres.catalog.CatalogRepository;
import io.argos.server.storage.postgres.dbm.DbmRepository;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryResult;
import io.argos.server.storage.query.QueryRow;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The reads behind the Database Monitoring API (docs/14 section 4.27, docs/21 section 8, ADR-0011
 * C-306): ClickHouse through the {@code sql/dbm/*} templates (statistics through the source plan of
 * {@link QuerySources#dbm()}, activity, plans and deadlocks raw), PostgreSQL through {@link
 * DbmRepository} (texts, settings, indexes, links). Every list is bounded.
 */
@Component
public class DbmQueries {

  /** Top query rows at most. */
  public static final int MAX_QUERIES = 200;

  /** Signatures a text search or module filter selects at most. */
  static final int MAX_FILTER_SIGNATURES = 1_000;

  /** Session rows of one snapshot read at most. */
  static final int MAX_SNAPSHOT_ROWS = 1_001;

  /** How far back the latest snapshot is looked for. */
  static final Duration SNAPSHOT_LOOKBACK = Duration.ofMinutes(15);

  /** Range of the recommendations. */
  static final Duration RECOMMENDATION_RANGE = Duration.ofHours(24);

  /** Baseline of the regression recommendation. */
  static final Duration REGRESSION_BASELINE = Duration.ofDays(7);

  /** The wait groups in API order. */
  static final List<String> WAIT_GROUPS =
      List.of("cpu", "io", "lock", "commit_log", "network", "other");

  private static final QueryStatColumn[] COLUMNS = QueryStatColumn.values();

  private final TimeQueries time;
  private final ObjectProvider<DbmRepository> repository;
  private final ObjectProvider<CatalogRepository> catalog;
  private final ObjectProvider<EntityRegistry> registry;
  private final ObjectProvider<IntegrationTargetService> targets;
  private final ObjectProvider<DbmCore> core;
  private final AppAccessPolicy apps;

  public DbmQueries(
      TimeQueries time,
      ObjectProvider<DbmRepository> repository,
      ObjectProvider<CatalogRepository> catalog,
      ObjectProvider<EntityRegistry> registry,
      ObjectProvider<IntegrationTargetService> targets,
      ObjectProvider<DbmCore> core,
      AppAccessPolicy apps) {
    this.time = time;
    this.repository = repository;
    this.catalog = catalog;
    this.registry = registry;
    this.targets = targets;
    this.core = core;
    this.apps = apps;
  }

  // --- plans
  // ---------------------------------------------------------------------------------------

  /** The statistics plan of a range. */
  public SourcePlan plan(
      Instant from, Instant to, @Nullable String step, @Nullable HttpServletRequest request) {
    return time.sources()
        .plan(from, to, step, SourceSelector.SERIES_MAX, time.sources().dbm(), request);
  }

  /**
   * The plan of a range of the raw-only activity tables (15 days): the statistics plan's grid and
   * step; activity templates read the range itself.
   */
  public SourcePlan activityPlan(
      Instant from, Instant to, @Nullable String step, @Nullable HttpServletRequest request) {
    SourceSelector.Family family =
        new SourceSelector.Family(
            "dbm-activity",
            new SourceSelector.Retention(
                QuerySources.DBM_RAW, QuerySources.DBM_RAW, QuerySources.DBM_RAW),
            false);
    return time.sources().plan(from, to, step, SourceSelector.SERIES_MAX, family, request);
  }

  private DbmRepository repo() {
    DbmRepository r = repository.getIfAvailable();
    if (r == null) {
      throw new IllegalStateException("the DBM repository is not available");
    }
    return r;
  }

  // --- statistics
  // ------------------------------------------------------------------------------------

  /** One group of the statistics. */
  record Stat(
      long signature,
      String database,
      String user,
      long calls,
      double totalTimeMs,
      long rows,
      long errors,
      long present,
      Map<String, Double> columns,
      long groups) {

    @Nullable Long errorsOrNull() {
      return (present & (1L << 63)) != 0 ? errors : null;
    }

    @Nullable Double avgMs() {
      return calls == 0 ? null : totalTimeMs / calls;
    }
  }

  /** The filter of a statistics read. */
  record StatFilter(
      @Nullable Collection<Long> signatures,
      boolean byDatabase,
      boolean byUser,
      String database,
      String user,
      String sort,
      boolean descending,
      int limit) {}

  List<Stat> stat(long entity, SourcePlan plan, StatFilter f) {
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .int64("sig_all", f.signatures() == null ? 1 : 0)
            .uint64Array("sigs", f.signatures() == null ? List.of() : f.signatures())
            .int64("by_db", f.byDatabase() ? 1 : 0)
            .int64("by_user", f.byUser() ? 1 : 0)
            .string("database", f.database())
            .string("user", f.user())
            .string("sort", f.sort())
            .float64("dir", f.descending() ? 1 : -1)
            .uint32("limit", f.limit());
    List<Stat> out = new ArrayList<>();
    for (QueryRow r : time.run("dbm/stat.outer", "dbm/stat", plan, p)) {
      long present = r.getLong("pr");
      out.add(
          new Stat(
              r.getLong("s"),
              r.getString("gd"),
              r.getString("gu"),
              r.getLong("c"),
              r.getDouble("t"),
              r.getLong("r"),
              r.getLong("e"),
              present,
              columns(r, present),
              r.getLong("groups")));
    }
    return out;
  }

  /** The engine columns a row reports. */
  static Map<String, Double> columns(QueryRow r, long present) {
    Map<String, Double> out = new LinkedHashMap<>();
    List<String> names = r.columns();
    for (QueryStatColumn c : COLUMNS) {
      String name = c.name().toLowerCase(Locale.ROOT);
      if ((present >>> c.bit() & 1) != 0 && names.contains(name)) {
        Double v = r.getDoubleOrNull(name);
        out.put(name, v == null ? 0 : v);
      }
    }
    return out;
  }

  DbmViews.Totals totals(long entity, SourcePlan plan) {
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .int64("sig_all", 1)
            .uint64Array("sigs", List.of());
    QueryResult result = time.run("dbm/stat_total.outer", "dbm/stat", plan, p);
    if (result.isEmpty()) {
      return new DbmViews.Totals(0, 0, 0, null, null, null);
    }
    QueryRow r = result.single();
    long calls = r.getLong("c");
    double t = r.getDouble("t");
    long present = r.isNull("pr") ? 0 : r.getLong("pr");
    double seconds = Math.max(1, Duration.between(plan.from(), plan.to()).toSeconds());
    return new DbmViews.Totals(
        calls,
        Double.isFinite(t) ? t : 0,
        r.getLong("r"),
        (present & (1L << 63)) != 0 ? r.getLong("e") : null,
        calls == 0 ? null : t / calls,
        calls / seconds);
  }

  /**
   * The signatures a text search and a module filter select (both: the intersection), null when
   * neither is given; an empty set when nothing matches.
   */
  @Nullable Collection<Long> signatureFilter(
      long entity, @Nullable String search, @Nullable String procedure) {
    DbmRepository r = repo();
    Collection<Long> filter = null;
    if (search != null && !search.isBlank()) {
      filter = new LinkedHashSet<>(r.searchTexts(entity, search.strip(), MAX_FILTER_SIGNATURES));
    }
    if (procedure != null && !procedure.isBlank()) {
      Set<Long> p =
          new LinkedHashSet<>(
              r.procedureSignatures(entity, procedure.strip(), MAX_FILTER_SIGNATURES));
      if (filter == null) {
        filter = p;
      } else {
        filter.retainAll(p);
      }
    }
    return filter;
  }

  /**
   * {@code GET /databases/{entityId}/dbm/queries}.
   *
   * @param groupBy the grouping keys ({@code database}, {@code user}; empty: by signature only)
   */
  public Page<DbmViews.QueryRow> queries(
      long entity,
      SourcePlan plan,
      String sort,
      boolean descending,
      int limit,
      @Nullable String database,
      @Nullable String user,
      @Nullable String search,
      @Nullable String procedure,
      Set<String> groupBy) {
    DbmRepository r = repo();
    Collection<Long> filter = signatureFilter(entity, search, procedure);
    if (filter != null && filter.isEmpty()) {
      return new Page<>(List.of(), false);
    }
    List<Stat> rows =
        stat(
            entity,
            plan,
            new StatFilter(
                filter,
                groupBy.contains("database"),
                groupBy.contains("user"),
                database == null ? "" : database,
                user == null ? "" : user,
                sort,
                descending,
                limit + 1));
    Stat other = null;
    List<Stat> kept = new ArrayList<>();
    long groups = 0;
    for (Stat s : rows) {
      groups = s.groups();
      if (s.signature() == 0) {
        other = s;
      } else if (kept.size() < limit) {
        kept.add(s);
      }
    }
    if (other != null) {
      kept.add(other);
    }
    DbmViews.Totals totals = totals(entity, plan);
    Set<Long> signatures = new HashSet<>();
    for (Stat s : kept) {
      if (s.signature() != 0) {
        signatures.add(s.signature());
      }
    }
    Map<Long, DbmRepository.TextRow> texts = r.texts(entity, signatures);
    Map<Long, Integer> services = r.linkedAppsBySignature(entity, signatures);
    List<DbmViews.QueryRow> out = new ArrayList<>(kept.size());
    for (Stat s : kept) {
      out.add(row(s, texts.get(s.signature()), totals.totalTimeMs(), services, groupBy));
    }
    long regular = other == null ? groups : groups - 1;
    return new Page<>(out, regular > limit);
  }

  static DbmViews.QueryRow row(
      Stat s,
      DbmRepository.@Nullable TextRow text,
      double total,
      Map<Long, Integer> services,
      Set<String> groupBy) {
    boolean other = s.signature() == 0;
    return new DbmViews.QueryRow(
        SqlSignatures.format(s.signature()),
        text == null ? null : text.text(),
        text != null && text.truncated(),
        text == null ? null : text.command(),
        text == null ? null : text.procedure(),
        groupBy.contains("database") ? s.database() : null,
        groupBy.contains("user") ? s.user() : null,
        s.calls(),
        s.totalTimeMs(),
        s.avgMs(),
        s.rows(),
        s.errorsOrNull(),
        total > 0 ? s.totalTimeMs() / total : null,
        s.columns(),
        services.getOrDefault(s.signature(), 0),
        other);
  }

  /** A list and whether it was cut. */
  public record Page<T>(List<T> items, boolean truncated) {}

  /** {@code GET /databases/{entityId}/dbm/queries/{signature}}. */
  public DbmViews.@Nullable QueryDetail query(
      long entity, long signature, SourcePlan plan, ArgosPrincipal principal) {
    DbmRepository r = repo();
    DbmRepository.TextRow text = r.texts(entity, List.of(signature)).get(signature);
    List<Stat> totalRows =
        stat(
            entity,
            plan,
            new StatFilter(List.of(signature), false, false, "", "", "total_time_ms", true, 2));
    if (text == null && totalRows.isEmpty()) {
      return null;
    }
    DbmViews.Totals all = totals(entity, plan);
    Stat total =
        totalRows.isEmpty()
            ? new Stat(signature, "", "", 0, 0, 0, 0, 0, Map.of(), 0)
            : totalRows.get(0);
    Map<Long, Integer> services = r.linkedAppsBySignature(entity, List.of(signature));
    DbmViews.QueryRow totals = row(total, text, all.totalTimeMs(), services, Set.of());
    // Series of this query and the share of the database time.
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .int64("one", 1)
            .uint64("sig", signature)
            .uint32("max_rows", plan.buckets() + 1L);
    int n = plan.buckets();
    List<@Nullable Double> calls = nulls(n);
    List<@Nullable Double> avg = nulls(n);
    List<@Nullable Double> rows = nulls(n);
    List<@Nullable Double> spent = nulls(n);
    List<@Nullable Double> errors = nulls(n);
    List<@Nullable Double> share = nulls(n);
    Map<String, List<@Nullable Double>> columns = new LinkedHashMap<>();
    for (QueryRow row : time.run("dbm/series.outer", "dbm/series", plan, p)) {
      int i = plan.bucketIndex(row.getInstant("b"));
      if (i < 0) {
        continue;
      }
      long c = row.getLong("c");
      double t = row.getDouble("t");
      double ta = row.getDouble("ta");
      long present = row.getLong("pr");
      calls.set(i, (double) c);
      avg.set(i, c == 0 ? null : t / c);
      rows.set(i, (double) row.getLong("r"));
      spent.set(i, t);
      errors.set(i, (present & (1L << 63)) != 0 ? (double) row.getLong("e") : null);
      share.set(i, ta > 0 ? t / ta : null);
      for (Map.Entry<String, Double> e : columns(row, present).entrySet()) {
        columns.computeIfAbsent(e.getKey(), k -> nulls(n)).set(i, e.getValue());
      }
    }
    List<Stat> by =
        stat(
            entity,
            plan,
            new StatFilter(List.of(signature), true, true, "", "", "total_time_ms", true, 50));
    List<DbmViews.Breakdown> breakdown = new ArrayList<>();
    for (Stat s : by) {
      breakdown.add(
          new DbmViews.Breakdown(s.database(), s.user(), s.calls(), s.totalTimeMs(), s.avgMs()));
    }
    List<DbmViews.PlanSummary> plans = plans(entity, signature, plan.from(), plan.to());
    List<DbmViews.ServiceLink> links = new ArrayList<>();
    List<DbmRepository.LinkRow> linkRows = r.linksOf(entity, signature, 200);
    Map<Integer, String> names = appNames(linkRows.stream().map(l -> l.appId()).toList());
    for (DbmRepository.LinkRow l : linkRows) {
      if (apps.canSee(principal, l.appId())) {
        links.add(
            new DbmViews.ServiceLink(
                l.appId(), names.get(l.appId()), Long.toUnsignedString(l.sqlId())));
      }
    }
    return new DbmViews.QueryDetail(
        SqlSignatures.format(signature),
        text == null ? null : text.text(),
        text != null && text.truncated(),
        text == null ? null : text.command(),
        text == null ? null : text.procedure(),
        text == null ? null : text.firstSeen(),
        text == null ? null : text.lastSeen(),
        totals,
        plan.bucketStarts(),
        plan.stepSeconds(),
        new DbmViews.QuerySeries(calls, avg, rows, spent, errors, share, columns),
        breakdown,
        plans,
        links);
  }

  List<DbmViews.PlanSummary> plans(long entity, long signature, Instant from, Instant to) {
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .uint64("sig", signature)
            .dateTime("from", from)
            .dateTime("to", to)
            .uint32("limit", 50);
    List<QueryRow> rows = new ArrayList<>();
    for (QueryRow row : time.run("dbm/plans_of_query", p)) {
      rows.add(row);
    }
    Map<Long, String> formats = new HashMap<>();
    if (!rows.isEmpty()) {
      for (QueryRow row :
          time.run(
              "dbm/plan_formats",
              QueryParams.create()
                  .uint64("entity", entity)
                  .uint64("sig", signature)
                  .uint32("limit", 200))) {
        formats.put(row.getLong("ps"), row.getString("fmt"));
      }
    }
    double cheapest = Double.POSITIVE_INFINITY;
    for (QueryRow row : rows) {
      Double c = row.getDoubleOrNull("cost");
      if (c != null && c > 0) {
        cheapest = Math.min(cheapest, c);
      }
    }
    List<DbmViews.PlanSummary> out = new ArrayList<>();
    for (QueryRow row : rows) {
      long ps = row.getLong("ps");
      Double cost = row.getDoubleOrNull("cost");
      out.add(
          new DbmViews.PlanSummary(
              SqlSignatures.format(ps),
              formats.get(ps),
              cost,
              row.getDoubleOrNull("est_rows"),
              row.getLong("samples"),
              row.getInstant("first_seen"),
              row.getInstant("last_seen"),
              cost != null && cost > 0 && Double.isFinite(cheapest) ? cost / cheapest : null));
    }
    return out;
  }

  /** {@code GET /databases/{entityId}/dbm/plans/{planSignature}}. */
  public DbmViews.@Nullable Plan planDocument(
      long entity, long planSignature, @Nullable Long signature) {
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .uint64("ps", planSignature)
            .int64("sig_all", signature == null ? 1 : 0)
            .uint64("sig", signature == null ? 0 : signature);
    QueryResult result = time.run("dbm/plan_doc", p);
    if (result.isEmpty()) {
      return null;
    }
    QueryRow row = result.single();
    String format = row.getString("fmt");
    String doc = row.getString("doc");
    List<DbmViews.Node> nodes = new ArrayList<>();
    PlanFormat f = planFormat(format);
    if (f != null && doc != null) {
      for (PlanDocuments.PlanNode n : PlanDocuments.nodes(f, doc)) {
        nodes.add(
            new DbmViews.Node(
                n.id(),
                n.parentId(),
                n.depth(),
                n.operation(),
                n.object(),
                n.index(),
                finite(n.estimatedRows()),
                finite(n.totalCost()),
                n.detail()));
      }
    }
    return new DbmViews.Plan(
        SqlSignatures.format(planSignature),
        SqlSignatures.format(row.getLong("s")),
        format,
        doc == null ? "" : doc,
        row.getDoubleOrNull("cost"),
        row.getDoubleOrNull("est_rows"),
        row.getInstant("seen"),
        nodes);
  }

  static @Nullable PlanFormat planFormat(@Nullable String format) {
    if (format == null) {
      return null;
    }
    try {
      return PlanFormat.valueOf(format.toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  // --- activity
  // ----------------------------------------------------------------------------------------

  /** {@code GET /databases/{entityId}/dbm/queries/{signature}/samples}. */
  public List<DbmViews.Sample> samples(
      long entity, long signature, Instant from, Instant to, int limit) {
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .uint64("sig", signature)
            .dateTime("from", from)
            .dateTime("to", to)
            .uint32("limit", limit);
    List<QueryRow> rows = new ArrayList<>();
    for (QueryRow r : time.run("dbm/query_samples", p)) {
      rows.add(r);
    }
    return samples(entity, rows, null, Map.of());
  }

  List<DbmViews.Sample> samples(
      long entity,
      List<QueryRow> rows,
      @Nullable Instant at,
      Map<String, DbmViews.SessionService> services) {
    Set<Long> signatures = new HashSet<>();
    for (QueryRow r : rows) {
      long s = r.getLong("s");
      if (s != 0) {
        signatures.add(s);
      }
    }
    Map<Long, DbmRepository.TextRow> texts =
        signatures.isEmpty() ? Map.of() : repo().texts(entity, signatures);
    List<DbmViews.Sample> out = new ArrayList<>(rows.size());
    for (QueryRow r : rows) {
      long s = r.getLong("s");
      DbmRepository.TextRow text = texts.get(s);
      String application = r.getString("application");
      out.add(
          new DbmViews.Sample(
              at != null ? at : r.getInstant("ts"),
              r.getString("session_id"),
              r.getString("database"),
              r.getString("user"),
              application,
              r.getString("client_addr"),
              r.getString("state"),
              r.getLong("background") != 0,
              r.getString("wait_group"),
              r.getString("wait_event"),
              s == 0 ? null : SqlSignatures.format(s),
              text == null ? null : text.text(),
              r.getLong("text_truncated") != 0 || (text != null && text.truncated()),
              elapsed(r.getLong("statement_elapsed_ms")),
              elapsed(r.getLong("transaction_elapsed_ms")),
              elapsed(r.getLong("state_elapsed_ms")),
              r.getStringList("blocked_by"),
              (int) r.getLong("blocking_count"),
              r.getLong("root_blocker") != 0,
              application == null ? null : services.get(application.toLowerCase(Locale.ROOT))));
    }
    return out;
  }

  private static @Nullable Long elapsed(long ms) {
    return ms < 0 ? null : ms;
  }

  /** The latest snapshot at or before {@code at}, or null. */
  @Nullable Instant latestSnapshot(long entity, Instant at) {
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .dateTime("since", at.minus(SNAPSHOT_LOOKBACK))
            .dateTime("at", at);
    QueryResult result = time.run("dbm/activity_latest", p);
    if (result.isEmpty()) {
      return null;
    }
    QueryRow row = result.single();
    return row.getLong("n") == 0 ? null : row.getInstant("latest");
  }

  /** {@code GET /databases/{entityId}/dbm/activity}. */
  public DbmViews.Activity activity(long entity, Instant at, ArgosPrincipal principal) {
    Instant ts = latestSnapshot(entity, at);
    if (ts == null) {
      return new DbmViews.Activity(null, List.of(), List.of());
    }
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .dateTime("ts", ts)
            .uint32("limit", MAX_SNAPSHOT_ROWS);
    DbmViews.Snapshot snapshot = null;
    List<QueryRow> sessions = new ArrayList<>();
    for (QueryRow r : time.run("dbm/activity_rows", p)) {
      if ("snapshot".equals(r.getString("kind"))) {
        snapshot =
            new DbmViews.Snapshot(
                ts,
                (int) r.getLong("sessions"),
                (int) r.getLong("active"),
                (int) r.getLong("blocked"),
                (int) r.getLong("idle_in_transaction"),
                r.getLong("truncated") != 0);
      } else {
        sessions.add(r);
      }
    }
    if (snapshot == null) {
      snapshot = new DbmViews.Snapshot(ts, sessions.size(), 0, 0, 0, false);
    }
    List<DbmViews.Sample> samples =
        samples(entity, sessions, ts, sessionServices(entity, principal));
    return new DbmViews.Activity(snapshot, samples, blockingTree(samples));
  }

  /** The applications of the database's links by lower-case name (program name match). */
  private Map<String, DbmViews.SessionService> sessionServices(
      long entity, ArgosPrincipal principal) {
    Set<Integer> ids = new HashSet<>();
    for (DbmRepository.LinkRow l : repo().linksOfEntity(entity, 5_000)) {
      ids.add(l.appId());
    }
    ids.addAll(relatedApps(entity));
    Map<String, DbmViews.SessionService> out = new HashMap<>();
    for (Map.Entry<Integer, String> e : appNames(ids).entrySet()) {
      if (apps.canSee(principal, e.getKey())) {
        out.put(
            e.getValue().toLowerCase(Locale.ROOT),
            new DbmViews.SessionService(e.getKey(), e.getValue()));
      }
    }
    return out;
  }

  /** The blocking tree: root blockers with the sessions waiting for them, recursively. */
  static List<DbmViews.TreeNode> blockingTree(List<DbmViews.Sample> sessions) {
    Map<String, List<String>> children = new LinkedHashMap<>();
    for (DbmViews.Sample s : sessions) {
      for (String b : new LinkedHashSet<>(s.blockedBy())) {
        if (!b.equals(s.sessionId())) {
          children.computeIfAbsent(b, k -> new ArrayList<>()).add(s.sessionId());
        }
      }
    }
    List<DbmViews.TreeNode> out = new ArrayList<>();
    for (DbmViews.Sample s : sessions) {
      if (s.rootBlocker()) {
        out.add(tree(s.sessionId(), children, new HashSet<>(), 0));
      }
    }
    return out;
  }

  private static DbmViews.TreeNode tree(
      String id, Map<String, List<String>> children, Set<String> seen, int depth) {
    seen.add(id);
    List<DbmViews.TreeNode> kids = new ArrayList<>();
    if (depth < 32) {
      for (String c : children.getOrDefault(id, List.of())) {
        if (!seen.contains(c)) {
          kids.add(tree(c, children, seen, depth + 1));
        }
      }
    }
    return new DbmViews.TreeNode(id, kids);
  }

  /** {@code GET /databases/{entityId}/dbm/activity/snapshots}. */
  public List<DbmViews.Snapshot> snapshots(long entity, Instant from, Instant to, int limit) {
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .dateTime("from", from)
            .dateTime("to", to)
            .uint32("limit", limit);
    List<DbmViews.Snapshot> out = new ArrayList<>();
    for (QueryRow r : time.run("dbm/activity_snapshots", p)) {
      out.add(
          new DbmViews.Snapshot(
              r.getInstant("ts"),
              (int) r.getLong("sessions"),
              (int) r.getLong("active"),
              (int) r.getLong("blocked"),
              (int) r.getLong("idle_in_transaction"),
              r.getLong("truncated") != 0));
    }
    return out;
  }

  /** The activity series of a range on the plan's grid. */
  record ActivitySeries(
      long snapshots,
      Map<String, List<@Nullable Double>> load,
      Map<String, Long> samplesByGroup,
      List<@Nullable Double> blocked,
      List<@Nullable Double> blockingMax,
      long blockedSamples) {}

  ActivitySeries activitySeries(long entity, SourcePlan plan, Instant from, Instant to) {
    int n = plan.buckets();
    Map<String, List<@Nullable Double>> load = new LinkedHashMap<>();
    Map<String, Long> totals = new LinkedHashMap<>();
    for (String g : WAIT_GROUPS) {
      load.put(g, nulls(n));
      totals.put(g, 0L);
    }
    List<@Nullable Double> blocked = nulls(n);
    List<@Nullable Double> blockingMax = nulls(n);
    long snapshots = 0;
    long blockedSamples = 0;
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .dateTime("from", from)
            .dateTime("to", to)
            .int64("step_seconds", plan.stepSeconds())
            .uint32("max_rows", n + 1L);
    for (QueryRow r : time.run("dbm/activity_series", p)) {
      long snaps = r.getLong("snaps");
      snapshots += snaps;
      blockedSamples += r.getLong("blocked_samples");
      for (String g : WAIT_GROUPS) {
        totals.merge(g, r.getLong("g_" + g), Long::sum);
      }
      int i = plan.bucketIndex(r.getInstant("b"));
      if (i < 0 || snaps == 0) {
        continue;
      }
      for (String g : WAIT_GROUPS) {
        load.get(g).set(i, r.getLong("g_" + g) / (double) snaps);
      }
      blocked.set(i, r.getLong("blocked_sum") / (double) snaps);
      long maxMs = r.getLong("block_max_ms");
      blockingMax.set(i, r.getLong("blocked_samples") == 0 ? 0.0 : Math.max(0, maxMs) / 1000.0);
    }
    return new ActivitySeries(snapshots, load, totals, blocked, blockingMax, blockedSamples);
  }

  /** {@code GET /databases/{entityId}/dbm/overview}. */
  public DbmViews.Overview overview(
      long entity, SourcePlan plan, @Nullable HttpServletRequest request) {
    int n = plan.buckets();
    List<@Nullable Double> calls = nulls(n);
    List<@Nullable Double> latency = nulls(n);
    List<@Nullable Double> rowsPerSecond = nulls(n);
    List<@Nullable Double> errorsPerSecond = nulls(n);
    double step = Math.max(1, plan.stepSeconds());
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .int64("one", 0)
            .uint64("sig", 0)
            .uint32("max_rows", n + 1L);
    for (QueryRow r : time.run("dbm/series.outer", "dbm/series", plan, p)) {
      int i = plan.bucketIndex(r.getInstant("b"));
      if (i < 0) {
        continue;
      }
      long c = r.getLong("c");
      double t = r.getDouble("t");
      calls.set(i, c / step);
      latency.set(i, c == 0 ? null : t / c);
      rowsPerSecond.set(i, r.getLong("r") / step);
      errorsPerSecond.set(i, (r.getLong("pr") & (1L << 63)) != 0 ? r.getLong("e") / step : null);
    }
    ActivitySeries activity = activitySeries(entity, plan, plan.from(), plan.to());
    List<@Nullable Double> used = nulls(n);
    List<@Nullable Double> max = nulls(n);
    SourcePlan metricPlan =
        time.planLike(plan.from(), plan.to(), plan.step(), time.sources().metrics(), request);
    if (metricPlan.stepSeconds() == plan.stepSeconds()) {
      QueryParams m = QueryParams.create().uint64("entity", entity).uint32("max_rows", 2L * n + 2);
      for (QueryRow r : time.run("dbm/connections.outer", "dbm/connections", metricPlan, m)) {
        int i = plan.bucketIndex(r.getInstant("b"));
        if (i < 0) {
          continue;
        }
        Double v = r.getDoubleOrNull("val");
        if ("db_connections_used".equals(r.getString("m"))) {
          used.set(i, v);
        } else {
          max.set(i, v);
        }
      }
    }
    return new DbmViews.Overview(
        plan.bucketStarts(),
        plan.stepSeconds(),
        activity.load(),
        activity.blocked(),
        calls,
        latency,
        rowsPerSecond,
        errorsPerSecond,
        used,
        max,
        totals(entity, plan),
        statsTruncated(entity));
  }

  private boolean statsTruncated(long entity) {
    IntegrationTargetService service = targets.getIfAvailable();
    DbmCore c = core.getIfAvailable();
    if (service == null || c == null) {
      return false;
    }
    for (IntegrationTargetService.View v : service.monitoring(entity)) {
      if (c.lastPollTruncated(v.target().id())) {
        return true;
      }
    }
    return false;
  }

  /** {@code GET /databases/{entityId}/dbm/blocking}. */
  public DbmViews.Blocking blocking(long entity, SourcePlan plan, Instant from, Instant to) {
    ActivitySeries series = activitySeries(entity, plan, from, to);
    Instant latest = latestSnapshot(entity, to.minusMillis(1));
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .dateTime("from", from)
            .dateTime("to", to)
            .uint32("limit", 50);
    List<QueryRow> roots = new ArrayList<>();
    for (QueryRow r : time.run("dbm/blocking_roots", p)) {
      roots.add(r);
    }
    List<QueryRow> waiting = new ArrayList<>();
    for (QueryRow r : time.run("dbm/blocking_waiting", p)) {
      waiting.add(r);
    }
    Set<Long> signatures = new HashSet<>();
    roots.forEach(r -> signatures.add(r.getLong("s")));
    waiting.forEach(r -> signatures.add(r.getLong("s")));
    signatures.remove(0L);
    Map<Long, DbmRepository.TextRow> texts =
        signatures.isEmpty() ? Map.of() : repo().texts(entity, signatures);
    List<DbmViews.RootBlocker> rootViews = new ArrayList<>();
    for (QueryRow r : roots) {
      long s = r.getLong("s");
      long hold = r.getLong("hold_ms");
      Instant last = r.getInstant("last_seen");
      rootViews.add(
          new DbmViews.RootBlocker(
              r.getString("sid"),
              r.getString("user"),
              r.getString("application"),
              s == 0 ? null : SqlSignatures.format(s),
              text(texts.get(s)),
              r.getLong("samples"),
              r.getLong("max_blocked"),
              hold < 0 ? null : hold / 1000.0,
              r.getInstant("first_seen"),
              last,
              latest != null && latest.equals(last)));
    }
    List<DbmViews.WaitingQuery> waitingViews = new ArrayList<>();
    for (QueryRow r : waiting) {
      long s = r.getLong("s");
      long ms = r.getLong("wait_ms");
      waitingViews.add(
          new DbmViews.WaitingQuery(
              s == 0 ? null : SqlSignatures.format(s),
              text(texts.get(s)),
              r.getLong("samples"),
              ms < 0 ? null : ms / 1000.0));
    }
    QueryParams t =
        QueryParams.create().uint64("entity", entity).dateTime("from", from).dateTime("to", to);
    long executions = 0;
    long snaps = 0;
    long blockedSamples = 0;
    QueryResult totals = time.run("dbm/activity_totals", t);
    if (!totals.isEmpty()) {
      QueryRow row = totals.single();
      executions = row.getLong("blocked_executions");
      snaps = row.getLong("snaps");
      blockedSamples = row.getLong("blocked_samples");
    }
    double interval =
        snaps == 0 ? 0 : Duration.between(from, to).toMillis() / 1000.0 / Math.max(1, snaps);
    return new DbmViews.Blocking(
        plan.bucketStarts(),
        plan.stepSeconds(),
        series.blocked(),
        series.blockingMax(),
        rootViews,
        waitingViews,
        blockedSamples * Math.min(interval, 60),
        executions);
  }

  /** {@code GET /databases/{entityId}/dbm/waits}. */
  public DbmViews.Waits waits(long entity, SourcePlan plan, Instant from, Instant to) {
    ActivitySeries series = activitySeries(entity, plan, from, to);
    double snaps = Math.max(1, series.snapshots());
    List<DbmViews.WaitGroupLoad> groups = new ArrayList<>();
    for (String g : WAIT_GROUPS) {
      groups.add(
          new DbmViews.WaitGroupLoad(
              g, series.samplesByGroup().get(g) / snaps, series.load().get(g)));
    }
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .dateTime("from", from)
            .dateTime("to", to)
            .uint32("limit", 50);
    List<DbmViews.WaitEvent> events = new ArrayList<>();
    for (QueryRow r : time.run("dbm/activity_events", p)) {
      events.add(
          new DbmViews.WaitEvent(r.getString("g"), r.getString("ev"), r.getLong("n") / snaps));
    }
    List<QueryRow> queryRows = new ArrayList<>();
    Set<Long> signatures = new HashSet<>();
    for (QueryRow r : time.run("dbm/activity_queries", p)) {
      queryRows.add(r);
      signatures.add(r.getLong("s"));
    }
    signatures.remove(0L);
    Map<Long, DbmRepository.TextRow> texts =
        signatures.isEmpty() ? Map.of() : repo().texts(entity, signatures);
    List<DbmViews.WaitQuery> queries = new ArrayList<>();
    for (QueryRow r : queryRows) {
      long s = r.getLong("s");
      Map<String, Double> byGroup = new LinkedHashMap<>();
      for (String g : WAIT_GROUPS) {
        byGroup.put(g, r.getLong("g_" + g) / snaps);
      }
      queries.add(
          new DbmViews.WaitQuery(
              s == 0 ? null : SqlSignatures.format(s),
              text(texts.get(s)),
              r.getLong("n") / snaps,
              byGroup));
    }
    return new DbmViews.Waits(plan.bucketStarts(), plan.stepSeconds(), groups, events, queries);
  }

  // --- settings, deadlocks, procedures
  // -------------------------------------------------------------------

  /** {@code GET /databases/{entityId}/dbm/settings}. */
  public List<DbmViews.Setting> settings(long entity, boolean changedOnly) {
    List<DbmViews.Setting> out = new ArrayList<>();
    for (DbmRepository.SettingRow s : repo().settings(entity, DbmCore.MAX_SETTINGS).values()) {
      boolean changed = s.defaultValue() != null && !Objects.equals(s.value(), s.defaultValue());
      if (changedOnly && !changed) {
        continue;
      }
      out.add(
          new DbmViews.Setting(
              s.name(),
              s.value(),
              s.unit(),
              s.defaultValue(),
              s.source(),
              s.pendingRestart(),
              changed,
              s.valueChangedAt()));
    }
    return out;
  }

  /** {@code GET /databases/{entityId}/dbm/settings/history}. */
  public List<DbmViews.SettingChange> history(long entity, Instant from, Instant to, int limit) {
    List<DbmViews.SettingChange> out = new ArrayList<>();
    for (DbmRepository.HistoryRow h : repo().history(entity, from, to, limit)) {
      out.add(new DbmViews.SettingChange(h.name(), h.oldValue(), h.newValue(), h.changedAt()));
    }
    return out;
  }

  /** {@code GET /databases/{entityId}/dbm/deadlocks} and {@code .../deadlocks/{id}}. */
  public List<DbmViews.Deadlock> deadlocks(
      long entity, Instant from, Instant to, int limit, @Nullable String id) {
    QueryParams p =
        QueryParams.create().uint64("entity", entity).dateTime64("from", from).dateTime64("to", to);
    String template;
    if (id == null) {
      p.uint32("limit", limit);
      template = "dbm/deadlocks";
    } else {
      p.string("id", id);
      template = "dbm/deadlock";
    }
    List<QueryRow> rows = new ArrayList<>();
    Set<Long> signatures = new HashSet<>();
    for (QueryRow r : time.run(template, p)) {
      rows.add(r);
      for (long s : r.getLongArray("p_signature")) {
        if (s != 0) {
          signatures.add(s);
        }
      }
    }
    Map<Long, DbmRepository.TextRow> texts =
        signatures.isEmpty() ? Map.of() : repo().texts(entity, signatures);
    List<DbmViews.Deadlock> out = new ArrayList<>();
    for (QueryRow r : rows) {
      List<String> sessions = r.getStringList("p_session");
      long[] victims = r.getLongArray("p_victim");
      List<String> databases = r.getStringList("p_database");
      List<String> users = r.getStringList("p_user");
      List<String> applications = r.getStringList("p_application");
      List<String> resources = r.getStringList("p_wait_resource");
      List<String> modes = r.getStringList("p_lock_mode");
      long[] sigs = r.getLongArray("p_signature");
      List<DbmViews.DeadlockProcess> processes = new ArrayList<>();
      for (int i = 0; i < sessions.size(); i++) {
        long s = i < sigs.length ? sigs[i] : 0;
        processes.add(
            new DbmViews.DeadlockProcess(
                sessions.get(i),
                i < victims.length && victims[i] != 0,
                at(databases, i),
                at(users, i),
                at(applications, i),
                at(resources, i),
                at(modes, i),
                s == 0 ? null : SqlSignatures.format(s),
                text(texts.get(s))));
      }
      String report = id == null ? null : r.getString("report");
      boolean reportTruncated = id != null && r.getLong("report_truncated") != 0;
      out.add(
          new DbmViews.Deadlock(
              r.getString("id"),
              r.getInstant("at"),
              r.getString("victim"),
              processes,
              report,
              id == null ? null : reportTruncated,
              id == null ? null : DeadlockGraphs.parse(report, reportTruncated, processes)));
    }
    return out;
  }

  private static String at(List<String> values, int i) {
    return i < values.size() ? values.get(i) : "";
  }

  /** {@code GET /databases/{entityId}/dbm/procedures}. */
  public Page<DbmViews.Procedure> procedures(
      long entity, Instant from, Instant to, String sort, boolean descending, int limit) {
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .dateTime("from", from)
            .dateTime("to", to)
            .string("sort", sort)
            .float64("dir", descending ? 1 : -1)
            .uint32("limit", limit);
    List<DbmViews.Procedure> out = new ArrayList<>();
    long groups = 0;
    for (QueryRow r : time.run("dbm/procedures", p)) {
      groups = r.getLong("groups");
      long present = r.getLong("pr");
      long c = r.getLong("c");
      double t = r.getDouble("t");
      String type = r.getString("module_type");
      out.add(
          new DbmViews.Procedure(
              r.getString("database"),
              r.getString("schema_name"),
              r.getString("name"),
              type == null || type.isEmpty() ? null : type,
              c,
              t,
              c == 0 ? null : t / c,
              columns(r, present)));
    }
    return new Page<>(out, groups > limit);
  }

  // --- services and links
  // ---------------------------------------------------------------------------------

  /** The applications whose services use the database (or a cluster it belongs to). */
  Set<Integer> relatedApps(long entity) {
    EntityRegistry r = registry.getIfAvailable();
    return r == null ? Set.of() : DbmJobs.relatedApps(r, entity);
  }

  /** {@code GET /databases/{entityId}/dbm/services}. */
  public List<DbmViews.CallingService> services(
      long entity, SourcePlan plan, ArgosPrincipal principal) {
    DbmRepository r = repo();
    Map<Integer, Set<Long>> byApp = new HashMap<>();
    Set<Long> signatures = new HashSet<>();
    for (DbmRepository.LinkRow l : r.linksOfEntity(entity, 5_000)) {
      if (apps.canSee(principal, l.appId())) {
        byApp.computeIfAbsent(l.appId(), k -> new HashSet<>()).add(l.signature());
        signatures.add(l.signature());
      }
    }
    Set<Integer> relationOnly = new HashSet<>();
    for (int app : relatedApps(entity)) {
      if (!byApp.containsKey(app) && apps.canSee(principal, app)) {
        relationOnly.add(app);
      }
    }
    Map<Long, Long> calls = new HashMap<>();
    if (!signatures.isEmpty()) {
      List<Long> sigs = new ArrayList<>(signatures);
      for (int i = 0; i < sigs.size(); i += MAX_FILTER_SIGNATURES) {
        List<Long> part = sigs.subList(i, Math.min(sigs.size(), i + MAX_FILTER_SIGNATURES));
        for (Stat s :
            stat(
                entity,
                plan,
                new StatFilter(part, false, false, "", "", "calls", true, part.size()))) {
          calls.put(s.signature(), s.calls());
        }
      }
    }
    Set<Integer> ids = new HashSet<>(byApp.keySet());
    ids.addAll(relationOnly);
    Map<Integer, String> names = appNames(ids);
    List<DbmViews.CallingService> out = new ArrayList<>();
    for (Map.Entry<Integer, Set<Long>> e : byApp.entrySet()) {
      long sum = 0;
      for (long s : e.getValue()) {
        sum += calls.getOrDefault(s, 0L);
      }
      out.add(
          new DbmViews.CallingService(
              e.getKey(),
              names.get(e.getKey()),
              e.getValue().size(),
              sum,
              false,
              perSecond(sum, plan),
              null,
              null,
              null,
              null));
    }
    for (int app : relationOnly) {
      out.add(
          new DbmViews.CallingService(app, names.get(app), 0, 0, true, 0, null, null, null, null));
    }
    out.sort(
        Comparator.comparingLong(DbmViews.CallingService::calls)
            .reversed()
            .thenComparingInt(DbmViews.CallingService::appId));
    return out;
  }

  /** A count over the plan's range per second. */
  static double perSecond(long count, SourcePlan plan) {
    long seconds = Math.max(1, Duration.between(plan.from(), plan.to()).toSeconds());
    return (double) count / seconds;
  }

  Map<Integer, String> appNames(Collection<Integer> ids) {
    CatalogRepository c = catalog.getIfAvailable();
    Map<Integer, String> out = new HashMap<>();
    if (c == null || ids.isEmpty()) {
      return out;
    }
    for (CatalogRepository.AppRecord a :
        c.apps(new CatalogRepository.AppFilter(null, null, null).only(ids), ids.size())) {
      out.put(a.id(), a.name());
    }
    return out;
  }

  /** {@code GET /apps/{appId}/sql/dbm-links}. */
  public List<DbmViews.SqlLink> links(int appId, Collection<Long> sqlIds) {
    List<DbmViews.SqlLink> out = new ArrayList<>();
    for (DbmRepository.LinkRow l : repo().linksOfApp(appId, sqlIds)) {
      out.add(
          new DbmViews.SqlLink(
              Long.toUnsignedString(l.sqlId()),
              Long.toUnsignedString(l.entityId()),
              SqlSignatures.format(l.signature())));
    }
    return out;
  }

  // --- the database list
  // ---------------------------------------------------------------------------------

  /** {@code GET /databases/dbm/summary}. */
  public List<DbmViews.Summary> summary(
      List<Long> entities, SourcePlan plan, Instant from, Instant to) {
    if (entities.isEmpty()) {
      return List.of();
    }
    Map<Long, long[]> stats = new HashMap<>();
    Map<Long, Double> times = new HashMap<>();
    QueryParams p =
        QueryParams.create().uint64Array("entities", entities).uint32("limit", entities.size());
    for (QueryRow r : time.run("dbm/summary_stat.outer", "dbm/summary_stat", plan, p)) {
      stats.put(r.getLong("en"), new long[] {r.getLong("c")});
      times.put(r.getLong("en"), r.getDouble("t"));
    }
    DbmRepository roleRepo = repository.getIfAvailable();
    Map<Long, DbmRepository.RoleRow> roles = roleRepo == null ? Map.of() : roleRepo.roles(entities);
    // The activity part reads at most the last 6 hours of the range (raw samples).
    Instant activityFrom =
        from.isBefore(to.minus(SourceSelector.RAW_MAX)) ? to.minus(SourceSelector.RAW_MAX) : from;
    QueryParams a =
        QueryParams.create()
            .uint64Array("entities", entities)
            .dateTime("from", activityFrom)
            .dateTime("to", to)
            .uint32("limit", entities.size());
    Map<Long, QueryRow> activity = new HashMap<>();
    for (QueryRow r : time.run("dbm/summary_activity", a)) {
      activity.put(r.getLong("en"), r);
    }
    QueryParams c =
        QueryParams.create()
            .uint64Array("entities", entities)
            .dateTime("from", to.minus(Duration.ofMinutes(15)))
            .dateTime("to", to)
            .uint32("limit", 2L * entities.size());
    Map<Long, Double> used = new HashMap<>();
    Map<Long, Double> max = new HashMap<>();
    for (QueryRow r : time.run("dbm/summary_connections", c)) {
      Double v = r.getDoubleOrNull("v");
      if (v == null) {
        continue;
      }
      if ("db_connections_used".equals(r.getString("name"))) {
        used.put(r.getLong("en"), v);
      } else {
        max.put(r.getLong("en"), v);
      }
    }
    DbmRepository links = repository.getIfAvailable();
    Map<Long, Integer> linked = links == null ? Map.of() : links.linkedApps(entities);
    double seconds = Math.max(1, Duration.between(from, to).toSeconds());
    List<DbmViews.Summary> out = new ArrayList<>();
    for (long e : entities) {
      long[] s = stats.get(e);
      Double t = times.get(e);
      QueryRow act = activity.get(e);
      Double load = null;
      Map<String, Double> byGroup = new LinkedHashMap<>();
      Double blockedRatio = null;
      if (act != null && act.getLong("snaps") > 0) {
        double snaps = act.getLong("snaps");
        double sum = 0;
        for (String g : WAIT_GROUPS) {
          double v = act.getLong("g_" + g) / snaps;
          byGroup.put(g, v);
          sum += v;
        }
        load = sum;
        long sessions = act.getLong("sessions_sum");
        blockedRatio = sessions == 0 ? null : act.getLong("blocked_sum") / (double) sessions;
      }
      Double u = used.get(e);
      Double m = max.get(e);
      int calling = Math.max(linked.getOrDefault(e, 0), relatedApps(e).size());
      DbmRepository.RoleRow role = roles.get(e);
      Long cluster = clusterOf(e);
      out.add(
          new DbmViews.Summary(
              Long.toUnsignedString(e),
              load,
              byGroup,
              s == null || s[0] == 0 || t == null ? null : t / s[0],
              s == null ? null : s[0] / seconds,
              blockedRatio,
              u,
              m,
              u != null && m != null && m > 0 ? u / m : null,
              collectionStatus(e),
              calling,
              role == null ? null : role.role(),
              role == null ? null : role.changedAt(),
              cluster == null ? null : Long.toUnsignedString(cluster)));
    }
    return out;
  }

  /** The cluster entity {@code entity} is a member of, or null. */
  private @Nullable Long clusterOf(long entity) {
    EntityRegistry reg = registry.getIfAvailable();
    if (reg == null) {
      return null;
    }
    for (EntityRegistry.Relation rel : reg.relations(entity)) {
      if (rel.relation() == RelationKind.MEMBER_OF && rel.fromId() == entity) {
        return rel.toId();
      }
    }
    return null;
  }

  /** Members of a cluster listed at most. */
  static final int MAX_CLUSTER_MEMBERS = 64;

  /** Role changes listed with a cluster at most. */
  static final int MAX_CLUSTER_EVENTS = 50;

  /** How far back the role changes of a cluster are listed. */
  static final Duration CLUSTER_EVENTS_RANGE = Duration.ofDays(30);

  /**
   * The cluster of a database (ADR-0011 C-323): the cluster entity (the entity itself when it is a
   * cluster, the one it is a MEMBER_OF otherwise), its members with their last replication role,
   * and the role changes of the members (30 days, newest first). A database in no cluster lists
   * itself. Members the caller may not see are left out ({@code visible}).
   */
  public DbmViews.Cluster cluster(
      long entity, Instant now, java.util.function.LongPredicate visible) {
    EntityRegistry reg = registry.getIfAvailable();
    Long cluster = null;
    Set<Long> members = new LinkedHashSet<>();
    if (reg != null) {
      cluster = clusterOf(entity);
      long root = cluster == null ? entity : cluster;
      for (EntityRegistry.Relation rel : reg.relations(root)) {
        if (rel.relation() == RelationKind.MEMBER_OF
            && rel.toId() == root
            && members.size() < MAX_CLUSTER_MEMBERS
            && visible.test(rel.fromId())) {
          members.add(rel.fromId());
        }
      }
      if (cluster == null && !members.isEmpty()) {
        cluster = entity;
      }
    }
    if (members.isEmpty()) {
      members.add(entity);
    }
    Map<Long, EntityView> views = reg == null ? Map.of() : reg.findAll(members);
    String clusterName = null;
    if (reg != null && cluster != null) {
      clusterName = reg.find(cluster).map(EntityView::name).orElse(null);
    }
    DbmRepository r = repository.getIfAvailable();
    Map<Long, DbmRepository.RoleRow> roles = r == null ? Map.of() : r.roles(members);
    List<DbmViews.ClusterMember> out = new ArrayList<>();
    for (long m : members) {
      DbmRepository.RoleRow role = roles.get(m);
      EntityView v = views.get(m);
      out.add(
          new DbmViews.ClusterMember(
              Long.toUnsignedString(m),
              v == null ? Long.toUnsignedString(m) : v.name(),
              role == null ? null : role.role(),
              role == null ? null : role.changedAt(),
              role == null ? null : role.seenAt()));
    }
    List<DbmViews.Event> changes = new ArrayList<>();
    if (r != null) {
      Set<Long> keys = new LinkedHashSet<>(members);
      if (cluster != null) {
        keys.add(cluster);
      }
      List<DbmRepository.EventRow> rows =
          r.events(
              keys,
              "role_change",
              now.minus(CLUSTER_EVENTS_RANGE),
              now.plusSeconds(1),
              MAX_CLUSTER_EVENTS);
      changes = events(rows, views, Map.of(), visible);
    }
    return new DbmViews.Cluster(
        Long.toUnsignedString(entity),
        cluster == null ? null : Long.toUnsignedString(cluster),
        clusterName,
        out,
        changes);
  }

  /**
   * The events of a database and the members of its cluster (ADR-0011 C-323), newest first.
   *
   * @param type role_change, plan_cost_change or null for both
   */
  public List<DbmViews.Event> events(
      long entity,
      @Nullable String type,
      Instant from,
      Instant to,
      int limit,
      java.util.function.LongPredicate visible) {
    DbmRepository r = repository.getIfAvailable();
    if (r == null) {
      return List.of();
    }
    Set<Long> keys = new LinkedHashSet<>();
    keys.add(entity);
    Long cluster = clusterOf(entity);
    if (cluster != null) {
      keys.add(cluster);
    }
    List<DbmRepository.EventRow> rows = r.events(keys, type, from, to, limit);
    Set<Long> entities = new HashSet<>();
    Set<Long> signatures = new HashSet<>();
    for (DbmRepository.EventRow e : rows) {
      entities.add(e.entityId());
      if (e.querySignature() != null && e.entityId() == entity) {
        signatures.add(e.querySignature());
      }
    }
    EntityRegistry reg = registry.getIfAvailable();
    Map<Long, EntityView> views = reg == null ? Map.of() : reg.findAll(entities);
    Map<Long, DbmRepository.TextRow> texts =
        signatures.isEmpty() ? Map.of() : r.texts(entity, signatures);
    return events(rows, views, texts, visible);
  }

  private static List<DbmViews.Event> events(
      List<DbmRepository.EventRow> rows,
      Map<Long, EntityView> views,
      Map<Long, DbmRepository.TextRow> texts,
      java.util.function.LongPredicate visible) {
    List<DbmViews.Event> out = new ArrayList<>();
    for (DbmRepository.EventRow e : rows) {
      if (!visible.test(e.entityId())) {
        continue;
      }
      EntityView v = views.get(e.entityId());
      out.add(
          new DbmViews.Event(
              Long.toString(e.id()),
              e.ts(),
              e.type(),
              Long.toUnsignedString(e.entityId()),
              v == null ? null : v.name(),
              e.clusterEntityId() == null ? null : Long.toUnsignedString(e.clusterEntityId()),
              e.fromRole(),
              e.toRole(),
              e.querySignature() == null ? null : SqlSignatures.format(e.querySignature()),
              e.querySignature() == null ? null : text(texts.get(e.querySignature())),
              e.planSignature() == null ? null : SqlSignatures.format(e.planSignature()),
              e.previousPlanSignature() == null
                  ? null
                  : SqlSignatures.format(e.previousPlanSignature()),
              finite(e.cost()),
              finite(e.previousCost()),
              finite(e.costRatio()),
              e.database().isEmpty() ? null : e.database(),
              e.awsCategory(),
              e.awsMessage()));
    }
    return out;
  }

  private String collectionStatus(long entity) {
    IntegrationTargetService service = targets.getIfAvailable();
    if (service == null) {
      return ItemStatus.UNKNOWN.key();
    }
    ItemStatus overall = null;
    for (IntegrationTargetService.View v : service.monitoring(entity)) {
      if (v.target().enabled()) {
        overall = overall == null ? v.health().overall() : overall.worse(v.health().overall());
      }
    }
    return (overall == null ? ItemStatus.UNKNOWN : overall).key();
  }

  // --- recommendations
  // ----------------------------------------------------------------------------------

  /** {@code GET /databases/{entityId}/dbm/recommendations}. */
  public List<DbmViews.Recommendation> recommendations(
      long entity, Instant now, @Nullable HttpServletRequest request) {
    DbmRepository r = repo();
    List<DbmViews.Recommendation> out = new ArrayList<>();
    Instant from = now.minus(RECOMMENDATION_RANGE).truncatedTo(ChronoUnit.MINUTES);
    Instant to = now.truncatedTo(ChronoUnit.MINUTES);
    SourcePlan plan = plan(from, to, null, request);
    List<Stat> recent =
        stat(
            entity,
            plan,
            new StatFilter(null, false, false, "", "", "total_time_ms", true, MAX_QUERIES + 1));
    Map<Long, Stat> bySignature = new LinkedHashMap<>();
    for (Stat s : recent) {
      if (s.signature() != 0) {
        bySignature.put(s.signature(), s);
      }
    }
    Map<Long, Stat> baseline = new HashMap<>();
    if (!bySignature.isEmpty()) {
      SourcePlan before = plan(from.minus(REGRESSION_BASELINE), from, null, request);
      for (Stat s :
          stat(
              entity,
              before,
              new StatFilter(
                  bySignature.keySet(),
                  false,
                  false,
                  "",
                  "",
                  "total_time_ms",
                  true,
                  bySignature.size()))) {
        baseline.put(s.signature(), s);
      }
    }
    Set<Long> textKeys = new HashSet<>(bySignature.keySet());
    QueryParams lr =
        QueryParams.create()
            .uint64("entity", entity)
            .dateTime("from", from)
            .dateTime("to", to)
            .uint32("min_ms", 30_000)
            .uint32("limit", 20);
    List<QueryRow> longRunning = new ArrayList<>();
    for (QueryRow row : time.run("dbm/long_running", lr)) {
      longRunning.add(row);
      textKeys.add(row.getLong("s"));
    }
    QueryParams br =
        QueryParams.create()
            .uint64("entity", entity)
            .dateTime("from", from)
            .dateTime("to", to)
            .uint32("limit", 20);
    List<QueryRow> blockers = new ArrayList<>();
    for (QueryRow row : time.run("dbm/blocking_roots", br)) {
      if (row.getLong("max_blocked") >= 5) {
        blockers.add(row);
        textKeys.add(row.getLong("s"));
      }
    }
    textKeys.remove(0L);
    Map<Long, DbmRepository.TextRow> texts = r.texts(entity, textKeys);
    for (QueryRow row : longRunning) {
      long s = row.getLong("s");
      long maxMs = row.getLong("max_ms");
      out.add(
          recommendation(
              "long_running",
              maxMs >= 300_000 ? "critical" : "warning",
              s,
              texts,
              Map.of("max_seconds", maxMs / 1000.0, "samples", row.getLong("samples"))));
    }
    for (QueryRow row : blockers) {
      long s = row.getLong("s");
      out.add(
          recommendation(
              "high_impact_blocker",
              row.getLong("max_blocked") >= 20 ? "critical" : "warning",
              s,
              texts,
              Map.of(
                  "session_id", row.getString("sid"),
                  "max_blocked", row.getLong("max_blocked"),
                  "samples", row.getLong("samples"))));
    }
    for (Stat s : bySignature.values()) {
      if (s.calls() >= 10 && s.rows() / (double) s.calls() >= 10_000) {
        out.add(
            recommendation(
                "many_rows",
                "warning",
                s.signature(),
                texts,
                Map.of("rows_per_call", s.rows() / (double) s.calls(), "calls", s.calls())));
      }
      double noIndex =
          s.columns().getOrDefault("no_index_used", 0.0)
              + s.columns().getOrDefault("no_good_index_used", 0.0)
              + s.columns().getOrDefault("select_full_join", 0.0);
      if (s.calls() >= 10 && noIndex > 0) {
        out.add(
            recommendation(
                "missing_index",
                noIndex / s.calls() >= 0.5 ? "warning" : "info",
                s.signature(),
                texts,
                Map.of("executions_without_index", noIndex, "calls", s.calls())));
      }
      double spill =
          s.columns().getOrDefault("temp_blks_written", 0.0)
              + s.columns().getOrDefault("tmp_disk_tables", 0.0)
              + s.columns().getOrDefault("spills", 0.0);
      if (spill > 0) {
        out.add(
            recommendation(
                "temp_spill",
                "info",
                s.signature(),
                texts,
                Map.of("spilled", spill, "calls", s.calls())));
      }
      Stat b = baseline.get(s.signature());
      if (b != null && b.calls() >= 100 && s.calls() >= 100) {
        double now1 = s.totalTimeMs() / s.calls();
        double before = b.totalTimeMs() / b.calls();
        if (before > 0 && now1 / before >= 2 && now1 - before >= 5) {
          out.add(
              recommendation(
                  "query_regression",
                  now1 / before >= 5 ? "critical" : "warning",
                  s.signature(),
                  texts,
                  Map.of("avg_ms", now1, "baseline_avg_ms", before, "ratio", now1 / before)));
        }
      }
    }
    indexRecommendations(r.indexes(entity, 20_000), out);
    missingIndexRecommendations(r.missingIndexes(entity, 200), out);
    seqScanRecommendations(r, entity, from, to, out);
    managedRecommendations(entity, to, out);
    return out;
  }

  /**
   * The managed database recommendations from the CloudWatch figures of the last hour ({@link
   * ManagedRecommendations}, docs/21 section 5.4): nothing for a database without them.
   */
  private void managedRecommendations(long entity, Instant to, List<DbmViews.Recommendation> out) {
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .dateTime("from", to.minus(ManagedRecommendations.WINDOW))
            .dateTime("to", to);
    Map<String, ManagedRecommendations.Figure> figures = new HashMap<>();
    for (QueryRow row : time.run("dbm/aws_resources", p)) {
      ManagedRecommendations.Figure f =
          ManagedRecommendations.figure(
              row.getDoubleOrNull("avg_v"),
              row.getDoubleOrNull("max_v"),
              row.getDoubleOrNull("last_v"),
              row.getLong("points"));
      if (f != null) {
        figures.put(row.getString("name"), f);
      }
    }
    ManagedRecommendations.add(figures, out);
  }

  /** Plans read for the sequential scan recommendation at most. */
  static final int MAX_SEQ_SCAN_PLANS = 100;

  /**
   * The PostgreSQL missing index recommendations from sequential scans (ADR-0011 C-323, {@link
   * SeqScanIndexes}): only for a database with table statistics (PostgreSQL index reads).
   */
  private void seqScanRecommendations(
      DbmRepository r, long entity, Instant from, Instant to, List<DbmViews.Recommendation> out) {
    List<DbmRepository.TableStatRow> tables = r.tableStats(entity, 20_000);
    if (tables.isEmpty()) {
      return;
    }
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .dateTime("from", from)
            .dateTime("to", to)
            .uint32("limit", MAX_SEQ_SCAN_PLANS);
    List<SeqScanIndexes.Plan> plans = new ArrayList<>();
    for (QueryRow row : time.run("dbm/seq_scan_plans", p)) {
      plans.add(new SeqScanIndexes.Plan(row.getLong("s"), row.getString("doc")));
    }
    List<SeqScanIndexes.Scan> scans = SeqScanIndexes.scans(plans);
    if (scans.isEmpty()) {
      return;
    }
    Set<Long> signatures = new HashSet<>();
    for (SeqScanIndexes.Scan s : scans) {
      signatures.add(s.querySignature());
    }
    out.addAll(SeqScanIndexes.recommendations(tables, scans, r.texts(entity, signatures)));
  }

  /**
   * The optimizer's missing index suggestions (SQL Server, last index snapshot), in its order. The
   * improvement measure is average cost × expected impact × (seeks + scans): warning from 100,000,
   * info below.
   */
  static void missingIndexRecommendations(
      List<DbmRepository.MissingIndexRow> rows, List<DbmViews.Recommendation> out) {
    for (DbmRepository.MissingIndexRow m : rows) {
      long uses = m.seeks() + m.scans();
      double cost = m.avgTotalUserCost() == null ? 0 : m.avgTotalUserCost();
      double impact = m.avgUserImpact() == null ? 0 : m.avgUserImpact();
      double measure = cost * (impact / 100.0) * uses;
      Map<String, Object> detail = new LinkedHashMap<>();
      detail.put("source", "optimizer");
      detail.put("equality_columns", m.equalityColumns());
      detail.put("inequality_columns", m.inequalityColumns());
      detail.put("included_columns", m.includedColumns());
      detail.put("seeks", m.seeks());
      detail.put("scans", m.scans());
      if (m.avgTotalUserCost() != null) {
        detail.put("avg_total_user_cost", m.avgTotalUserCost());
      }
      if (m.avgUserImpact() != null) {
        detail.put("avg_user_impact", m.avgUserImpact());
      }
      detail.put("improvement_measure", measure);
      out.add(
          new DbmViews.Recommendation(
              "missing_index",
              measure >= 100_000 ? "warning" : "info",
              m.database().isEmpty() ? null : m.database(),
              m.schema(),
              m.table(),
              null,
              null,
              null,
              detail));
    }
  }

  private static DbmViews.Recommendation recommendation(
      String kind,
      String severity,
      long signature,
      Map<Long, DbmRepository.TextRow> texts,
      Map<String, Object> detail) {
    return new DbmViews.Recommendation(
        kind,
        severity,
        null,
        null,
        null,
        null,
        signature == 0 ? null : SqlSignatures.format(signature),
        text(texts.get(signature)),
        detail);
  }

  /** Unused indexes (no scan, not unique) and duplicates (a prefix of another index's columns). */
  static void indexRecommendations(
      List<DbmRepository.IndexRow> indexes, List<DbmViews.Recommendation> out) {
    Map<List<String>, List<DbmRepository.IndexRow>> byTable = new LinkedHashMap<>();
    for (DbmRepository.IndexRow i : indexes) {
      byTable
          .computeIfAbsent(List.of(i.database(), i.schema(), i.table()), k -> new ArrayList<>())
          .add(i);
      if (!i.unique() && !i.primary() && i.scans() != null && i.scans() == 0) {
        long size = i.sizeBytes() == null ? 0 : i.sizeBytes();
        out.add(
            new DbmViews.Recommendation(
                "unused_index",
                size >= 1L << 30 ? "warning" : "info",
                i.database(),
                i.schema(),
                i.table(),
                i.index(),
                null,
                null,
                size == 0 ? Map.of("scans", 0) : Map.of("scans", 0, "size_bytes", size)));
      }
    }
    for (List<DbmRepository.IndexRow> table : byTable.values()) {
      for (int i = 0; i < table.size(); i++) {
        DbmRepository.IndexRow a = table.get(i);
        if (a.primary() || a.unique() || a.columns().isEmpty()) {
          continue;
        }
        for (int j = 0; j < table.size(); j++) {
          DbmRepository.IndexRow b = table.get(j);
          if (i == j || b.columns().size() < a.columns().size()) {
            continue;
          }
          boolean prefix = b.columns().subList(0, a.columns().size()).equals(a.columns());
          boolean same = b.columns().size() == a.columns().size();
          // Two identical indexes: report the one whose name sorts last.
          if (prefix
              && (!same || a.index().compareTo(b.index()) > 0 || b.primary() || b.unique())) {
            out.add(
                new DbmViews.Recommendation(
                    "duplicate_index",
                    "info",
                    a.database(),
                    a.schema(),
                    a.table(),
                    a.index(),
                    null,
                    null,
                    Map.of("covered_by", b.index(), "columns", String.join(", ", a.columns()))));
            break;
          }
        }
      }
    }
  }

  // --- helpers
  // -----------------------------------------------------------------------------------------

  private static @Nullable String text(DbmRepository.@Nullable TextRow t) {
    return t == null ? null : t.text();
  }

  private static @Nullable Double finite(@Nullable Double d) {
    return d == null || !Double.isFinite(d) ? null : d;
  }

  static List<@Nullable Double> nulls(int n) {
    return new ArrayList<>(Arrays.asList(new Double[n]));
  }
}
