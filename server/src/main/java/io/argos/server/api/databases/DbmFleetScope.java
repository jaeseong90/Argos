/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.databases;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.auth.AppAccessPolicy;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.entity.EntitySources;
import io.argos.server.entity.EntityTagRules;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityRegistry;
import io.argos.server.entity.api.EntityView;
import io.argos.server.entity.api.RelationKind;
import io.argos.server.storage.postgres.dbm.DbmFleetRepository;
import java.util.ArrayList;
import java.util.Collections;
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
 * The scope of the Database Monitoring area screens that span several databases (docs/26 section
 * 2.1 "공통 범위 필터", ADR-0011 C-326): the monitored DATABASE entities the caller may see, narrowed by
 * engine, tags, team, calling application, cluster and explicit ids. Visibility is the database
 * list's (C-289, {@link EntityCatalog#visibility}): a database the caller may not see is in no
 * list, count, rank or total (SEC-134). At most {@value #MAX_DATABASES} databases, by name; the
 * rest are left out and {@link Resolved#truncated()} says so.
 *
 * <p>Shared by the fleet reads of the DB-FLEET and DB-ANALYSIS lanes: the query parameters are
 * {@code engine}, {@code tag} (repeated), {@code team}, {@code caller}, {@code cluster} and {@code
 * db} on every {@code /api/v1/databases/dbm/fleet/*} endpoint.
 */
@Component
public class DbmFleetScope {

  /** Monitored databases of one fleet read at most (docs/26 section 2.5). */
  public static final int MAX_DATABASES = 500;

  /** Visible database entities a scope looks through at most (monitored and not). */
  static final int MAX_CANDIDATES = 20_000;

  /** Tag filters of one request at most (as {@code GET /entities}). */
  static final int MAX_TAG_FILTERS = 10;

  /** Engines of one filter at most. */
  static final int MAX_ENGINES = 5;

  /** The engine keys of the filter. */
  public static final List<String> ENGINES =
      List.of("postgresql", "mysql", "sqlserver", "oracle", "other");

  private final ObjectProvider<EntityCatalog> catalog;
  private final ObjectProvider<DbmFleetRepository> repository;
  private final AppAccessPolicy apps;

  public DbmFleetScope(
      ObjectProvider<EntityCatalog> catalog,
      ObjectProvider<DbmFleetRepository> repository,
      AppAccessPolicy apps) {
    this.catalog = catalog;
    this.repository = repository;
    this.apps = apps;
  }

  /**
   * The parsed filter of a request.
   *
   * @param engines the engine keys (empty: every engine)
   * @param tags tag key to accepted values (any of; an empty list: the key with any value)
   * @param team a team id or {@code mine}, or null
   * @param caller an application id, or null
   * @param cluster a cluster entity, or null
   * @param ids explicit database entities (empty: no narrowing)
   */
  public record Filter(
      Set<String> engines,
      Map<String, List<String>> tags,
      @Nullable String team,
      @Nullable Integer caller,
      @Nullable Long cluster,
      Set<Long> ids) {

    /** No narrowing: every visible monitored database. */
    public static Filter all() {
      return new Filter(Set.of(), Map.of(), null, null, null, Set.of());
    }
  }

  /**
   * The resolved scope.
   *
   * @param databases the visible monitored databases in scope, by name, at most {@value
   *     #MAX_DATABASES}
   * @param truncated whether more matched
   * @param unmonitored the visible databases in scope that are not monitored
   * @param vendors the engine key of each database
   */
  public record Resolved(
      List<EntityView> databases, boolean truncated, int unmonitored, Map<Long, String> vendors) {

    /** The database ids in list order. */
    public List<Long> ids() {
      List<Long> out = new ArrayList<>(databases.size());
      databases.forEach(v -> out.add(v.id()));
      return out;
    }

    /** The engine key of a database of the scope ({@code other} when unknown). */
    public String vendor(long id) {
      return vendors.getOrDefault(id, "other");
    }

    /** The databases by id. */
    public Map<Long, EntityView> byId() {
      Map<Long, EntityView> out = new LinkedHashMap<>();
      databases.forEach(v -> out.put(v.id(), v));
      return out;
    }
  }

  /**
   * Parses the filter parameters.
   *
   * @throws ApiException 400 {@code filter_invalid} or {@code limit_exceeded} for a bad value
   */
  public Filter filter(
      @Nullable String engine,
      @Nullable List<String> tags,
      @Nullable String team,
      @Nullable Integer caller,
      @Nullable String cluster,
      @Nullable List<String> db) {
    Set<String> engines = new LinkedHashSet<>();
    if (engine != null && !engine.isBlank()) {
      String[] parts = engine.split(",", -1);
      if (parts.length > MAX_ENGINES) {
        throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 5 engines")
            .detail("engine", "too_many_values");
      }
      for (String p : parts) {
        String e = p.strip().toLowerCase(Locale.ROOT);
        if (!ENGINES.contains(e)) {
          throw new ApiException(ErrorCode.FILTER_INVALID, "Unknown engine")
              .detail("engine", "unsupported_value");
        }
        engines.add(e);
      }
    }
    Map<String, List<String>> tagFilters = tags(tags);
    String t = team == null || team.isBlank() ? null : team.strip();
    if (t != null && !"mine".equals(t) && !ObjectAccessPolicy.isUuidV4(t)) {
      throw new ApiException(ErrorCode.FILTER_INVALID, "team is a team id or mine")
          .detail("team", "invalid");
    }
    if (caller != null && caller <= 0) {
      throw new ApiException(ErrorCode.FILTER_INVALID, "caller is an application id")
          .detail("caller", "must_be_positive");
    }
    Long c = null;
    if (cluster != null && !cluster.isBlank()) {
      c = entity("cluster", cluster);
    }
    Set<Long> ids = new LinkedHashSet<>();
    for (String raw : QueryLimits.array("db", db, MAX_DATABASES)) {
      for (String part : raw.split(",", -1)) {
        if (!part.isBlank()) {
          ids.add(entity("db", part));
        }
      }
    }
    if (ids.size() > MAX_DATABASES) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "Too many values")
          .detail("db", "too_many_values");
    }
    return new Filter(engines, tagFilters, t, caller, c, ids);
  }

  /** The visible monitored databases of a filter (and the unmonitored count). */
  public Resolved resolve(ArgosPrincipal principal, Filter f) {
    EntityCatalog cat = catalog.getIfAvailable();
    if (cat == null) {
      return new Resolved(List.of(), false, 0, Map.of());
    }
    EntityCatalog.Visibility visibility = cat.visibility(principal);
    Set<UUID> teams = null;
    if (f.team() != null) {
      teams =
          "mine".equals(f.team())
              ? cat.teamsOfUser(principal.userId())
              : Set.of(UUID.fromString(f.team()));
    }
    EntityCatalog.Page<EntityView> page =
        cat.list(
            EntityKind.DATABASE,
            null,
            f.tags(),
            teams,
            null,
            null,
            visibility,
            null,
            MAX_CANDIDATES);
    Set<Long> allowed = null;
    if (f.caller() != null) {
      allowed = callerDatabases(cat, principal, f.caller());
    }
    Set<Long> clusterMembers = null;
    if (f.cluster() != null) {
      clusterMembers = new HashSet<>();
      if (visibility.test(f.cluster())) {
        clusterMembers.add(f.cluster());
        for (EntityRegistry.Relation rel : cat.relations(f.cluster())) {
          if (rel.relation() == RelationKind.MEMBER_OF && rel.toId() == f.cluster()) {
            clusterMembers.add(rel.fromId());
          }
        }
      }
    }
    List<Long> candidateIds = new ArrayList<>();
    page.items().forEach(v -> candidateIds.add(v.id()));
    Map<Long, EntityCatalog.RowInfo> info = cat.rowInfo(candidateIds);
    List<EntityView> monitored = new ArrayList<>();
    Map<Long, String> vendors = new HashMap<>();
    int unmonitored = 0;
    for (EntityView v : page.items()) {
      String vendor = vendorOf(v.identityKey());
      if (!f.engines().isEmpty() && !f.engines().contains(vendor)) {
        continue;
      }
      if (allowed != null && !allowed.contains(v.id())) {
        continue;
      }
      if (clusterMembers != null && !clusterMembers.contains(v.id())) {
        continue;
      }
      if (!f.ids().isEmpty() && !f.ids().contains(v.id())) {
        continue;
      }
      EntityCatalog.RowInfo row = info.get(v.id());
      boolean isMonitored = row != null && row.sources().contains(EntitySources.INTEGRATION);
      if (!isMonitored) {
        unmonitored++;
        continue;
      }
      monitored.add(v);
      vendors.put(v.id(), vendor);
    }
    boolean truncated = monitored.size() > MAX_DATABASES || page.more();
    List<EntityView> kept =
        monitored.size() > MAX_DATABASES ? monitored.subList(0, MAX_DATABASES) : monitored;
    Map<Long, String> keptVendors = new HashMap<>();
    kept.forEach(v -> keptVendors.put(v.id(), vendors.get(v.id())));
    return new Resolved(
        Collections.unmodifiableList(new ArrayList<>(kept)),
        truncated,
        unmonitored,
        Collections.unmodifiableMap(keptVendors));
  }

  /**
   * The databases an application calls: its services' {@code uses} relations (a cluster's members
   * included) and the databases its statements link to. Empty when the caller may not see the
   * application (a filter never tells which databases a hidden application uses).
   */
  private Set<Long> callerDatabases(EntityCatalog cat, ArgosPrincipal principal, int app) {
    Set<Long> out = new HashSet<>();
    if (!apps.canSee(principal, app)) {
      return out;
    }
    DbmFleetRepository r = repository.getIfAvailable();
    if (r != null) {
      out.addAll(r.linkedEntities(app, MAX_CANDIDATES));
    }
    EntityCatalog.Page<EntityView> services =
        cat.list(
            EntityKind.SERVICE, null, Map.of(), null, app, null, x -> true, null, MAX_DATABASES);
    for (EntityView s : services.items()) {
      for (EntityRegistry.Relation rel : cat.relations(s.id())) {
        if (rel.relation() == RelationKind.USES && rel.fromId() == s.id()) {
          out.add(rel.toId());
        }
      }
    }
    // A cluster the application uses covers its member instances.
    for (long db : new ArrayList<>(out)) {
      for (EntityRegistry.Relation rel : cat.relations(db)) {
        if (rel.relation() == RelationKind.MEMBER_OF && rel.toId() == db) {
          out.add(rel.fromId());
        }
      }
    }
    // The other direction: a member's cluster's users count as its users (DbmJobs.relatedApps).
    for (long db : new ArrayList<>(out)) {
      for (EntityRegistry.Relation rel : cat.relations(db)) {
        if (rel.relation() == RelationKind.MEMBER_OF && rel.fromId() == db) {
          out.add(rel.toId());
        }
      }
    }
    return out;
  }

  /** The engine key of a database identity key ({@code postgresql://host:port}). */
  public static String vendorOf(@Nullable String identityKey) {
    if (identityKey == null) {
      return "other";
    }
    int i = identityKey.indexOf("://");
    String v = i <= 0 ? "" : identityKey.substring(0, i).toLowerCase(Locale.ROOT);
    return switch (v) {
      case "postgresql", "mysql", "sqlserver", "oracle" -> v;
      default -> "other";
    };
  }

  private static long entity(String field, String value) {
    try {
      return EntityIds.parse(value.strip());
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.FILTER_INVALID, "An entity id is an unsigned decimal")
          .detail(field, "invalid");
    }
  }

  private static Map<String, List<String>> tags(@Nullable List<String> tags) {
    Map<String, List<String>> out = new TreeMap<>();
    if (tags == null || tags.isEmpty()) {
      return out;
    }
    if (tags.size() > MAX_TAG_FILTERS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 10 tag filters")
          .detail("tag", "too_many");
    }
    for (String t : tags) {
      int colon = t == null ? -1 : t.indexOf(':');
      if (colon <= 0) {
        throw new ApiException(ErrorCode.FILTER_INVALID, "A tag filter is key:value")
            .detail("tag", "invalid");
      }
      String key = t.substring(0, colon).strip();
      String value = t.substring(colon + 1).strip();
      if (!EntityTagRules.validKey(key)) {
        throw new ApiException(ErrorCode.FILTER_INVALID, "A tag key is a-z, 0-9 and _")
            .detail("tag", "invalid_key");
      }
      if (!value.isEmpty() && !EntityTagRules.validValue(value)) {
        throw new ApiException(ErrorCode.FILTER_INVALID, "A tag value is 1 to 128 characters")
            .detail("tag", "invalid_value");
      }
      List<String> values = out.computeIfAbsent(key, x -> new ArrayList<>());
      if (!value.isEmpty() && !values.contains(value)) {
        values.add(value);
      }
    }
    return out;
  }
}
