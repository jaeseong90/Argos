/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.entities;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.entity.EntitySources;
import io.argos.server.entity.EntityStore.TeamInfo;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityView;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Bodies of the entity API (ADR-0011 C-295 (1), C-301; 14 §4.23). Entity ids are unsigned decimal
 * strings (64-bit content hashes, ADR-0010 C-175). Names, identities, tags and aliases hold
 * collected or operator-typed text: {@code x-argos-untrusted} (16 §9.1), rendered as text only.
 */
final class EntityDtos {

  /** The pattern of an entity id. */
  static final String ID_PATTERN = "^[0-9]{1,20}$";

  private EntityDtos() {}

  /** A team an entity belongs to. */
  @Schema(name = "EntityTeam")
  record TeamRef(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name) {

    static List<TeamRef> of(List<TeamInfo> teams) {
      List<TeamRef> out = new ArrayList<>();
      for (TeamInfo t : teams) {
        out.add(new TeamRef(t.id().toString(), t.name()));
      }
      return out;
    }
  }

  /** An alias of an entity (ADR-0011 C-301). */
  @Schema(name = "EntityAlias")
  record Alias(
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("identity_key") @ArgosUntrusted
          String identityKey,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"admin", "integration"})
          String source) {

    static List<Alias> of(List<EntityCatalog.AliasView> aliases) {
      List<Alias> out = new ArrayList<>();
      for (EntityCatalog.AliasView a : aliases) {
        out.add(new Alias(a.identityKey(), a.source()));
      }
      return out;
    }
  }

  /** A database cluster an instance is a member of (ADR-0011 C-301). */
  @Schema(name = "EntityClusterRef")
  record ClusterRef(
      @Schema(requiredMode = RequiredMode.REQUIRED, pattern = ID_PATTERN) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name) {

    static List<ClusterRef> of(List<EntityCatalog.ClusterRef> clusters) {
      List<ClusterRef> out = new ArrayList<>();
      for (EntityCatalog.ClusterRef c : clusters) {
        out.add(new ClusterRef(EntityIds.format(c.id()), c.name()));
      }
      return out;
    }
  }

  /** A service that uses a database (list rows of databases). */
  @Schema(name = "EntityServiceRef")
  record ServiceRef(
      @Schema(requiredMode = RequiredMode.REQUIRED, pattern = ID_PATTERN) String id,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"service"})
          String kind,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @ArgosUntrusted @Nullable String env,
      @JsonProperty("app_id") @Nullable Integer appId) {

    static List<ServiceRef> of(EntityCatalog.@Nullable UsedBy u) {
      List<ServiceRef> out = new ArrayList<>();
      if (u != null) {
        for (EntityView v : u.services()) {
          out.add(
              new ServiceRef(EntityIds.format(v.id()), "service", v.name(), v.env(), v.appId()));
        }
      }
      return out;
    }
  }

  /** An entity in a list or as the other end of a relation. */
  @Schema(name = "Entity")
  record Entity(
      @Schema(requiredMode = RequiredMode.REQUIRED, pattern = ID_PATTERN) String id,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {
                "service",
                "instance",
                "host",
                "database",
                "network_device",
                "network_interface",
                "aws_resource"
              })
          String kind,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "service app:<app_id>, instance instance:<instance_id>, host the host name,"
                      + " database vendor://host:port[/SERVICE]")
          @JsonProperty("identity_key")
          @ArgosUntrusted
          String identityKey,
      @ArgosUntrusted @Nullable String env,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "Current tags: computed reserved keys (env, team, service, instance, host,"
                      + " db_instance, db_vendor, version, device, device_namespace, device_vendor, device_type,"
                      + " interface; several teams joined with ', ') and"
                      + " producer and operator tags")
          @ArgosUntrusted
          Map<String, String> tags,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "Teams by name")
          List<TeamRef> teams,
      @Schema(description = "The application of a service or instance") @JsonProperty("app_id")
          @Nullable Integer appId,
      @Schema(description = "The instance of an instance entity") @JsonProperty("instance_id")
          @Nullable Integer instanceId,
      @ArraySchema(
              arraySchema =
                  @Schema(
                      requiredMode = RequiredMode.REQUIRED,
                      description = "The producers that registered it"),
              schema = @Schema(allowableValues = {"agent", "discovery", "integration", "admin"}))
          List<String> sources,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "A database registered as a monitoring target (source integration)")
          boolean monitored,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "Other identities that count as this entity (C-301): a second host name, an"
                      + " Aurora/RDS cluster or reader endpoint")
          List<Alias> aliases,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "The clusters a database instance is a member of (member_of)")
          @JsonProperty("member_of")
          List<ClusterRef> memberOf,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Member instances of a database cluster")
          @JsonProperty("member_count")
          int memberCount,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "A database: the services that use it and that the caller may see (0 for other"
                      + " kinds)")
          @JsonProperty("used_by_count")
          int usedByCount,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "A database: the first 3 of those services by name")
          @JsonProperty("used_by")
          List<ServiceRef> usedBy,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("first_seen") Instant firstSeen,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("last_seen") Instant lastSeen) {

    /** Services listed per database row. */
    static final int USED_BY_MAX = 3;

    static Entity of(
        EntityView v, EntityCatalog.@Nullable RowInfo r, EntityCatalog.@Nullable UsedBy u) {
      List<String> sources = r == null ? List.of() : r.sources();
      return new Entity(
          EntityIds.format(v.id()),
          v.kind().key(),
          v.name(),
          v.identityKey(),
          v.env(),
          v.tags(),
          r == null ? List.of() : TeamRef.of(r.teams()),
          v.appId(),
          v.instanceId(),
          sources,
          sources.contains(EntitySources.INTEGRATION),
          r == null ? List.of() : Alias.of(r.aliases()),
          r == null ? List.of() : ClusterRef.of(r.memberOf()),
          r == null ? 0 : r.memberCount(),
          u == null ? 0 : u.count(),
          ServiceRef.of(u),
          millis(v.firstSeen()),
          millis(v.lastSeen()));
    }
  }

  /** One entity with its details: the fields of {@link Entity} and the administration's. */
  @Schema(name = "EntityDetail")
  record Detail(
      @Schema(requiredMode = RequiredMode.REQUIRED, pattern = ID_PATTERN) String id,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {
                "service",
                "instance",
                "host",
                "database",
                "network_device",
                "network_interface",
                "aws_resource"
              })
          String kind,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("identity_key") @ArgosUntrusted
          String identityKey,
      @ArgosUntrusted @Nullable String env,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted Map<String, String> tags,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<TeamRef> teams,
      @JsonProperty("app_id") @Nullable Integer appId,
      @JsonProperty("instance_id") @Nullable Integer instanceId,
      @ArraySchema(
              arraySchema = @Schema(requiredMode = RequiredMode.REQUIRED),
              schema = @Schema(allowableValues = {"agent", "discovery", "integration", "admin"}))
          List<String> sources,
      @Schema(requiredMode = RequiredMode.REQUIRED) boolean monitored,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<Alias> aliases,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("member_of")
          List<ClusterRef> memberOf,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("member_count") int memberCount,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("used_by_count") int usedByCount,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("used_by")
          List<ServiceRef> usedBy,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("first_seen") Instant firstSeen,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("last_seen") Instant lastSeen,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = "Operator tags (source admin)")
          @JsonProperty("operator_tags")
          @ArgosUntrusted
          Map<String, String> operatorTags,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description = "Teams the database is assigned to directly")
          @JsonProperty("assigned_teams")
          List<TeamRef> assignedTeams) {

    static Detail of(
        EntityCatalog.Details d,
        EntityCatalog.@Nullable RowInfo r,
        EntityCatalog.@Nullable UsedBy u) {
      Entity e = Entity.of(d.view(), r, u);
      return new Detail(
          e.id(),
          e.kind(),
          e.name(),
          e.identityKey(),
          e.env(),
          e.tags(),
          e.teams(),
          e.appId(),
          e.instanceId(),
          e.sources(),
          e.monitored(),
          e.aliases(),
          e.memberOf(),
          e.memberCount(),
          e.usedByCount(),
          e.usedBy(),
          e.firstSeen(),
          e.lastSeen(),
          d.adminTags(),
          TeamRef.of(d.assignedTeams()));
    }
  }

  /** A relation of an entity. */
  @Schema(name = "EntityRelation")
  record Relation(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {
                "instance_of",
                "runs_on",
                "uses",
                "hosted_on",
                "calls",
                "member_of"
              })
          String relation,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"out", "in"},
              description = "out: this entity is the source (it uses, runs on, is a member of)")
          String direction,
      @Schema(requiredMode = RequiredMode.REQUIRED) Entity entity,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"agent", "discovery", "integration", "admin"})
          String source,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("first_seen") Instant firstSeen,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("last_seen") Instant lastSeen) {}

  /** The operator tags of an entity (request). */
  @Schema(name = "EntityTagsRequest")
  record TagsRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "The complete new set of operator tags, at most 32; reserved keys are refused")
          Map<String, String> tags) {}

  /** An alias to add (request). */
  @Schema(name = "EntityAliasRequest")
  record AliasRequest(
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              description =
                  "vendor://host:port (Oracle: vendor://host:port/SERVICE) of postgresql, mysql,"
                      + " sqlserver or oracle")
          String alias) {}

  /** The databases of a team (request). */
  @Schema(name = "TeamEntitiesRequest")
  record TeamEntitiesRequest(
      @ArraySchema(
              arraySchema =
                  @Schema(
                      requiredMode = RequiredMode.REQUIRED,
                      description = "The complete new set of database entity ids, at most 200"),
              schema = @Schema(pattern = ID_PATTERN))
          @JsonProperty("entity_ids")
          List<String> entityIds) {}

  static Instant millis(Instant t) {
    return t.truncatedTo(ChronoUnit.MILLIS);
  }
}
