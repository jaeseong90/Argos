/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import io.argos.server.api.dashboard.TimeQueries;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.dbm.text.SqlSignatures;
import io.argos.server.entity.api.EntityAccess;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.argos.server.incident.IncidentTimeline;
import io.argos.server.storage.postgres.dbm.DbmAnalysisRepository;
import io.argos.server.storage.postgres.dbm.DbmFleetRepository;
import io.argos.server.storage.postgres.dbm.DbmRepository;
import io.argos.server.storage.query.QueryParams;
import io.argos.server.storage.query.QueryRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * The database rows of an incident timeline (docs/26 section 2.4, ADR-0011 C-326): for the
 * databases the incident's applications call and the databases its linked alerts name, as far as
 * the caller may see them (at most {@value #MAX_DATABASES}), the replication role changes, plan
 * cost changes and RDS events, setting changes, deadlocks and the alert transitions of database
 * metric groups in the timeline window. Each row has type {@code database}, the kind of change, the
 * database's name as title (untrusted) and only ids, enum values and numbers in its detail.
 */
@Component
public class DbmIncidentTimeline {

  /** The timeline type of these rows. */
  public static final String TYPE = "database";

  /** Databases of one incident at most. */
  public static final int MAX_DATABASES = 20;

  /** Rows of one incident at most. */
  public static final int MAX_ROWS = 500;

  private final DbmFleetScope scope;
  private final TimeQueries time;
  private final ObjectProvider<DbmRepository> repository;
  private final ObjectProvider<DbmAnalysisRepository> analysis;
  private final ObjectProvider<DbmFleetRepository> fleet;
  private final ObjectProvider<EntityRegistry> registry;
  private final ObjectProvider<EntityAccess> access;

  public DbmIncidentTimeline(
      DbmFleetScope scope,
      TimeQueries time,
      ObjectProvider<DbmRepository> repository,
      ObjectProvider<DbmAnalysisRepository> analysis,
      ObjectProvider<DbmFleetRepository> fleet,
      ObjectProvider<EntityRegistry> registry,
      ObjectProvider<EntityAccess> access) {
    this.scope = scope;
    this.time = time;
    this.repository = repository;
    this.analysis = analysis;
    this.fleet = fleet;
    this.registry = registry;
    this.access = access;
  }

  /**
   * The rows.
   *
   * @param principal the caller
   * @param incident the incident
   * @param appIds the incident's applications the caller may see
   * @param from the window start
   * @param to the window end
   * @param existing the rows already in the timeline (an alert transition already there, as a
   *     linked alert, is not repeated)
   * @return the rows, oldest first, and whether a source was cut
   */
  public Result rows(
      ArgosPrincipal principal,
      UUID incident,
      Collection<Integer> appIds,
      Instant from,
      Instant to,
      List<IncidentTimeline.Entry> existing) {
    Map<Long, EntityView> dbs = databases(principal, incident, appIds);
    if (dbs.isEmpty()) {
      return new Result(List.of(), false);
    }
    List<Long> ids = new ArrayList<>(dbs.keySet());
    List<IncidentTimeline.Entry> out = new ArrayList<>();
    boolean cut = false;
    DbmRepository r = repository.getIfAvailable();
    if (r != null) {
      Set<Long> in = new HashSet<>(ids);
      List<DbmRepository.EventRow> events = r.events(ids, null, from, to, MAX_ROWS);
      cut |= events.size() >= MAX_ROWS;
      for (DbmRepository.EventRow e : events) {
        if (!in.contains(e.entityId())) {
          continue;
        }
        Map<String, String> detail = base(e.entityId());
        put(detail, "signature", e.querySignature() == null ? null : sig(e.querySignature()));
        put(detail, "plan_signature", e.planSignature() == null ? null : sig(e.planSignature()));
        put(
            detail,
            "previous_plan_signature",
            e.previousPlanSignature() == null ? null : sig(e.previousPlanSignature()));
        put(detail, "cost_ratio", e.costRatio() == null ? null : number(e.costRatio()));
        put(detail, "from", e.fromRole());
        put(detail, "to", e.toRole());
        put(detail, "category", e.awsCategory());
        out.add(entry("dbm:" + e.id(), e.ts(), e.type(), dbs.get(e.entityId()), detail));
      }
    }
    DbmAnalysisRepository a = analysis.getIfAvailable();
    if (a != null) {
      List<DbmAnalysisRepository.SettingChange> changes = a.settingChanges(ids, from, to, MAX_ROWS);
      cut |= changes.size() >= MAX_ROWS;
      for (DbmAnalysisRepository.SettingChange c : changes) {
        out.add(
            entry(
                "setting:" + c.id(),
                c.changedAt(),
                "setting_change",
                dbs.get(c.entityId()),
                base(c.entityId())));
      }
    }
    QueryParams p =
        QueryParams.create()
            .uint64Array("entities", ids)
            .dateTime64("from", from)
            .dateTime64("to", to)
            .uint32("limit", MAX_ROWS);
    int deadlocks = 0;
    for (QueryRow row : time.run("dbm/fleet_deadlocks", p)) {
      deadlocks++;
      long en = row.getLong("en");
      Instant at = row.getInstant("at");
      Map<String, String> detail = base(en);
      detail.put("processes", Long.toString(row.getLong("processes")));
      out.add(
          entry(
              "deadlock:" + Long.toUnsignedString(en) + ":" + at.toEpochMilli() + ":" + deadlocks,
              at,
              "deadlock",
              dbs.get(en),
              detail));
    }
    cut |= deadlocks >= MAX_ROWS;
    DbmFleetRepository f = fleet.getIfAvailable();
    if (f != null) {
      Set<String> seen = new HashSet<>();
      for (IncidentTimeline.Entry e : existing) {
        if ("alert".equals(e.type()) && e.ruleId() != null) {
          seen.add(e.ruleId() + "|" + e.ts().toEpochMilli());
        }
      }
      List<DbmFleetRepository.AlertTransition> transitions =
          f.alertTransitions(ids, from, to, MAX_ROWS);
      cut |= transitions.size() >= MAX_ROWS;
      Set<UUID> rules = new HashSet<>();
      transitions.forEach(t -> rules.add(t.ruleId()));
      Map<UUID, String> names = a == null ? Map.of() : a.ruleNames(rules);
      for (DbmFleetRepository.AlertTransition t : transitions) {
        if (!dbs.containsKey(t.entityId())
            || seen.contains(t.ruleId() + "|" + t.ts().toEpochMilli())) {
          continue;
        }
        EntityView db = dbs.get(t.entityId());
        out.add(
            new IncidentTimeline.Entry(
                "dbalert:"
                    + t.ruleId()
                    + ":"
                    + Long.toUnsignedString(t.entityId())
                    + ":"
                    + t.ts().toEpochMilli(),
                t.ts(),
                TYPE,
                "alert",
                null,
                null,
                null,
                null,
                null,
                null,
                t.ruleId(),
                names.get(t.ruleId()),
                "critical".equals(t.severity()) ? "critical" : "warn",
                null,
                t.toState().toLowerCase(java.util.Locale.ROOT),
                null,
                null,
                null,
                db.name(),
                null,
                base(t.entityId())));
      }
    }
    out.sort(
        Comparator.comparing(IncidentTimeline.Entry::ts).thenComparing(IncidentTimeline.Entry::id));
    if (out.size() > MAX_ROWS) {
      return new Result(List.copyOf(out.subList(0, MAX_ROWS)), true);
    }
    return new Result(out, cut);
  }

  /**
   * The rows and whether a source reached its limit.
   *
   * @param rows the rows, oldest first
   * @param truncated whether rows may be missing
   */
  public record Result(List<IncidentTimeline.Entry> rows, boolean truncated) {}

  /** The visible databases of an incident, by id (at most {@value #MAX_DATABASES}). */
  Map<Long, EntityView> databases(
      ArgosPrincipal principal, UUID incident, Collection<Integer> appIds) {
    Map<Long, EntityView> out = new LinkedHashMap<>();
    DbmAnalysisRepository a = analysis.getIfAvailable();
    EntityRegistry r = registry.getIfAvailable();
    EntityAccess acc = access.getIfAvailable();
    if (a != null && r != null) {
      for (long id : a.incidentDatabases(incident, MAX_DATABASES)) {
        EntityView v = r.find(id).orElse(null);
        if (v != null
            && v.kind() == EntityKind.DATABASE
            && (acc == null || acc.canSee(principal, id))) {
          out.put(id, v);
        }
      }
    }
    for (int app : new LinkedHashSet<>(appIds)) {
      if (out.size() >= MAX_DATABASES) {
        break;
      }
      DbmFleetScope.Resolved resolved =
          scope.resolve(
              principal, new DbmFleetScope.Filter(Set.of(), Map.of(), null, app, null, Set.of()));
      for (EntityView v : resolved.databases()) {
        if (out.size() >= MAX_DATABASES) {
          break;
        }
        out.putIfAbsent(v.id(), v);
      }
    }
    return out;
  }

  private static IncidentTimeline.Entry entry(
      String id, Instant ts, String kind, @Nullable EntityView db, Map<String, String> detail) {
    return new IncidentTimeline.Entry(
        id,
        ts,
        TYPE,
        kind,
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
        null,
        null,
        null,
        db == null ? null : db.name(),
        null,
        detail);
  }

  private static Map<String, String> base(long entity) {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("entity_id", Long.toUnsignedString(entity));
    return m;
  }

  private static void put(Map<String, String> m, String key, @Nullable String value) {
    if (value != null && !value.isEmpty()) {
      m.put(key, value);
    }
  }

  private static String sig(long s) {
    return SqlSignatures.format(s);
  }

  private static String number(double d) {
    return String.format(java.util.Locale.ROOT, "%.3f", d);
  }
}
