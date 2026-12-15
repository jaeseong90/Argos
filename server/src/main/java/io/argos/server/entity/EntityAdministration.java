/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.entity.EntityAliasService.AliasRefusedException;
import io.argos.server.entity.EntityStore.TeamInfo;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityView;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The administration of the entity catalog (ADR-0011 C-289, C-295 (1), C-301; 14 §4.23, 16 §11.1),
 * administrators only, every change audited with before and after:
 *
 * <ul>
 *   <li>operator tags of an entity ({@code ENTITY_TAGS_CHANGED}): at most {@value
 *       EntityTagRules#MAX_TAGS}, keys {@code [a-z_][a-z0-9_]{0,31}} that are not reserved, values
 *       1 to {@value EntityTagRules#MAX_VALUE_CHARS} characters;
 *   <li>the database entities of a team ({@code TEAM_ENTITIES_CHANGED}): at most {@value
 *       EntityCatalog#MAX_TEAM_ENTITIES}, database entities only;
 *   <li>the teams of a network device (ADR-0011 C-307 PD-5), at most {@value #MAX_DEVICE_TEAMS},
 *       audited by the device change that carries them ({@code NDM_DEVICE_*});
 *   <li>aliases of a database entity ({@code ENTITY_ALIAS_ADDED}, {@code ENTITY_ALIAS_REMOVED}):
 *       {@code vendor://host:port[/SERVICE]}; an alias added by the integrations runner is removed
 *       by it, not here.
 * </ul>
 *
 * Every change first writes the catalog's pending changes, so each entity it names is in
 * PostgreSQL.
 */
public final class EntityAdministration {

  /** Teams of one network device at most (ADR-0011 C-307 PD-5). */
  public static final int MAX_DEVICE_TEAMS = 16;

  /** Teams read to resolve names and ids (well above the 200 teams a server may have). */
  private static final int TEAMS_READ_MAX = 1_000;

  private final EntityCatalog catalog;
  private final EntityStore store;
  private final EntityWriter writer;
  private final EntityAliasService aliases;
  private final AuditService audit;
  private final Clock clock;
  private final Runnable contextRefresh;

  public EntityAdministration(
      EntityCatalog catalog,
      EntityStore store,
      EntityWriter writer,
      EntityAliasService aliases,
      AuditService audit,
      Clock clock,
      Runnable contextRefresh) {
    this.catalog = Objects.requireNonNull(catalog, "catalog");
    this.store = Objects.requireNonNull(store, "store");
    this.writer = Objects.requireNonNull(writer, "writer");
    this.aliases = Objects.requireNonNull(aliases, "aliases");
    this.audit = Objects.requireNonNull(audit, "audit");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.contextRefresh = Objects.requireNonNull(contextRefresh, "contextRefresh");
  }

  /**
   * Validates operator tags: the complete new set.
   *
   * @throws ApiException 400 {@code invalid_request} ({@code tags}: {@code invalid_key}, {@code
   *     reserved_key}, {@code invalid_value}) or {@code limit_exceeded} ({@code tags: too_many})
   */
  public static Map<String, String> validTags(Map<String, String> tags) {
    if (tags == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("tags", "required");
    }
    if (tags.size() > EntityTagRules.MAX_TAGS) {
      throw new ApiException(
              ErrorCode.LIMIT_EXCEEDED,
              "At most " + EntityTagRules.MAX_TAGS + " operator tags per entity")
          .detail("tags", "too_many");
    }
    Map<String, String> out = new TreeMap<>();
    for (Map.Entry<String, String> e : tags.entrySet()) {
      String key = e.getKey() == null ? "" : e.getKey().strip();
      String value = e.getValue() == null ? "" : e.getValue().strip();
      if (!EntityTagRules.validKey(key)) {
        throw new ApiException(
                ErrorCode.INVALID_REQUEST,
                "A tag key is 1 to 32 characters: a-z, 0-9 and _, not starting with a digit")
            .detail("tags", "invalid_key");
      }
      if (EntityTagRules.reserved(key)) {
        throw new ApiException(
                ErrorCode.INVALID_REQUEST,
                "The tag key is reserved: env, team, service, instance, host, db_instance, db_vendor"
                    + " and version are computed")
            .detail("tags", "reserved_key");
      }
      if (!EntityTagRules.validValue(value)) {
        throw new ApiException(
                ErrorCode.INVALID_REQUEST,
                "A tag value is 1 to " + EntityTagRules.MAX_VALUE_CHARS + " characters")
            .detail("tags", "invalid_value");
      }
      out.put(key, value);
    }
    return out;
  }

  /** Replaces the operator tags of an entity. */
  public EntityCatalog.Details replaceTags(
      long entityId, Map<String, String> tags, ArgosPrincipal admin, HttpServletRequest request) {
    Map<String, String> next = validTags(tags);
    EntityCatalog.Details before = details(entityId);
    if (before.adminTags().equals(next)) {
      return before;
    }
    writer.flushNow();
    Instant now = clock.instant();
    store.replaceAdminTags(entityId, next, now);
    catalog.adminTagsCommitted(entityId, next, now);
    audit.record(
        AuditEvent.ENTITY_TAGS_CHANGED,
        Actor.user(admin, request),
        target(before.view()),
        AuditResult.success(),
        Map.of("tags", new TreeMap<>(before.adminTags())),
        Map.of("tags", next));
    return details(entityId);
  }

  /**
   * Replaces the database entities of a team.
   *
   * @throws ApiException 404 for an unknown team, 400 {@code invalid_request} ({@code entity_ids}:
   *     {@code invalid}, {@code not_found}, {@code not_database}), {@code limit_exceeded} ({@code
   *     entity_ids: too_many})
   */
  public List<EntityView> replaceTeamEntities(
      UUID teamId, List<String> entityIds, ArgosPrincipal admin, HttpServletRequest request) {
    return replaceTeamEntities(teamId, EntityKind.DATABASE, entityIds, admin, request);
  }

  /**
   * Replaces the entities of one kind assigned to a team: databases (ADR-0011 C-289) or hosts
   * (C-341 (1): members of the team see the host, and a host-down incident gets the team without a
   * routing policy). The team's entities of other kinds stay.
   *
   * @param kind {@link EntityKind#DATABASE} or {@link EntityKind#HOST}
   * @throws ApiException 404 for an unknown team, 400 {@code invalid_request} ({@code entity_ids}:
   *     {@code invalid}, {@code not_found}, {@code not_database}, {@code not_host}), {@code
   *     limit_exceeded} ({@code entity_ids: too_many})
   */
  public List<EntityView> replaceTeamEntities(
      UUID teamId,
      EntityKind kind,
      List<String> entityIds,
      ArgosPrincipal admin,
      HttpServletRequest request) {
    if (kind != EntityKind.DATABASE && kind != EntityKind.HOST) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "kind must be database or host")
          .detail("kind", "invalid");
    }
    String noun = kind == EntityKind.DATABASE ? "databases" : "hosts";
    if (entityIds == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("entity_ids", "required");
    }
    if (entityIds.size() > EntityCatalog.MAX_TEAM_ENTITIES) {
      throw new ApiException(
              ErrorCode.LIMIT_EXCEEDED,
              "At most " + EntityCatalog.MAX_TEAM_ENTITIES + " " + noun + " per team")
          .detail("entity_ids", "too_many");
    }
    Set<Long> ids = new TreeSet<>();
    for (String text : entityIds) {
      long id;
      try {
        id = EntityIds.parse(text);
      } catch (IllegalArgumentException e) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, "An entity id is not valid")
            .detail("entity_ids", "invalid");
      }
      Optional<EntityKind> found = catalog.kindOf(id);
      if (found.isEmpty()) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, "An entity does not exist")
            .detail("entity_ids", "not_found");
      }
      if (found.get() != kind) {
        throw new ApiException(
                ErrorCode.INVALID_REQUEST, "An entity is not one of the " + noun + " of this list")
            .detail("entity_ids", kind == EntityKind.DATABASE ? "not_database" : "not_host");
      }
      ids.add(id);
    }
    // This kind only: the team's network devices are assigned on the device (C-307 PD-5), its
    // databases and hosts each by their own list; the others stay.
    Set<Long> before = new TreeSet<>();
    for (EntityView v : catalog.teamEntities(teamId, kind)) {
      before.add(v.id());
    }
    if (before.equals(ids)) {
      return catalog.teamEntities(teamId, kind);
    }
    writer.flushNow();
    if (!store.replaceTeamEntities(teamId, kind, ids, admin.userId())) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    catalog.teamEntitiesCommitted(teamId, kind, ids);
    // The team name and members of a team created a moment ago reach the views at once.
    contextRefresh.run();
    audit.record(
        AuditEvent.TEAM_ENTITIES_CHANGED,
        Actor.user(admin, request),
        Target.team(teamId, catalog.contextIndex().teamNames.get(teamId)),
        AuditResult.success(),
        Map.of("kind", kind.key(), "entity_ids", unsigned(before)),
        Map.of("kind", kind.key(), "entity_ids", unsigned(ids)));
    return catalog.teamEntities(teamId, kind);
  }

  /**
   * The teams a network device is assigned to, by name (a team created a moment ago and not yet in
   * the catalog's context is left out until the next context load).
   */
  public List<TeamInfo> deviceTeams(long entityId) {
    return catalog.assignedTeamInfos(entityId);
  }

  /** The team ids a network device is assigned to now. */
  public Set<UUID> deviceTeamIds(long entityId) {
    return catalog.assignedTeams(entityId);
  }

  /** Every team by name, ignoring case (read from PostgreSQL: the CSV import of devices). */
  public Map<String, UUID> teamsByName() {
    Map<String, UUID> out = new LinkedHashMap<>();
    for (TeamInfo t : store.teams(TEAMS_READ_MAX)) {
      out.put(t.name().toLowerCase(Locale.ROOT), t.id());
    }
    return out;
  }

  /**
   * Checks that every team exists (before a device that names them is stored).
   *
   * @throws ApiException 400 {@code invalid_request} ({@code teams}: {@code not_found})
   */
  public void requireTeams(Set<UUID> teamIds) {
    if (teamIds.isEmpty()) {
      return;
    }
    Set<UUID> known = new HashSet<>();
    for (TeamInfo t : store.teams(TEAMS_READ_MAX)) {
      known.add(t.id());
    }
    if (!known.containsAll(teamIds)) {
      throw teamNotFound();
    }
  }

  /**
   * Replaces the teams a network device is assigned to ({@code team_entities}; ADR-0011 C-307 PD-5:
   * members of these teams see the device, its interfaces and its traps). The catalog reflects it
   * at once. Not audited here: the device change that carries it is ({@code NDM_DEVICE_*}).
   *
   * @param entityId the NETWORK_DEVICE entity
   * @param teamIds the complete new set (empty: none)
   * @param actor the administrator, or null
   * @return whether the set changed
   * @throws ApiException 400 {@code invalid_request} ({@code teams}: {@code not_found})
   */
  public boolean replaceDeviceTeams(long entityId, Set<UUID> teamIds, @Nullable UUID actor) {
    Set<UUID> next = Set.copyOf(teamIds);
    if (catalog.assignedTeams(entityId).equals(next)) {
      return false;
    }
    // The device's entity may still be queued: write it first so the team rows can refer to it.
    writer.flushNow();
    Set<UUID> missing = store.replaceEntityTeams(entityId, next, actor);
    if (!missing.isEmpty()) {
      throw teamNotFound();
    }
    catalog.entityTeamsCommitted(entityId, next);
    Map<UUID, String> names = catalog.contextIndex().teamNames;
    if (!names.keySet().containsAll(next)) {
      // A team created a moment ago: load its name now so the views carry it.
      contextRefresh.run();
    }
    return true;
  }

  private static ApiException teamNotFound() {
    return new ApiException(ErrorCode.INVALID_REQUEST, "A team does not exist")
        .detail("teams", "not_found");
  }

  /**
   * Adds an alias to a database entity.
   *
   * @throws ApiException 404 for an unknown entity, 400 {@code invalid_request} ({@code alias}:
   *     {@code not_database}, {@code invalid}, {@code same_as_identity}), 400 {@code
   *     limit_exceeded} ({@code alias: too_many}), 409 {@code already_exists} ({@code alias: taken}
   *     by another entity), 409 {@code invalid_state} ({@code alias: curated_entity})
   */
  public EntityCatalog.Details addAlias(
      long entityId, String alias, ArgosPrincipal admin, HttpServletRequest request) {
    EntityCatalog.Details before = details(entityId);
    if (before.view().kind() != EntityKind.DATABASE) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "Only a database has aliases")
          .detail("alias", "not_database");
    }
    String key =
        EntityAliasService.normalize(EntityKind.DATABASE, alias)
            .orElseThrow(
                () ->
                    new ApiException(
                            ErrorCode.INVALID_REQUEST,
                            "An alias is vendor://host:port (Oracle: vendor://host:port/SERVICE)"
                                + " of postgresql, mysql, sqlserver or oracle; not a loopback"
                                + " address")
                        .detail("alias", "invalid"));
    if (key.equals(before.view().identityKey())) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The alias is the entity's own address")
          .detail("alias", "same_as_identity");
    }
    Optional<EntityCatalog.AliasTarget> existing = catalog.alias(EntityKind.DATABASE, key);
    if (existing.isPresent()) {
      if (existing.get().entityId() == entityId) {
        return before;
      }
      throw new ApiException(ErrorCode.ALREADY_EXISTS, "The address is an alias of another entity")
          .detail("alias", "taken");
    }
    Optional<Long> merged;
    try {
      merged = aliases.add(EntityKind.DATABASE, key, entityId, EntitySources.ADMIN, admin.userId());
    } catch (AliasRefusedException e) {
      throw switch (e.refusal()) {
        case TOO_MANY ->
            new ApiException(
                    ErrorCode.LIMIT_EXCEEDED,
                    "At most " + EntityCatalog.MAX_ALIASES + " aliases per entity")
                .detail("alias", "too_many");
        case CURATED_ENTITY ->
            new ApiException(
                    ErrorCode.INVALID_STATE,
                    "A database registered by an administrator or a monitoring target has that"
                        + " address; it is not merged")
                .detail("alias", "curated_entity");
        case UNKNOWN_TARGET -> new ApiException(ErrorCode.NOT_FOUND);
        case INVALID_KEY, INVALID_SOURCE ->
            new ApiException(ErrorCode.INVALID_REQUEST).detail("alias", "invalid");
      };
    }
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("alias", key);
    merged.ifPresent(m -> after.put("merged", EntityIds.format(m)));
    audit.record(
        AuditEvent.ENTITY_ALIAS_ADDED,
        Actor.user(admin, request),
        target(before.view()),
        AuditResult.success(),
        null,
        after);
    return details(entityId);
  }

  /**
   * Removes an alias an administrator added.
   *
   * @throws ApiException 404 for an unknown entity or alias, 409 {@code invalid_state} ({@code
   *     alias: owned_by_integration})
   */
  public EntityCatalog.Details removeAlias(
      long entityId, String alias, ArgosPrincipal admin, HttpServletRequest request) {
    EntityCatalog.Details before = details(entityId);
    String key = EntityAliasService.normalize(before.view().kind(), alias).orElse(alias);
    Optional<EntityCatalog.AliasTarget> existing = catalog.alias(before.view().kind(), key);
    if (existing.isEmpty() || existing.get().entityId() != entityId) {
      throw new ApiException(ErrorCode.NOT_FOUND).detail("alias", "not_found");
    }
    if (!EntitySources.ADMIN.equals(existing.get().source())) {
      throw new ApiException(
              ErrorCode.INVALID_STATE,
              "The alias belongs to a monitoring target; change the target instead")
          .detail("alias", "owned_by_integration");
    }
    aliases.removeAlias(before.view().kind(), key, EntitySources.ADMIN);
    audit.record(
        AuditEvent.ENTITY_ALIAS_REMOVED,
        Actor.user(admin, request),
        target(before.view()),
        AuditResult.success(),
        Map.of("alias", key),
        null);
    return details(entityId);
  }

  private EntityCatalog.Details details(long entityId) {
    return catalog.details(entityId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
  }

  private static Target target(EntityView v) {
    return new Target("entity", EntityIds.format(v.id()), v.name());
  }

  private static List<String> unsigned(Set<Long> ids) {
    List<String> out = new ArrayList<>();
    for (long id : ids) {
      out.add(EntityIds.format(id));
    }
    return out;
  }
}
