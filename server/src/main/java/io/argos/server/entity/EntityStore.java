/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.entity;

import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.RelationKind;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * The PostgreSQL side of the entity catalog (V028, ADR-0011 C-295 (1)): implemented in {@code
 * io.argos.server.storage.postgres.entity} (SRV-01: JDBC only there). The catalog keeps everything
 * in memory; this port loads it at start-up and on the ten-minute reconcile, writes the catalog's
 * changes in batches ({@link #apply}) and runs the administrators' changes synchronously.
 */
public interface EntityStore {

  /**
   * One {@code entities} row.
   *
   * @param id the entity id
   * @param kind the kind
   * @param identityKey the identity
   * @param name the stored display name
   * @param env the environment, or null
   * @param appId the application of a service or instance, or null
   * @param instanceId the instance of an instance entity, or null
   * @param firstSeen first registration
   * @param lastSeen last refresh
   */
  record StoredEntity(
      long id,
      EntityKind kind,
      String identityKey,
      String name,
      @Nullable String env,
      @Nullable Integer appId,
      @Nullable Integer instanceId,
      Instant firstSeen,
      Instant lastSeen) {

    public StoredEntity {
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(identityKey, "identityKey");
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(firstSeen, "firstSeen");
      Objects.requireNonNull(lastSeen, "lastSeen");
    }
  }

  /**
   * One {@code entity_sources} row.
   *
   * @param entityId the entity
   * @param source the producer
   * @param firstSeen first registration by it
   * @param lastSeen its last refresh
   */
  record StoredSource(long entityId, String source, Instant firstSeen, Instant lastSeen) {}

  /**
   * One {@code entity_tags} row.
   *
   * @param entityId the entity
   * @param source the producer
   * @param key the key
   * @param value the value
   */
  record StoredTag(long entityId, String source, String key, String value) {}

  /**
   * One {@code entity_relations} row.
   *
   * @param fromId the source entity
   * @param relation the relation
   * @param toId the target entity
   * @param source the producer
   * @param firstSeen first registration
   * @param lastSeen last refresh
   */
  record StoredRelation(
      long fromId,
      RelationKind relation,
      long toId,
      String source,
      Instant firstSeen,
      Instant lastSeen) {}

  /**
   * The key of a relation row.
   *
   * @param fromId the source entity
   * @param relation the relation
   * @param toId the target entity
   * @param source the producer
   */
  record RelationKey(long fromId, RelationKind relation, long toId, String source) {}

  /**
   * One {@code entity_aliases} row (ADR-0011 C-301).
   *
   * @param kind the kind of the entity and the alias
   * @param aliasKey the other identity key
   * @param entityId the entity it counts as
   * @param source the producer that added it ({@code admin} or {@code integration})
   */
  record StoredAlias(EntityKind kind, String aliasKey, long entityId, String source) {}

  /**
   * One {@code team_entities} row.
   *
   * @param teamId the team
   * @param entityId the entity
   */
  record TeamAssignment(UUID teamId, long entityId) {}

  /** Everything the catalog holds, as stored. */
  record Catalog(
      List<StoredEntity> entities,
      List<StoredSource> sources,
      List<StoredTag> tags,
      List<StoredRelation> relations,
      List<StoredAlias> aliases,
      List<TeamAssignment> teams) {

    public Catalog {
      entities = List.copyOf(entities);
      sources = List.copyOf(sources);
      tags = List.copyOf(tags);
      relations = List.copyOf(relations);
      aliases = List.copyOf(aliases);
      teams = List.copyOf(teams);
    }
  }

  /**
   * The tags of one producer, replacing what it had.
   *
   * @param entityId the entity
   * @param source the producer
   * @param tags the complete new set (empty removes every tag of the producer)
   */
  record TagReplacement(long entityId, String source, Map<String, String> tags) {

    public TagReplacement {
      tags = Map.copyOf(tags);
    }
  }

  /**
   * One batch of the catalog's write-behind, applied in one transaction in this order: entity
   * deletes (their tags, sources, relations, aliases and team rows cascade), entity upserts
   * (last_seen keeps the later value), source upserts, tag replacements, relation deletes, relation
   * upserts.
   */
  record Writes(
      Set<Long> entityDeletes,
      List<StoredEntity> entities,
      List<StoredSource> sources,
      List<TagReplacement> tags,
      Set<RelationKey> relationDeletes,
      List<StoredRelation> relations) {

    public Writes {
      entityDeletes = Set.copyOf(entityDeletes);
      entities = List.copyOf(entities);
      sources = List.copyOf(sources);
      tags = List.copyOf(tags);
      relationDeletes = Set.copyOf(relationDeletes);
      relations = List.copyOf(relations);
    }

    /** Whether the batch writes nothing. */
    public boolean isEmpty() {
      return entityDeletes.isEmpty()
          && entities.isEmpty()
          && sources.isEmpty()
          && tags.isEmpty()
          && relationDeletes.isEmpty()
          && relations.isEmpty();
    }

    /** Rows the batch writes or deletes. */
    public int size() {
      return entityDeletes.size()
          + entities.size()
          + sources.size()
          + tags.size()
          + relationDeletes.size()
          + relations.size();
    }
  }

  /**
   * An application as the catalog's computed tags need it.
   *
   * @param id {@code apps.id}
   * @param name {@code apps.name}
   * @param env {@code apps.env}
   * @param group {@code apps.app_group}, or null
   * @param deleted whether the application is soft-deleted
   * @param createdAt {@code apps.created_at}
   */
  record AppInfo(
      int id,
      String name,
      String env,
      @Nullable String group,
      boolean deleted,
      Instant createdAt) {}

  /**
   * An instance as the catalog needs it.
   *
   * @param id {@code instances.id}
   * @param appId {@code instances.app_id}
   * @param name {@code instances.name}
   * @param host {@code instances.host}, or null
   * @param versionTag {@code instances.version_tag}, or null
   * @param firstSeen {@code instances.first_seen_at}
   * @param lastSeen {@code instances.last_seen_at}, or null before the first heartbeat
   * @param archived whether {@code archived_at} is set
   */
  record InstanceInfo(
      int id,
      int appId,
      String name,
      @Nullable String host,
      @Nullable String versionTag,
      Instant firstSeen,
      @Nullable Instant lastSeen,
      boolean archived) {}

  /**
   * A team's name.
   *
   * @param id {@code teams.id}
   * @param name {@code teams.name}
   */
  record TeamInfo(UUID id, String name) {}

  /**
   * One {@code team_apps} row.
   *
   * @param teamId the team
   * @param appId the application of an {@code app} row, else null
   * @param group the group of a {@code group} row, else null
   */
  record TeamService(UUID teamId, @Nullable Integer appId, @Nullable String group) {}

  /**
   * One {@code team_members} row.
   *
   * @param teamId the team
   * @param userId the user
   */
  record TeamMember(UUID teamId, UUID userId) {}

  /** The application, instance and team rows the computed tags and visibility read. */
  record Context(
      List<AppInfo> apps,
      List<InstanceInfo> instances,
      List<TeamInfo> teams,
      List<TeamService> services,
      List<TeamMember> members) {

    /** No row at all (before the first load). */
    public static final Context EMPTY =
        new Context(List.of(), List.of(), List.of(), List.of(), List.of());

    public Context {
      apps = List.copyOf(apps);
      instances = List.copyOf(instances);
      teams = List.copyOf(teams);
      services = List.copyOf(services);
      members = List.copyOf(members);
    }
  }

  /**
   * One {@code db_target} dictionary row.
   *
   * @param appId the application
   * @param text {@code vendor://host:port/name}
   * @param lastSeen the last time an agent sent it
   */
  record DbTargetEntry(int appId, String text, Instant lastSeen) {}

  /** Loads the whole catalog. */
  Catalog loadCatalog();

  /** Loads the application, instance and team rows. */
  Context loadContext();

  /** The {@code db_target} dictionary rows, at most {@code max} (the most recently seen first). */
  List<DbTargetEntry> dbTargets(int max);

  /** Applies one write-behind batch in one transaction. */
  void apply(Writes writes);

  /**
   * Replaces the operator tags (source {@code admin}) of an entity and records the {@code admin}
   * source, in one transaction.
   */
  void replaceAdminTags(long entityId, Map<String, String> tags, Instant now);

  /**
   * Replaces the database entities of a team, in one transaction. Only rows of database entities
   * are removed: the team's network devices (assigned on the device, ADR-0011 C-307 PD-5) stay.
   *
   * @return false when the team does not exist
   */
  default boolean replaceTeamEntities(UUID teamId, Set<Long> entityIds, @Nullable UUID actor) {
    return replaceTeamEntities(teamId, EntityKind.DATABASE, entityIds, actor);
  }

  /**
   * Replaces the entities of one kind assigned to a team (databases, ADR-0011 C-289; hosts, C-341
   * (1)), in one transaction. Only rows of entities of that kind are removed: the team's other
   * assignments stay.
   *
   * @return false when the team does not exist
   */
  boolean replaceTeamEntities(
      UUID teamId, EntityKind kind, Set<Long> entityIds, @Nullable UUID actor);

  /**
   * Replaces the teams one entity is assigned to (a network device, ADR-0011 C-307 PD-5), in one
   * transaction: rows of other teams are removed, the new ones added (when the entity row exists).
   *
   * @return the requested teams that do not exist; nothing is written when it is not empty
   */
  Set<UUID> replaceEntityTeams(long entityId, Set<UUID> teamIds, @Nullable UUID actor);

  /** Every team's id and name (at most {@code max}, by name ignoring case). */
  List<TeamInfo> teams(int max);

  /**
   * Adds (or moves) an alias and, when an entity existed under the alias key, moves its relations
   * and team rows to {@code entityId} and deletes it, in one transaction.
   *
   * @param merged the entity whose identity is the alias key, or null when there is none
   */
  void addAlias(
      EntityKind kind,
      String aliasKey,
      long entityId,
      String source,
      @Nullable Long merged,
      @Nullable UUID actor,
      Instant now);

  /**
   * Removes an alias that {@code source} added.
   *
   * @return false when there was no such alias of that producer
   */
  boolean removeAlias(EntityKind kind, String aliasKey, String source);
}
