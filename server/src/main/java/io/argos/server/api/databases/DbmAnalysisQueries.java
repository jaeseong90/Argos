/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import io.argos.proto.v1.ActiveTransaction;
import io.argos.server.api.active.ActiveItems;
import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.api.jdbc.JdbcIssueKinds;
import io.argos.server.api.query.QuerySources;
import io.argos.server.api.query.SourcePlan;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.entity.DbTargets;
import io.argos.server.entity.api.EntityAccess;
import io.argos.server.entity.api.EntityAliases;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.argos.server.session.AgentSession;
import io.argos.server.storage.postgres.catalog.CatalogRepository;
import io.argos.server.storage.postgres.dbm.DbmAnalysisRepository;
import io.argos.server.storage.postgres.dbm.DbmFleetRepository;
import io.argos.server.storage.postgres.dbm.DbmRecommendationStore;
import io.argos.server.storage.postgres.dbm.DbmRepository;
import io.argos.server.storage.query.DictionaryNames;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import io.argos.server.storage.query.TableLevel;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The reads behind the Database Monitoring area's changes, analysis and recommendation screens and
 * the P1 additions of the database, query and sample details (docs/26 sections 2.1.4 to 2.1.6, 2.2
 * to 2.4, ADR-0011 C-326): several databases of a {@link DbmFleetScope} at once, ClickHouse through
 * the {@code sql/dbm/*} templates and PostgreSQL through the DBM repositories. Every list is
 * bounded; databases the caller may not see never reach these methods (the scope and the
 * controller's checks, SEC-134).
 */
@Component
public class DbmAnalysisQueries {

  /** Event rows of one response at most. */
  public static final int MAX_EVENTS = 1_000;

  /** Rows each event source reads at most. */
  static final int SOURCE_LIMIT = 5_000;

  /** Density buckets at most. */
  static final int MAX_BUCKETS = 720;

  /** Recommendation rows of one response at most. */
  public static final int MAX_RECOMMENDATIONS = 1_000;

  /** Databases of a day summary or a period comparison at most. */
  public static final int MAX_ANALYSIS_DATABASES = 10;

  /** Top queries per database and period of a comparison. */
  static final int COMPARE_TOP = 50;

  /** Plan changes of one response at most. */
  public static final int MAX_PLAN_CHANGES = 500;

  /** Plans read to find the changes at most. */
  static final int PLAN_ROWS = 20_000;

  /** How far before the range a previous plan is looked for. */
  static final Duration PLAN_LOOKBACK = Duration.ofDays(7);

  /** The window before and after a plan change. */
  static final Duration PLAN_WINDOW = Duration.ofHours(24);

  /** Blocking samples of one query read at most. */
  static final int BLOCKING_ROWS = 2_000;

  /** Episodes of one response at most. */
  static final int MAX_EPISODES = 200;

  /** How far around a sample the same session is read. */
  static final Duration AROUND = Duration.ofMinutes(1);

  /** JDBC issues are read for the newest days of the range at most. */
  static final Duration ISSUE_RANGE = Duration.ofDays(7);

  /** A database snapshot this much older than now still describes a running transaction. */
  static final Duration ACTIVE_SNAPSHOT_AGE = Duration.ofSeconds(60);

  /** Matched sessions of a running transaction at most. */
  static final int MAX_MATCHED = 20;

  /** The incident-related recommendation kinds, listed first (docs/26 section 2.1.6). */
  public static final List<String> INCIDENT_KINDS =
      List.of("long_running", "high_impact_blocker", "disk_queue_depth", "low_storage");

  /** The event types in API order. */
  public static final List<String> EVENT_TYPES =
      List.of(
          "role_change",
          "plan_cost_change",
          "aws_event",
          "setting_change",
          "deadlock",
          "collection_status",
          "deploy",
          "alert");

  /** The severities, worst first. */
  public static final List<String> SEVERITIES = List.of("critical", "warning", "info");

  private static final List<String> STATUS_NAMES = List.of("ok", "warning", "critical", "unknown");

  private final TimeQueries time;
  private final DbmQueries queries;
  private final ObjectProvider<DbmRepository> repository;
  private final ObjectProvider<DbmRecommendationStore> store;
  private final ObjectProvider<DbmAnalysisRepository> analysis;
  private final ObjectProvider<DbmFleetRepository> fleet;
  private final ObjectProvider<CatalogRepository> catalog;
  private final ObjectProvider<EntityRegistry> registry;
  private final ObjectProvider<EntityAccess> access;
  private final ObjectProvider<EntityAliases> aliases;
  private final AppAccessPolicy apps;

  public DbmAnalysisQueries(
      TimeQueries time,
      DbmQueries queries,
      ObjectProvider<DbmRepository> repository,
      ObjectProvider<DbmRecommendationStore> store,
      ObjectProvider<DbmAnalysisRepository> analysis,
      ObjectProvider<DbmFleetRepository> fleet,
      ObjectProvider<CatalogRepository> catalog,
      ObjectProvider<EntityRegistry> registry,
      ObjectProvider<EntityAccess> access,
      ObjectProvider<EntityAliases> aliases,
      AppAccessPolicy apps) {
    this.time = time;
    this.queries = queries;
    this.repository = repository;
    this.store = store;
    this.analysis = analysis;
    this.fleet = fleet;
    this.catalog = catalog;
    this.registry = registry;
    this.access = access;
    this.aliases = aliases;
    this.apps = apps;
  }

  private DbmRepository repo() {
    DbmRepository r = repository.getIfAvailable();
    if (r == null) {
      throw new IllegalStateException("the DBM repository is not available");
    }
    return r;
  }

  static List<DbmAnalysisViews.Database> databases(DbmFleetScope.Resolved scope) {
    List<DbmAnalysisViews.Database> out = new ArrayList<>();
    for (EntityView v : scope.databases()) {
      out.add(
          new DbmAnalysisViews.Database(
              Long.toUnsignedString(v.id()), v.name(), scope.vendor(v.id())));
    }
    return out;
  }

  /** The first {@value #MAX_ANALYSIS_DATABASES} databases of a scope. */
  static DbmFleetScope.Resolved firstDatabases(DbmFleetScope.Resolved scope) {
    if (scope.databases().size() <= MAX_ANALYSIS_DATABASES) {
      return scope;
    }
    return new DbmFleetScope.Resolved(
        List.copyOf(scope.databases().subList(0, MAX_ANALYSIS_DATABASES)),
        true,
        scope.unmonitored(),
        scope.vendors());
  }

  // --- changes and events (2.1.4)
  // ------------------------------------------------------------------------

  /** A mutable event before its severity and type filters. */
  private record Ev(Instant ts, String id, DbmAnalysisViews.FleetEvent event) {}

  /**
   * The changes and events of the scope's databases in {@code [from, to)}: DBM events (role, plan
   * cost, RDS), setting changes, deadlocks, collection status changes, deploys of the calling
   * applications the caller may see and the alert transitions of database metric groups. Latest
   * first, filtered by type and severity, at most {@code limit} rows; the density band counts every
   * filtered event.
   */
  public DbmAnalysisViews.FleetEvents events(
      DbmFleetScope.Resolved scope,
      Instant from,
      Instant to,
      Set<String> types,
      Set<String> severities,
      int limit,
      ArgosPrincipal principal) {
    List<Long> ids = scope.ids();
    Map<Long, EntityView> byId = scope.byId();
    List<Ev> all = new ArrayList<>();
    if (!ids.isEmpty()) {
      boolean any = types.isEmpty();
      if (any
          || types.contains("role_change")
          || types.contains("plan_cost_change")
          || types.contains("aws_event")) {
        dbmEvents(scope, byId, ids, from, to, all);
      }
      if (any || types.contains("setting_change")) {
        settingEvents(scope, byId, ids, from, to, all);
      }
      if (any || types.contains("deadlock")) {
        deadlockEvents(scope, byId, ids, from, to, all);
      }
      if (any || types.contains("collection_status")) {
        statusEvents(scope, byId, ids, from, to, all);
      }
      if (any || types.contains("deploy")) {
        deployEvents(scope, byId, ids, from, to, principal, all);
      }
      if (any || types.contains("alert")) {
        alertEvents(scope, byId, ids, from, to, all);
      }
    }
    List<Ev> kept = new ArrayList<>();
    for (Ev e : all) {
      if (!types.isEmpty() && !types.contains(e.event().type())) {
        continue;
      }
      if (!severities.isEmpty() && !severities.contains(e.event().severity())) {
        continue;
      }
      kept.add(e);
    }
    kept.sort(Comparator.comparing(Ev::ts).reversed().thenComparing(Ev::id));
    long step = densityStep(from, to);
    Map<Long, int[]> buckets = new TreeMap<>();
    long origin = from.getEpochSecond();
    for (Ev e : kept) {
      long b = Math.floorDiv(e.ts().getEpochSecond() - origin, step);
      int[] c = buckets.computeIfAbsent(b, k -> new int[4]);
      c[0]++;
      c[1 + Math.max(0, SEVERITIES.indexOf(e.event().severity()))]++;
    }
    List<DbmAnalysisViews.Bucket> density = new ArrayList<>();
    buckets.forEach(
        (b, c) ->
            density.add(
                new DbmAnalysisViews.Bucket(
                    Instant.ofEpochSecond(origin + b * step), c[0], c[1], c[2], c[3])));
    List<DbmAnalysisViews.FleetEvent> items = new ArrayList<>();
    for (int i = 0; i < kept.size() && i < limit; i++) {
      items.add(kept.get(i).event());
    }
    return new DbmAnalysisViews.FleetEvents(
        items, step, density, kept.size(), ids.size(), scope.truncated());
  }

  /** Bucket width of the density band: whole minutes, at most {@value #MAX_BUCKETS} buckets. */
  static long densityStep(Instant from, Instant to) {
    long seconds = Math.max(60, Duration.between(from, to).toSeconds());
    long minutes = (seconds + 60L * MAX_BUCKETS - 1) / (60L * MAX_BUCKETS);
    return Math.max(1, minutes) * 60;
  }

  private static DbmAnalysisViews.FleetEvent event(
      String id,
      Instant ts,
      String type,
      String severity,
      long entity,
      Map<Long, EntityView> byId,
      DbmFleetScope.Resolved scope,
      @Nullable String signature,
      @Nullable String planSignature,
      @Nullable String previousPlanSignature,
      @Nullable Double costRatio,
      @Nullable String fromState,
      @Nullable String toState,
      @Nullable String setting,
      @Nullable String oldValue,
      @Nullable String newValue,
      @Nullable String deadlockId,
      @Nullable String category,
      @Nullable String text,
      @Nullable Integer appId,
      @Nullable String appName,
      @Nullable String version,
      @Nullable String ruleId,
      @Nullable String ruleName) {
    EntityView v = byId.get(entity);
    return new DbmAnalysisViews.FleetEvent(
        id,
        ts,
        type,
        severity,
        Long.toUnsignedString(entity),
        v == null ? Long.toUnsignedString(entity) : v.name(),
        scope.vendor(entity),
        signature,
        planSignature,
        previousPlanSignature,
        costRatio,
        fromState,
        toState,
        setting,
        oldValue,
        newValue,
        deadlockId,
        category,
        text,
        appId,
        appName,
        version,
        ruleId,
        ruleName);
  }

  /** The severity of an RDS event category. */
  static String awsSeverity(@Nullable String category) {
    String c = category == null ? "" : category.toLowerCase(Locale.ROOT);
    if (c.contains("failover") || c.contains("failure")) {
      return "critical";
    }
    if (c.contains("low storage") || c.contains("availability") || c.contains("recovery")) {
      return "warning";
    }
    return "info";
  }

  private void dbmEvents(
      DbmFleetScope.Resolved scope,
      Map<Long, EntityView> byId,
      List<Long> ids,
      Instant from,
      Instant to,
      List<Ev> out) {
    Set<Long> inScope = new HashSet<>(ids);
    for (DbmRepository.EventRow r : repo().events(ids, null, from, to, SOURCE_LIMIT)) {
      if (!inScope.contains(r.entityId())) {
        continue; // a member of a cluster in scope that is not itself in scope
      }
      String severity =
          switch (r.type()) {
            case "role_change" -> "critical";
            case "plan_cost_change" -> "warning";
            default -> awsSeverity(r.awsCategory());
          };
      out.add(
          new Ev(
              r.ts(),
              "dbm:" + r.id(),
              event(
                  "dbm:" + r.id(),
                  r.ts(),
                  r.type(),
                  severity,
                  r.entityId(),
                  byId,
                  scope,
                  r.querySignature() == null ? null : SqlSignatures.format(r.querySignature()),
                  r.planSignature() == null ? null : SqlSignatures.format(r.planSignature()),
                  r.previousPlanSignature() == null
                      ? null
                      : SqlSignatures.format(r.previousPlanSignature()),
                  r.costRatio(),
                  r.fromRole(),
                  r.toRole(),
                  null,
                  null,
                  null,
                  null,
                  r.awsCategory(),
                  r.awsMessage(),
                  null,
                  null,
                  null,
                  null,
                  null)));
    }
  }

  private void settingEvents(
      DbmFleetScope.Resolved scope,
      Map<Long, EntityView> byId,
      List<Long> ids,
      Instant from,
      Instant to,
      List<Ev> out) {
    DbmAnalysisRepository a = analysis.getIfAvailable();
    if (a == null) {
      return;
    }
    for (DbmAnalysisRepository.SettingChange c : a.settingChanges(ids, from, to, SOURCE_LIMIT)) {
      String id = "setting:" + c.id();
      out.add(
          new Ev(
              c.changedAt(),
              id,
              event(
                  id,
                  c.changedAt(),
                  "setting_change",
                  "info",
                  c.entityId(),
                  byId,
                  scope,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  c.name(),
                  c.oldValue(),
                  c.newValue(),
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null)));
    }
  }

  private void deadlockEvents(
      DbmFleetScope.Resolved scope,
      Map<Long, EntityView> byId,
      List<Long> ids,
      Instant from,
      Instant to,
      List<Ev> out) {
    QueryParams p =
        QueryParams.create()
            .uint64Array("entities", ids)
            .dateTime64("from", from)
            .dateTime64("to", to)
            .uint32("limit", SOURCE_LIMIT);
    for (QueryRow r : time.run("dbm/fleet_deadlocks", p)) {
      long entity = r.getLong("en");
      String deadlock = r.getString("id");
      Instant at = r.getInstant("at");
      String id = "deadlock:" + Long.toUnsignedString(entity) + ":" + deadlock;
      out.add(
          new Ev(
              at,
              id,
              event(
                  id,
                  at,
                  "deadlock",
                  "warning",
                  entity,
                  byId,
                  scope,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  deadlock,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null)));
    }
  }

  /** The status name of a worst-item code (0 to 3). */
  static String statusName(long code) {
    return code >= 0 && code < STATUS_NAMES.size() ? STATUS_NAMES.get((int) code) : "unknown";
  }

  private void statusEvents(
      DbmFleetScope.Resolved scope,
      Map<Long, EntityView> byId,
      List<Long> ids,
      Instant from,
      Instant to,
      List<Ev> out) {
    QueryParams p =
        QueryParams.create()
            .uint64Array("entities", ids)
            .dateTime("lookback", from.minus(Duration.ofHours(1)))
            .dateTime("from", from)
            .dateTime("to", to)
            .uint32("limit", SOURCE_LIMIT);
    for (QueryRow r : time.run("dbm/fleet_status_changes", p)) {
      long entity = r.getLong("en");
      Instant m = r.getInstant("m");
      String now = statusName(r.getLong("w"));
      String before = statusName(r.getLong("pw"));
      String severity = "critical".equals(now) || "unknown".equals(now) ? "warning" : "info";
      String id = "status:" + Long.toUnsignedString(entity) + ":" + m.getEpochSecond();
      out.add(
          new Ev(
              m,
              id,
              event(
                  id,
                  m,
                  "collection_status",
                  severity,
                  entity,
                  byId,
                  scope,
                  null,
                  null,
                  null,
                  null,
                  before,
                  now,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null)));
    }
  }

  /** The applications calling each database, as the caller may see them. */
  Map<Integer, List<Long>> callers(Collection<Long> ids, ArgosPrincipal principal) {
    Map<Integer, List<Long>> out = new LinkedHashMap<>();
    DbmRepository r = repo();
    for (long db : ids) {
      Set<Integer> appIds = new LinkedHashSet<>(queries.relatedApps(db));
      for (DbmRepository.LinkRow l : r.linksOfEntity(db, 5_000)) {
        appIds.add(l.appId());
      }
      for (int app : appIds) {
        if (apps.canSee(principal, app)) {
          out.computeIfAbsent(app, k -> new ArrayList<>()).add(db);
        }
      }
    }
    return out;
  }

  private void deployEvents(
      DbmFleetScope.Resolved scope,
      Map<Long, EntityView> byId,
      List<Long> ids,
      Instant from,
      Instant to,
      ArgosPrincipal principal,
      List<Ev> out) {
    CatalogRepository c = catalog.getIfAvailable();
    if (c == null) {
      return;
    }
    Map<Integer, List<Long>> callers = callers(ids, principal);
    Map<Integer, String> names = queries.appNames(callers.keySet());
    int read = 0;
    for (Map.Entry<Integer, List<Long>> e : callers.entrySet()) {
      if (read >= SOURCE_LIMIT) {
        break;
      }
      long db = e.getValue().get(0);
      for (CatalogRepository.EventRecord d :
          c.events(e.getKey(), from, to, List.of("deploy"), SOURCE_LIMIT - read)) {
        read++;
        String id = "deploy:" + d.id();
        out.add(
            new Ev(
                d.ts(),
                id,
                event(
                    id,
                    d.ts(),
                    "deploy",
                    "info",
                    db,
                    byId,
                    scope,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    d.title(),
                    e.getKey(),
                    names.get(e.getKey()),
                    d.version(),
                    null,
                    null)));
      }
    }
  }

  private void alertEvents(
      DbmFleetScope.Resolved scope,
      Map<Long, EntityView> byId,
      List<Long> ids,
      Instant from,
      Instant to,
      List<Ev> out) {
    DbmFleetRepository f = fleet.getIfAvailable();
    if (f == null) {
      return;
    }
    List<DbmFleetRepository.AlertTransition> transitions =
        f.alertTransitions(ids, from, to, SOURCE_LIMIT);
    Set<UUID> rules = new HashSet<>();
    transitions.forEach(t -> rules.add(t.ruleId()));
    DbmAnalysisRepository a = analysis.getIfAvailable();
    Map<UUID, String> ruleNames = a == null ? Map.of() : a.ruleNames(rules);
    Set<Long> inScope = new HashSet<>(ids);
    for (DbmFleetRepository.AlertTransition t : transitions) {
      if (!inScope.contains(t.entityId())) {
        continue;
      }
      String severity =
          "FIRING".equals(t.toState())
              ? ("critical".equals(t.severity()) ? "critical" : "warning")
              : "info";
      String id =
          "alert:"
              + t.ruleId()
              + ":"
              + Long.toUnsignedString(t.entityId())
              + ":"
              + t.ts().toEpochMilli()
              + ":"
              + t.toState();
      out.add(
          new Ev(
              t.ts(),
              id,
              event(
                  id,
                  t.ts(),
                  "alert",
                  severity,
                  t.entityId(),
                  byId,
                  scope,
                  null,
                  null,
                  null,
                  null,
                  null,
                  t.toState(),
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  null,
                  t.ruleId().toString(),
                  ruleNames.get(t.ruleId()))));
    }
  }

  // --- recommendations (2.1.6, 2.2)
  // ----------------------------------------------------------------------

  /** The stored recommendations of the scope's databases. */
  public DbmAnalysisViews.FleetRecommendations recommendations(
      DbmFleetScope.Resolved scope,
      Set<String> kinds,
      Set<String> severities,
      @Nullable Boolean open,
      int limit) {
    List<Long> ids = scope.ids();
    DbmRecommendationStore s = store.getIfAvailable();
    if (s == null || ids.isEmpty()) {
      return new DbmAnalysisViews.FleetRecommendations(
          List.of(), Map.of(), 0, ids.size(), ids.size(), scope.truncated());
    }
    List<DbmRecommendationStore.Row> rows =
        s.list(ids, new DbmRecommendationStore.Filter(kinds, severities, open), limit);
    Map<Long, Set<Long>> sigs = new HashMap<>();
    for (DbmRecommendationStore.Row r : rows) {
      if (r.signature() != null) {
        sigs.computeIfAbsent(r.entityId(), k -> new HashSet<>()).add(r.signature());
      }
    }
    Map<Long, Map<Long, DbmRepository.TextRow>> texts = new HashMap<>();
    sigs.forEach((entity, set) -> texts.put(entity, repo().texts(entity, set)));
    Map<Long, EntityView> byId = scope.byId();
    List<DbmAnalysisViews.FleetRecommendation> items = new ArrayList<>();
    for (DbmRecommendationStore.Row r : rows) {
      DbmRepository.TextRow t =
          r.signature() == null
              ? null
              : texts.getOrDefault(r.entityId(), Map.of()).get(r.signature());
      EntityView v = byId.get(r.entityId());
      items.add(
          new DbmAnalysisViews.FleetRecommendation(
              Long.toUnsignedString(r.entityId()),
              v == null ? Long.toUnsignedString(r.entityId()) : v.name(),
              scope.vendor(r.entityId()),
              r.kind(),
              r.severity(),
              blank(r.database()),
              blank(r.schema()),
              blank(r.table()),
              blank(r.index()),
              r.signature() == null ? null : SqlSignatures.format(r.signature()),
              t == null ? null : t.text(),
              r.detail(),
              r.firstSeen(),
              r.lastSeen(),
              r.open() ? "open" : "resolved",
              r.resolvedAt(),
              INCIDENT_KINDS.contains(r.kind())));
    }
    Map<Long, Instant> runs = s.runs(ids);
    return new DbmAnalysisViews.FleetRecommendations(
        items,
        s.openByKind(ids),
        runs.size(),
        ids.size() - runs.size(),
        ids.size(),
        scope.truncated());
  }

  /**
   * The recommendations of one database for its detail tab: open = what the last 24 hours show now
   * (the same computation as the monitor), each with the first and last seen times the monitor
   * stored (null when it has not stored it yet); resolved = the stored recommendations the monitor
   * no longer finds that this read does not find either (kept 90 days).
   *
   * @param state open, resolved or all
   */
  public List<DbmViews.Recommendation> detailRecommendations(
      long entity, Instant now, @Nullable HttpServletRequest request, String state) {
    DbmRecommendationStore s = store.getIfAvailable();
    Map<String, DbmRecommendationStore.Row> stored = new HashMap<>();
    if (s != null) {
      for (DbmRecommendationStore.Row r :
          s.list(List.of(entity), DbmRecommendationStore.Filter.all(), 5_000)) {
        stored.put(r.kind() + "\u0000" + r.targetKey(), r);
      }
    }
    List<DbmViews.Recommendation> out = new ArrayList<>();
    Set<String> live = new HashSet<>();
    if (!"resolved".equals(state)) {
      for (DbmViews.Recommendation rec : queries.recommendations(entity, now, request)) {
        String key =
            rec.kind()
                + "\u0000"
                + DbmRecommendationStore.targetKey(DbmRecommendationMonitor.key(rec));
        live.add(key);
        DbmRecommendationStore.Row row = stored.get(key);
        out.add(
            row != null && row.open()
                ? rec.withStored(row.firstSeen(), row.lastSeen(), "open", null)
                : rec);
      }
    } else {
      for (DbmViews.Recommendation rec : queries.recommendations(entity, now, request)) {
        live.add(
            rec.kind()
                + "\u0000"
                + DbmRecommendationStore.targetKey(DbmRecommendationMonitor.key(rec)));
      }
    }
    if (!"open".equals(state)) {
      Set<Long> sigs = new HashSet<>();
      List<DbmRecommendationStore.Row> resolved = new ArrayList<>();
      for (Map.Entry<String, DbmRecommendationStore.Row> e : stored.entrySet()) {
        DbmRecommendationStore.Row r = e.getValue();
        if (!r.open() && !live.contains(e.getKey())) {
          resolved.add(r);
          if (r.signature() != null) {
            sigs.add(r.signature());
          }
        }
      }
      resolved.sort(
          Comparator.comparing(
                  (DbmRecommendationStore.Row r) -> r.resolvedAt(),
                  Comparator.nullsLast(Comparator.reverseOrder()))
              .thenComparing(DbmRecommendationStore.Row::kind)
              .thenComparing(DbmRecommendationStore.Row::targetKey));
      Map<Long, DbmRepository.TextRow> texts =
          sigs.isEmpty() ? Map.of() : repo().texts(entity, sigs);
      for (DbmRecommendationStore.Row r : resolved) {
        DbmRepository.TextRow t = r.signature() == null ? null : texts.get(r.signature());
        out.add(
            new DbmViews.Recommendation(
                r.kind(),
                r.severity(),
                blank(r.database()),
                blank(r.schema()),
                blank(r.table()),
                blank(r.index()),
                r.signature() == null ? null : SqlSignatures.format(r.signature()),
                t == null ? null : t.text(),
                r.detail(),
                r.firstSeen(),
                r.lastSeen(),
                "resolved",
                r.resolvedAt()));
      }
    }
    return out;
  }

  private static @Nullable String blank(String s) {
    return s == null || s.isEmpty() ? null : s;
  }

  // --- analysis (2.1.5)
  // ---------------------------------------------------------------------------------

  /** A day summary (24 hours from {@code from}) of the scope's first ten databases. */
  public DbmAnalysisViews.DaySummary day(
      DbmFleetScope.Resolved all, Instant from, Instant to, @Nullable HttpServletRequest request) {
    DbmFleetScope.Resolved scope = firstDatabases(all);
    List<Long> ids = scope.ids();
    int hours = (int) Math.max(1, (Duration.between(from, to).toSeconds() + 3599) / 3600);
    List<Instant> starts = new ArrayList<>();
    for (int i = 0; i < hours; i++) {
      starts.add(from.plusSeconds(3600L * i));
    }
    Map<Long, Map<String, List<@Nullable Double>>> load = new LinkedHashMap<>();
    Map<Long, List<@Nullable Double>> blocked = new HashMap<>();
    Map<Long, List<@Nullable Double>> dbTime = new HashMap<>();
    Map<Long, List<@Nullable Long>> calls = new HashMap<>();
    for (long id : ids) {
      Map<String, List<@Nullable Double>> g = new LinkedHashMap<>();
      for (String w : DbmQueries.WAIT_GROUPS) {
        g.put(w, DbmQueries.nulls(hours));
      }
      load.put(id, g);
      blocked.put(id, DbmQueries.nulls(hours));
      dbTime.put(id, DbmQueries.nulls(hours));
      List<@Nullable Long> c = new ArrayList<>(hours);
      for (int i = 0; i < hours; i++) {
        c.add(null);
      }
      calls.put(id, c);
    }
    Instant now = time.now();
    Instant activityFrom = from;
    boolean exceeded = false;
    Instant oldest = now.minus(QuerySources.DBM_RAW);
    if (activityFrom.isBefore(oldest)) {
      activityFrom = oldest;
      exceeded = true;
    }
    if (!ids.isEmpty() && activityFrom.isBefore(to)) {
      QueryParams p =
          QueryParams.create()
              .uint64Array("entities", ids)
              .uint32("origin", from.getEpochSecond())
              .dateTime("from", activityFrom)
              .dateTime("to", to)
              .uint32("limit", (long) ids.size() * (hours + 1));
      for (QueryRow r : time.run("dbm/fleet_hourly_load", p)) {
        long en = r.getLong("en");
        int i = (int) r.getLong("i");
        long snaps = r.getLong("snaps");
        if (!load.containsKey(en) || i < 0 || i >= hours || snaps == 0) {
          continue;
        }
        for (String w : DbmQueries.WAIT_GROUPS) {
          load.get(en).get(w).set(i, r.getLong("g_" + w) / (double) snaps);
        }
        blocked.get(en).set(i, r.getLong("blocked_sum") / (double) snaps);
      }
    }
    if (!ids.isEmpty()) {
      SourcePlan plan = queries.plan(from, to, null, request);
      boolean hourly = plan.level() == TableLevel.HOUR;
      QueryParams p =
          QueryParams.create()
              .uint64Array("entities", ids)
              .uint32("origin", from.getEpochSecond())
              .dateTime(
                  "from",
                  hourly
                      ? from.truncatedTo(ChronoUnit.HOURS)
                      : from.truncatedTo(ChronoUnit.MINUTES))
              .dateTime("to", to)
              .uint32("limit", (long) ids.size() * (hours + 2));
      for (QueryRow r :
          time.run(hourly ? "dbm/fleet_hourly_stat_1h" : "dbm/fleet_hourly_stat_1m", p)) {
        long en = r.getLong("en");
        long i = r.getLong("i");
        if (!dbTime.containsKey(en) || i < 0 || i >= hours) {
          continue;
        }
        dbTime.get(en).set((int) i, r.getDouble("t"));
        calls.get(en).set((int) i, r.getLong("c"));
      }
    }
    List<DbmAnalysisViews.DayDatabase> series = new ArrayList<>();
    DbmAnalysisViews.DayPeak peak = null;
    for (long id : ids) {
      Map<String, List<@Nullable Double>> g = load.get(id);
      for (int i = 0; i < hours; i++) {
        double sum = 0;
        boolean any = false;
        for (String w : DbmQueries.WAIT_GROUPS) {
          Double v = g.get(w).get(i);
          if (v != null) {
            any = true;
            sum += v;
          }
        }
        if (any && (peak == null || sum > peak.load())) {
          peak = new DbmAnalysisViews.DayPeak(Long.toUnsignedString(id), starts.get(i), sum);
        }
      }
      series.add(
          new DbmAnalysisViews.DayDatabase(
              Long.toUnsignedString(id), g, blocked.get(id), dbTime.get(id), calls.get(id)));
    }
    return new DbmAnalysisViews.DaySummary(
        databases(scope), starts, series, peak, exceeded, scope.truncated());
  }

  /** The snapshot of {@code [from, to)} with the most blocked sessions. */
  public DbmAnalysisViews.MostBlocked mostBlocked(long entity, Instant from, Instant to) {
    Instant oldest = time.now().minus(QuerySources.DBM_RAW);
    if (!to.isAfter(oldest)) {
      return new DbmAnalysisViews.MostBlocked(null, true);
    }
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .dateTime("from", from.isBefore(oldest) ? oldest : from)
            .dateTime("to", to);
    for (QueryRow r : time.run("dbm/most_blocked", p)) {
      return new DbmAnalysisViews.MostBlocked(
          new DbmViews.Snapshot(
              r.getInstant("ts"),
              (int) r.getLong("sessions"),
              (int) r.getLong("active"),
              (int) r.getLong("blocked"),
              (int) r.getLong("idle_in_transaction"),
              r.getLong("truncated") != 0),
          from.isBefore(oldest));
    }
    return new DbmAnalysisViews.MostBlocked(null, from.isBefore(oldest));
  }

  /** The load of a range per database: active sessions per wait group, null without snapshots. */
  private Map<Long, Map<String, Double>> loadOf(List<Long> ids, Instant from, Instant to) {
    Map<Long, Map<String, Double>> out = new HashMap<>();
    if (ids.isEmpty() || !from.isBefore(to)) {
      return out;
    }
    QueryParams p =
        QueryParams.create()
            .uint64Array("entities", ids)
            .dateTime("from", from)
            .dateTime("to", to)
            .uint32("limit", ids.size());
    for (QueryRow r : time.run("dbm/summary_activity", p)) {
      long snaps = r.getLong("snaps");
      if (snaps == 0) {
        continue;
      }
      Map<String, Double> g = new LinkedHashMap<>();
      for (String w : DbmQueries.WAIT_GROUPS) {
        g.put(w, r.getLong("g_" + w) / (double) snaps);
      }
      out.put(r.getLong("en"), g);
    }
    return out;
  }

  /** The comparison of {@code [from, to)} with {@code [baseFrom, baseTo)}. */
  public DbmAnalysisViews.Compare compare(
      DbmFleetScope.Resolved all,
      Instant from,
      Instant to,
      Instant baseFrom,
      Instant baseTo,
      @Nullable HttpServletRequest request,
      ArgosPrincipal principal) {
    DbmFleetScope.Resolved scope = firstDatabases(all);
    List<Long> ids = scope.ids();
    Instant oldest = time.now().minus(QuerySources.DBM_RAW);
    boolean exceeded = from.isBefore(oldest) || baseFrom.isBefore(oldest);
    Map<Long, Map<String, Double>> curLoad = loadOf(ids, from.isBefore(oldest) ? oldest : from, to);
    Map<Long, Map<String, Double>> baseLoad =
        loadOf(ids, baseFrom.isBefore(oldest) ? oldest : baseFrom, baseTo);
    SourcePlan cur = queries.plan(from, to, null, request);
    SourcePlan base = queries.plan(baseFrom, baseTo, null, request);
    List<DbmAnalysisViews.LoadChange> load = new ArrayList<>();
    List<DbmAnalysisViews.QueryChange> changes = new ArrayList<>();
    Map<Integer, long[]> appCalls = new LinkedHashMap<>();
    Map<Integer, String> appNames = new HashMap<>();
    for (long id : ids) {
      DbmViews.Totals ct = queries.totals(id, cur);
      DbmViews.Totals bt = queries.totals(id, base);
      load.add(
          new DbmAnalysisViews.LoadChange(
              Long.toUnsignedString(id),
              curLoad.get(id),
              baseLoad.get(id),
              ct.totalTimeMs(),
              bt.totalTimeMs(),
              ct.calls(),
              bt.calls()));
      DbmQueries.StatFilter top =
          new DbmQueries.StatFilter(null, false, false, "", "", "total_time_ms", true, COMPARE_TOP);
      List<DbmQueries.Stat> cs = queries.stat(id, cur, top);
      List<DbmQueries.Stat> bs = queries.stat(id, base, top);
      Map<Long, DbmAnalysisViews.Period> cp = periods(cs);
      Map<Long, DbmAnalysisViews.Period> bp = periods(bs);
      // The queries of one period's top list that missed the other's: their numbers there.
      Set<Long> missingInBase = new LinkedHashSet<>(cp.keySet());
      missingInBase.removeAll(bp.keySet());
      Set<Long> missingInCur = new LinkedHashSet<>(bp.keySet());
      missingInCur.removeAll(cp.keySet());
      Map<Long, DbmAnalysisViews.Period> bExtra = outside(id, base, missingInBase);
      Map<Long, DbmAnalysisViews.Period> cExtra = outside(id, cur, missingInCur);
      Set<Long> sigs = new LinkedHashSet<>(cp.keySet());
      sigs.addAll(bp.keySet());
      Map<Long, DbmRepository.TextRow> texts = sigs.isEmpty() ? Map.of() : repo().texts(id, sigs);
      for (long sig : sigs) {
        DbmAnalysisViews.Period c = cp.containsKey(sig) ? cp.get(sig) : cExtra.get(sig);
        DbmAnalysisViews.Period b = bp.containsKey(sig) ? bp.get(sig) : bExtra.get(sig);
        DbmRepository.TextRow t = texts.get(sig);
        changes.add(change(id, sig, t == null ? null : t.text(), c, b));
      }
      for (DbmViews.CallingService s : queries.services(id, cur, principal)) {
        appCalls.computeIfAbsent(s.appId(), k -> new long[2])[0] += s.calls();
        appNames.putIfAbsent(s.appId(), s.appName());
      }
      for (DbmViews.CallingService s : queries.services(id, base, principal)) {
        appCalls.computeIfAbsent(s.appId(), k -> new long[2])[1] += s.calls();
        appNames.putIfAbsent(s.appId(), s.appName());
      }
    }
    changes.sort(
        Comparator.comparingDouble(
                (DbmAnalysisViews.QueryChange q) ->
                    q.current() == null ? -1 : q.current().totalTimeMs())
            .reversed()
            .thenComparingDouble(q -> q.base() == null ? 0 : -q.base().totalTimeMs())
            .thenComparing(DbmAnalysisViews.QueryChange::entityId)
            .thenComparing(DbmAnalysisViews.QueryChange::signature));
    List<DbmAnalysisViews.AppChange> appRows = new ArrayList<>();
    appCalls.forEach(
        (app, c) ->
            appRows.add(
                new DbmAnalysisViews.AppChange(
                    app, appNames.get(app), c[0], c[1], ratio((double) c[0], (double) c[1]))));
    appRows.sort(
        Comparator.comparingLong(DbmAnalysisViews.AppChange::currentCalls)
            .reversed()
            .thenComparingInt(DbmAnalysisViews.AppChange::appId));
    return new DbmAnalysisViews.Compare(
        databases(scope), baseFrom, baseTo, load, changes, appRows, exceeded, scope.truncated());
  }

  private static Map<Long, DbmAnalysisViews.Period> periods(List<DbmQueries.Stat> stats) {
    Map<Long, DbmAnalysisViews.Period> out = new LinkedHashMap<>();
    int rank = 0;
    for (DbmQueries.Stat s : stats) {
      if (s.signature() == 0) {
        continue; // the other-queries row
      }
      rank++;
      out.put(
          s.signature(),
          new DbmAnalysisViews.Period(rank, s.calls(), s.totalTimeMs(), s.avgMs(), s.rows()));
    }
    return out;
  }

  /** The numbers of queries outside a period's top list (rank 0: not ranked). */
  private Map<Long, DbmAnalysisViews.Period> outside(
      long entity, SourcePlan plan, Collection<Long> sigs) {
    Map<Long, DbmAnalysisViews.Period> out = new HashMap<>();
    if (sigs.isEmpty()) {
      return out;
    }
    for (DbmQueries.Stat s :
        queries.stat(
            entity,
            plan,
            new DbmQueries.StatFilter(
                List.copyOf(sigs), false, false, "", "", "total_time_ms", true, sigs.size()))) {
      if (s.calls() > 0 || s.totalTimeMs() > 0) {
        out.put(
            s.signature(),
            new DbmAnalysisViews.Period(0, s.calls(), s.totalTimeMs(), s.avgMs(), s.rows()));
      }
    }
    return out;
  }

  static DbmAnalysisViews.QueryChange change(
      long entity,
      long sig,
      @Nullable String text,
      DbmAnalysisViews.@Nullable Period c,
      DbmAnalysisViews.@Nullable Period b) {
    String kind;
    Integer delta = null;
    if (c == null || (c.calls() == 0 && c.totalTimeMs() == 0)) {
      kind = "gone";
    } else if (b == null || (b.calls() == 0 && b.totalTimeMs() == 0)) {
      kind = "new";
    } else if (c.rank() > 0 && b.rank() > 0) {
      delta = b.rank() - c.rank();
      kind = delta > 0 ? "up" : delta < 0 ? "down" : "same";
    } else if (c.rank() > 0) {
      kind = "up"; // entered the top list
    } else {
      kind = "down"; // left the top list
    }
    return new DbmAnalysisViews.QueryChange(
        Long.toUnsignedString(entity),
        SqlSignatures.format(sig),
        text,
        c,
        b,
        kind,
        delta,
        c == null || b == null ? null : ratio(c.totalTimeMs(), b.totalTimeMs()),
        c == null || b == null || c.avgMs() == null || b.avgMs() == null
            ? null
            : ratio(c.avgMs(), b.avgMs()),
        c == null || b == null ? null : ratio((double) c.calls(), (double) b.calls()));
  }

  static @Nullable Double ratio(double current, double base) {
    return base <= 0 ? null : current / base;
  }

  /** The queries of the scope whose plan changed in {@code [from, to)}, latest change first. */
  public DbmAnalysisViews.PlanChanges planChanges(
      DbmFleetScope.Resolved scope, Instant from, Instant to, int limit) {
    List<Long> ids = scope.ids();
    if (ids.isEmpty()) {
      return new DbmAnalysisViews.PlanChanges(List.of(), 0, scope.truncated());
    }
    QueryParams p =
        QueryParams.create()
            .uint64Array("entities", ids)
            .dateTime("lookback", from.minus(PLAN_LOOKBACK))
            .dateTime("from", from)
            .dateTime("to", to)
            .uint32("limit", PLAN_ROWS);
    record Plan(
        long ps, Instant first, Instant last, @Nullable Double cost, @Nullable Double rows) {}
    Map<String, List<Plan>> byQuery = new LinkedHashMap<>();
    for (QueryRow r : time.run("dbm/fleet_plan_changes", p)) {
      String key = r.getUInt64("en") + ":" + r.getUInt64("s");
      byQuery
          .computeIfAbsent(key, k -> new ArrayList<>())
          .add(
              new Plan(
                  r.getLong("ps"),
                  r.getInstant("first_seen"),
                  r.getInstant("last_seen"),
                  finite(r.getDoubleOrNull("cost")),
                  finite(r.getDoubleOrNull("est_rows"))));
    }
    record Change(long entity, long sig, Instant at, Plan after, Plan before) {}
    List<Change> found = new ArrayList<>();
    for (Map.Entry<String, List<Plan>> e : byQuery.entrySet()) {
      List<Plan> plans = e.getValue(); // by first seen
      for (int i = plans.size() - 1; i >= 1; i--) {
        Plan after = plans.get(i);
        if (after.first().isBefore(from) || !after.first().isBefore(to)) {
          continue;
        }
        // The plan before: the one last seen most recently before this one began.
        Plan before = null;
        for (int j = 0; j < i; j++) {
          Plan c = plans.get(j);
          if (!c.first().isAfter(after.first())
              && (before == null || c.last().isAfter(before.last()))) {
            before = c;
          }
        }
        if (before != null) {
          String[] parts = e.getKey().split(":", -1);
          found.add(
              new Change(
                  Long.parseUnsignedLong(parts[0]),
                  Long.parseUnsignedLong(parts[1]),
                  after.first(),
                  after,
                  before));
          break; // the latest change of the query
        }
      }
    }
    found.sort(
        Comparator.comparing(Change::at)
            .reversed()
            .thenComparingLong(Change::entity)
            .thenComparingLong(Change::sig));
    List<Change> kept = found.size() > limit ? found.subList(0, limit) : found;
    Map<String, long[]> before = new HashMap<>();
    Map<String, double[]> beforeTime = new HashMap<>();
    if (!kept.isEmpty()) {
      List<Long> entities = new ArrayList<>();
      List<Long> sigs = new ArrayList<>();
      List<String> keys = new ArrayList<>();
      List<Long> changes = new ArrayList<>();
      Instant min = to;
      for (Change c : kept) {
        entities.add(c.entity());
        sigs.add(c.sig());
        keys.add(Long.toUnsignedString(c.entity()) + ":" + Long.toUnsignedString(c.sig()));
        changes.add(c.at().getEpochSecond());
        if (c.at().minus(PLAN_WINDOW).isBefore(min)) {
          min = c.at().minus(PLAN_WINDOW);
        }
      }
      QueryParams q =
          QueryParams.create()
              .uint64Array("entities", new ArrayList<>(new LinkedHashSet<>(entities)))
              .uint64Array("sigs", new ArrayList<>(new LinkedHashSet<>(sigs)))
              .stringArray("keys", keys)
              .int64Array("changes", changes.stream().mapToLong(Long::longValue).toArray())
              .dateTime("from", min.truncatedTo(ChronoUnit.MINUTES))
              .dateTime("to", to.plus(PLAN_WINDOW))
              .uint32("window", PLAN_WINDOW.toSeconds())
              .uint32("limit", kept.size());
      for (QueryRow r : time.run("dbm/plan_change_stats", q)) {
        String key = r.getUInt64("en") + ":" + r.getUInt64("s");
        before.put(
            key,
            new long[] {
              r.getLong("c_before"),
              r.getLong("r_before"),
              r.getLong("c_after"),
              r.getLong("r_after")
            });
        beforeTime.put(key, new double[] {r.getDouble("t_before"), r.getDouble("t_after")});
      }
    }
    Map<Long, Set<Long>> textSigs = new HashMap<>();
    kept.forEach(c -> textSigs.computeIfAbsent(c.entity(), k -> new HashSet<>()).add(c.sig()));
    Map<Long, Map<Long, DbmRepository.TextRow>> texts = new HashMap<>();
    textSigs.forEach((entity, set) -> texts.put(entity, repo().texts(entity, set)));
    Map<Long, EntityView> byId = scope.byId();
    List<DbmAnalysisViews.PlanChange> items = new ArrayList<>();
    for (Change c : kept) {
      String key = Long.toUnsignedString(c.entity()) + ":" + Long.toUnsignedString(c.sig());
      long[] n = before.getOrDefault(key, new long[4]);
      double[] t = beforeTime.getOrDefault(key, new double[2]);
      DbmAnalysisViews.PlanSide b =
          new DbmAnalysisViews.PlanSide(
              n[0] == 0 ? null : t[0] / n[0], n[0], n[1], c.before().cost(), c.before().rows());
      DbmAnalysisViews.PlanSide a =
          new DbmAnalysisViews.PlanSide(
              n[2] == 0 ? null : t[1] / n[2], n[2], n[3], c.after().cost(), c.after().rows());
      DbmRepository.TextRow text = texts.getOrDefault(c.entity(), Map.of()).get(c.sig());
      EntityView v = byId.get(c.entity());
      items.add(
          new DbmAnalysisViews.PlanChange(
              Long.toUnsignedString(c.entity()),
              v == null ? Long.toUnsignedString(c.entity()) : v.name(),
              scope.vendor(c.entity()),
              SqlSignatures.format(c.sig()),
              text == null ? null : text.text(),
              c.at(),
              SqlSignatures.format(c.after().ps()),
              SqlSignatures.format(c.before().ps()),
              b,
              a,
              a.cost() == null || b.cost() == null ? null : ratio(a.cost(), b.cost()),
              a.avgMs() == null || b.avgMs() == null ? null : ratio(a.avgMs(), b.avgMs())));
    }
    return new DbmAnalysisViews.PlanChanges(items, ids.size(), scope.truncated());
  }

  private static @Nullable Double finite(@Nullable Double d) {
    return d == null || !Double.isFinite(d) ? null : d;
  }

  // --- database detail additions (2.2, 2.3)
  // ------------------------------------------------------------

  /** The previous period of the same length before {@code [from, to)} for the given queries. */
  public DbmAnalysisViews.PreviousPeriod previous(
      long entity,
      Instant from,
      Instant to,
      Collection<Long> signatures,
      @Nullable HttpServletRequest request) {
    Duration length = Duration.between(from, to);
    Instant pFrom = from.minus(length);
    SourcePlan plan = queries.plan(pFrom, from, null, request);
    DbmViews.Totals totals = queries.totals(entity, plan);
    List<DbmAnalysisViews.PreviousQuery> rows = new ArrayList<>();
    if (!signatures.isEmpty()) {
      for (DbmQueries.Stat s :
          queries.stat(
              entity,
              plan,
              new DbmQueries.StatFilter(
                  List.copyOf(signatures),
                  false,
                  false,
                  "",
                  "",
                  "total_time_ms",
                  true,
                  signatures.size()))) {
        rows.add(
            new DbmAnalysisViews.PreviousQuery(
                SqlSignatures.format(s.signature()),
                s.calls(),
                s.totalTimeMs(),
                s.avgMs(),
                s.rows()));
      }
    }
    return new DbmAnalysisViews.PreviousPeriod(
        pFrom, from, totals.totalTimeMs(), totals.calls(), rows);
  }

  /** The blocking history of one query in {@code [from, to)}. */
  public DbmAnalysisViews.QueryBlocking queryBlocking(
      long entity, long signature, Instant from, Instant to) {
    Instant oldest = time.now().minus(QuerySources.DBM_RAW);
    boolean exceeded = from.isBefore(oldest);
    Instant f = exceeded ? oldest : from;
    List<QueryRow> rows = new ArrayList<>();
    if (f.isBefore(to)) {
      QueryParams p =
          QueryParams.create()
              .uint64("entity", entity)
              .uint64("sig", signature)
              .dateTime("from", f)
              .dateTime("to", to)
              .uint32("limit", BLOCKING_ROWS);
      for (QueryRow r : time.run("dbm/query_blocking", p)) {
        rows.add(r);
      }
    }
    // The other side: the blocking rows of the same snapshots.
    Map<Long, List<QueryRow>> others = new HashMap<>();
    if (!rows.isEmpty()) {
      Set<Long> times = new LinkedHashSet<>();
      Instant first = to;
      for (QueryRow r : rows) {
        Instant ts = r.getInstant("ts");
        times.add(ts.getEpochSecond());
        if (ts.isBefore(first)) {
          first = ts;
        }
      }
      QueryParams p =
          QueryParams.create()
              .uint64("entity", entity)
              .dateTime("from", first)
              .dateTime("to", to)
              .uint64Array("times", new ArrayList<>(times))
              .uint32("limit", BLOCKING_ROWS * 10L);
      for (QueryRow r : time.run("dbm/blocking_counterparts", p)) {
        others.computeIfAbsent(r.getInstant("ts").getEpochSecond(), k -> new ArrayList<>()).add(r);
      }
    }
    long bSamples = 0;
    long gSamples = 0;
    Set<Long> bMinutes = new HashSet<>();
    Set<Long> gMinutes = new HashSet<>();
    Long bMax = null;
    Long gMax = null;
    int gMaxBlocked = 0;
    Instant bLast = null;
    Instant gLast = null;
    record Key(long sig, String role) {}
    Map<Key, long[]> counts = new LinkedHashMap<>();
    Map<Key, Instant> lastSeen = new HashMap<>();
    List<DbmAnalysisViews.Episode> episodes = new ArrayList<>();
    for (QueryRow r : rows) {
      Instant ts = r.getInstant("ts");
      String session = r.getString("session_id");
      List<String> blockedBy = r.getStringList("blocked_by");
      int blocking = (int) r.getLong("blocking_count");
      long state = r.getLong("state_elapsed_ms");
      long statement = r.getLong("statement_elapsed_ms");
      Long wait =
          state >= 0 ? Long.valueOf(state) : statement >= 0 ? Long.valueOf(statement) : null;
      List<QueryRow> at = others.getOrDefault(ts.getEpochSecond(), List.of());
      if (!blockedBy.isEmpty()) {
        bSamples++;
        bMinutes.add(ts.getEpochSecond() / 60);
        if (wait != null && (bMax == null || wait > bMax)) {
          bMax = wait;
        }
        if (bLast == null || ts.isAfter(bLast)) {
          bLast = ts;
        }
        Set<String> blockers = new LinkedHashSet<>(blockedBy);
        List<String> otherSigs = new ArrayList<>();
        for (QueryRow o : at) {
          if (blockers.contains(o.getString("session_id"))) {
            long s = o.getLong("s");
            Key k = new Key(s, "blocker");
            counts.computeIfAbsent(k, x -> new long[1])[0]++;
            lastSeen.merge(k, ts, (x, y) -> x.isAfter(y) ? x : y);
            if (s != 0) {
              otherSigs.add(SqlSignatures.format(s));
            }
          }
        }
        if (episodes.size() < MAX_EPISODES) {
          episodes.add(
              new DbmAnalysisViews.Episode(
                  ts,
                  "blocked",
                  session,
                  List.copyOf(blockers),
                  otherSigs,
                  wait,
                  r.getString("wait_event").isEmpty() ? null : r.getString("wait_event"),
                  blocking));
        }
      }
      if (blocking > 0) {
        gSamples++;
        gMinutes.add(ts.getEpochSecond() / 60);
        if (statement >= 0 && (gMax == null || statement > gMax)) {
          gMax = statement;
        }
        gMaxBlocked = Math.max(gMaxBlocked, blocking);
        if (gLast == null || ts.isAfter(gLast)) {
          gLast = ts;
        }
        List<String> waiting = new ArrayList<>();
        List<String> otherSigs = new ArrayList<>();
        for (QueryRow o : at) {
          if (o.getStringList("blocked_by").contains(session)) {
            waiting.add(o.getString("session_id"));
            long s = o.getLong("s");
            Key k = new Key(s, "blocked");
            counts.computeIfAbsent(k, x -> new long[1])[0]++;
            lastSeen.merge(k, ts, (x, y) -> x.isAfter(y) ? x : y);
            if (s != 0) {
              otherSigs.add(SqlSignatures.format(s));
            }
          }
        }
        if (episodes.size() < MAX_EPISODES) {
          episodes.add(
              new DbmAnalysisViews.Episode(
                  ts,
                  "blocking",
                  session,
                  waiting,
                  otherSigs,
                  statement >= 0 ? statement : null,
                  null,
                  blocking));
        }
      }
    }
    Set<Long> sigs = new HashSet<>();
    counts
        .keySet()
        .forEach(
            k -> {
              if (k.sig() != 0) {
                sigs.add(k.sig());
              }
            });
    Map<Long, DbmRepository.TextRow> texts = sigs.isEmpty() ? Map.of() : repo().texts(entity, sigs);
    List<DbmAnalysisViews.Counterpart> counterparts = new ArrayList<>();
    counts.forEach(
        (k, c) -> {
          DbmRepository.TextRow t = texts.get(k.sig());
          counterparts.add(
              new DbmAnalysisViews.Counterpart(
                  k.sig() == 0 ? null : SqlSignatures.format(k.sig()),
                  t == null ? null : t.text(),
                  k.role(),
                  c[0],
                  lastSeen.get(k)));
        });
    counterparts.sort(
        Comparator.comparingLong(DbmAnalysisViews.Counterpart::samples)
            .reversed()
            .thenComparing(DbmAnalysisViews.Counterpart::role)
            .thenComparing(c -> c.signature() == null ? "" : c.signature()));
    return new DbmAnalysisViews.QueryBlocking(
        new DbmAnalysisViews.BlockingSide(bSamples, bMinutes.size(), bMax, 0, bLast),
        new DbmAnalysisViews.BlockingSide(gSamples, gMinutes.size(), gMax, gMaxBlocked, gLast),
        counterparts.size() > 50 ? List.copyOf(counterparts.subList(0, 50)) : counterparts,
        episodes,
        exceeded);
  }

  /** The same session around {@code at}, its blockers and the sessions it blocks. */
  public DbmAnalysisViews.SessionAround sessionAround(
      long entity, String sessionId, Instant at, ArgosPrincipal principal) {
    Instant oldest = time.now().minus(QuerySources.DBM_RAW);
    if (at.isBefore(oldest)) {
      return new DbmAnalysisViews.SessionAround(
          sessionId, at, null, List.of(), List.of(), List.of(), true);
    }
    QueryParams p =
        QueryParams.create()
            .uint64("entity", entity)
            .string("session", sessionId)
            .dateTime("from", at.minus(AROUND))
            .dateTime("to", at.plus(AROUND).plusSeconds(1))
            .uint32("limit", 200);
    List<QueryRow> rows = new ArrayList<>();
    for (QueryRow r : time.run("dbm/session_rows", p)) {
      rows.add(r);
    }
    List<DbmViews.Sample> samples = queries.samples(entity, rows, null, Map.of());
    DbmViews.Activity activity = queries.activity(entity, at.plusSeconds(1), principal);
    Map<String, DbmViews.Sample> byId = new HashMap<>();
    for (DbmViews.Sample s : activity.sessions()) {
      byId.put(s.sessionId(), s);
    }
    List<DbmViews.Sample> blockers = new ArrayList<>();
    DbmViews.Sample self = byId.get(sessionId);
    Set<String> seen = new HashSet<>();
    seen.add(sessionId);
    DbmViews.Sample cur = self;
    while (cur != null && blockers.size() < 32) {
      DbmViews.Sample next = null;
      for (String b : cur.blockedBy()) {
        if (seen.add(b) && byId.containsKey(b)) {
          next = byId.get(b);
          blockers.add(next);
          break;
        }
      }
      cur = next;
    }
    List<DbmAnalysisViews.BlockedSession> blocked = new ArrayList<>();
    Map<String, List<DbmViews.Sample>> waiting = new HashMap<>();
    for (DbmViews.Sample s : activity.sessions()) {
      for (String b : s.blockedBy()) {
        waiting.computeIfAbsent(b, k -> new ArrayList<>()).add(s);
      }
    }
    Set<String> done = new HashSet<>();
    done.add(sessionId);
    List<String> frontier = List.of(sessionId);
    for (int depth = 1; depth <= 32 && !frontier.isEmpty() && blocked.size() < 500; depth++) {
      List<String> next = new ArrayList<>();
      for (String id : frontier) {
        for (DbmViews.Sample w : waiting.getOrDefault(id, List.of())) {
          if (done.add(w.sessionId())) {
            blocked.add(new DbmAnalysisViews.BlockedSession(depth, w));
            next.add(w.sessionId());
          }
        }
      }
      frontier = next;
    }
    return new DbmAnalysisViews.SessionAround(
        sessionId,
        at,
        activity.snapshot() == null ? null : activity.snapshot().ts(),
        samples,
        blockers,
        blocked,
        false);
  }

  /** The connection pools and JDBC issues of the applications calling a database. */
  public List<DbmAnalysisViews.CallingJdbc> callingJdbc(
      long entity, Instant from, Instant to, ArgosPrincipal principal) {
    Map<Integer, List<Long>> callers = callers(List.of(entity), principal);
    if (callers.isEmpty()) {
      return List.of();
    }
    List<Integer> appIds = new ArrayList<>(callers.keySet());
    Map<Integer, String> names = queries.appNames(appIds);
    Map<Integer, List<DbmAnalysisViews.Pool>> pools = new HashMap<>();
    QueryParams p =
        QueryParams.create()
            .int64Array("apps", appIds.stream().mapToLong(Integer::longValue).toArray())
            .dateTime("from", from.truncatedTo(ChronoUnit.MINUTES))
            .dateTime("to", to)
            .uint32("limit", 2_000);
    for (QueryRow r : time.run("dbm/jdbc_pools", p)) {
      double activeN = r.getDouble("active_n");
      double idleN = r.getDouble("idle_n");
      Double activeAvg = activeN > 0 ? r.getDouble("active_sum") / activeN : null;
      Double activeMax = activeN > 0 ? finite(r.getDouble("active_max")) : null;
      Double max = finite(r.getDoubleOrNull("pool_max"));
      if (max != null && max <= 0) {
        max = null;
      }
      Double waiting = finite(r.getDoubleOrNull("waiting_max"));
      pools
          .computeIfAbsent((int) r.getLong("app"), k -> new ArrayList<>())
          .add(
              new DbmAnalysisViews.Pool(
                  r.getString("pool"),
                  (int) r.getLong("instances"),
                  activeAvg,
                  activeMax,
                  idleN > 0 ? r.getDouble("idle_sum") / idleN : null,
                  max,
                  activeMax == null || max == null ? null : Math.min(1.0, activeMax / max),
                  waiting,
                  r.getDouble("wait_count"),
                  r.getDouble("wait_seconds")));
    }
    Instant issuesFrom = to.minus(ISSUE_RANGE).isAfter(from) ? to.minus(ISSUE_RANGE) : from;
    List<DbmAnalysisViews.CallingJdbc> out = new ArrayList<>();
    for (int app : appIds) {
      QueryParams q =
          QueryParams.create()
              .uint32("app", app)
              .dateTime64("from", issuesFrom)
              .dateTime64("to", to)
              .int64Array("instances");
      Map<String, Long> byKind = new LinkedHashMap<>();
      long total = 0;
      for (QueryRow r : time.run("jdbc/totals", q)) {
        for (int k = 1; k <= JdbcIssueKinds.MAX_KIND; k++) {
          long n = r.getLong("k" + k);
          byKind.put(JdbcIssueKinds.name(k), n);
          total += n;
        }
      }
      out.add(
          new DbmAnalysisViews.CallingJdbc(
              app,
              names.get(app),
              pools.getOrDefault(app, List.of()),
              new DbmAnalysisViews.Issues(total, byKind, issuesFrom, to)));
    }
    out.sort(
        Comparator.comparingLong((DbmAnalysisViews.CallingJdbc c) -> -c.issues().total())
            .thenComparingInt(DbmAnalysisViews.CallingJdbc::appId));
    return out;
  }

  // --- APM to DB (2.4)
  // ----------------------------------------------------------------------------------

  /**
   * The database sessions of a running transaction in SQL (docs/21 section 4): the database is the
   * transaction's step target (its JDBC URL as a DB_TARGET, C-319), else the database its SQL links
   * to ({@code dbm_apm_links}); the sessions are those of the database's latest snapshot (at most
   * 60 seconds old) whose program or application name is the application's name, or whose statement
   * is the one linked to the transaction's SQL.
   */
  public DbmAnalysisViews.ActiveDbSessions activeDbSessions(
      AgentSession session, ActiveTransaction tx, DictionaryNames names, ArgosPrincipal principal) {
    String state = ActiveItems.state(tx.getState());
    if (!"SQL".equals(state) && !"FETCH".equals(state)) {
      return empty("not_sql");
    }
    int appId = session.appId();
    long sqlId = tx.getStateNameId();
    Long entity = null;
    Long signature = null;
    if (tx.getStepTargetId() != 0) {
      String target = names.name(appId, DictionaryNames.Kind.DB_TARGET, tx.getStepTargetId());
      EntityAliases a = aliases.getIfAvailable();
      if (target != null && a != null) {
        var parsed = DbTargets.parse(target, () -> null);
        if (parsed.isPresent()) {
          entity = a.resolve(EntityKind.DATABASE, parsed.get().identityKey());
        }
      }
    }
    if (sqlId != 0) {
      for (DbmRepository.LinkRow l : repo().linksOfApp(appId, List.of(sqlId))) {
        if (entity == null) {
          entity = l.entityId();
        }
        if (entity == l.entityId()) {
          signature = l.signature();
          break;
        }
      }
    }
    if (entity == null) {
      return empty("no_database");
    }
    EntityRegistry r = registry.getIfAvailable();
    EntityView db = r == null ? null : r.find(entity).orElse(null);
    EntityAccess acc = access.getIfAvailable();
    if (db == null
        || db.kind() != EntityKind.DATABASE
        || (acc != null && !acc.canSee(principal, entity))) {
      return empty("no_database"); // a hidden database is an unknown one (SEC-134)
    }
    String id = Long.toUnsignedString(entity);
    String engine = DbmFleetScope.vendorOf(db.identityKey());
    Instant now = time.now();
    DbmViews.Activity activity = queries.activity(entity, now, principal);
    if (activity.snapshot() == null) {
      boolean monitored = queries.latestSnapshot(entity, now) != null;
      return new DbmAnalysisViews.ActiveDbSessions(
          monitored ? "no_snapshot" : "not_monitored",
          id,
          db.name(),
          engine,
          null,
          signature == null ? null : SqlSignatures.format(signature),
          List.of());
    }
    Instant ts = activity.snapshot().ts();
    String sig = signature == null ? null : SqlSignatures.format(signature);
    if (ts.isBefore(now.minus(ACTIVE_SNAPSHOT_AGE))) {
      return new DbmAnalysisViews.ActiveDbSessions(
          "no_snapshot", id, db.name(), engine, ts, sig, List.of());
    }
    String appName = session.app().name().toLowerCase(Locale.ROOT);
    List<DbmAnalysisViews.MatchedSession> matched = new ArrayList<>();
    for (DbmViews.Sample s : activity.sessions()) {
      boolean byApp =
          s.application() != null
              && !s.application().isEmpty()
              && s.application().toLowerCase(Locale.ROOT).equals(appName);
      boolean bySig = sig != null && sig.equals(s.signature());
      if (byApp || bySig) {
        matched.add(
            new DbmAnalysisViews.MatchedSession(
                byApp && bySig ? "both" : bySig ? "signature" : "application", s));
      }
    }
    long stepMs = Integer.toUnsignedLong(tx.getStepElapsedMs());
    matched.sort(
        Comparator.comparingInt(
                (DbmAnalysisViews.MatchedSession m) ->
                    switch (m.match()) {
                      case "both" -> 0;
                      case "signature" -> 1;
                      default -> 2;
                    })
            .thenComparingLong(
                m ->
                    m.session().statementElapsedMs() == null
                        ? Long.MAX_VALUE
                        : Math.abs(m.session().statementElapsedMs() - stepMs))
            .thenComparing(m -> m.session().sessionId()));
    return new DbmAnalysisViews.ActiveDbSessions(
        matched.isEmpty() ? "no_match" : "ok",
        id,
        db.name(),
        engine,
        ts,
        sig,
        matched.size() > MAX_MATCHED ? List.copyOf(matched.subList(0, MAX_MATCHED)) : matched);
  }

  private static DbmAnalysisViews.ActiveDbSessions empty(String status) {
    return new DbmAnalysisViews.ActiveDbSessions(status, null, null, null, null, null, List.of());
  }
}
