/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.entities;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.entity.EntityAdministration;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The administration of the entity catalog (ADR-0011 C-289, C-295 (1), C-301; 14 §4.23),
 * administrators only, every change audited: operator tags, database aliases and the databases of a
 * team (the team administration screen).
 */
@RestController
@RequiresRole(Role.ADMIN)
public class AdminEntitiesController {

  private final EntityCatalog catalog;
  private final EntityAdministration administration;

  public AdminEntitiesController(EntityCatalog catalog, EntityAdministration administration) {
    this.catalog = catalog;
    this.administration = administration;
  }

  /** Replaces the operator tags of an entity. */
  @PutMapping("/api/v1/admin/entities/{entityId}/tags")
  @ArgosAudit(AuditEvent.ENTITY_TAGS_CHANGED)
  @Operation(
      operationId = "admin_entities_tags_replace",
      summary = "Replace the operator tags of an entity",
      description =
          "tags is the complete new set (at most 32). Keys a-z, 0-9 and _ (1 to 32 characters, not"
              + " starting with a digit); the reserved keys env, team, service, instance, host,"
              + " db_instance, db_vendor, version, device, device_namespace, device_vendor, device_type"
              + " and interface are computed and refused (400 invalid_request,"
              + " tags/reserved_key). Values 1 to 128 characters. Recorded as ENTITY_TAGS_CHANGED.")
  public ResponseEnvelope<EntityDtos.Detail> tags(
      @Parameter(schema = @Schema(pattern = EntityDtos.ID_PATTERN)) @PathVariable("entityId")
          String entityId,
      @RequestBody(required = false) EntityDtos.TagsRequest body,
      HttpServletRequest request) {
    long id = EntitiesController.parseId(entityId);
    if (body == null || body.tags() == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("tags", "required");
    }
    Map<String, String> tags = body.tags();
    return ResponseEnvelope.builder(
            detail(administration.replaceTags(id, tags, principal(), request)))
        .build();
  }

  /** Adds an alias to a database entity. */
  @PostMapping("/api/v1/admin/entities/{entityId}/aliases")
  @ArgosAudit(AuditEvent.ENTITY_ALIAS_ADDED)
  @Operation(
      operationId = "admin_entities_aliases_add",
      summary = "Add an alias to a database",
      description =
          "Another address of the same database server (a second host name or IP, an Aurora"
              + " cluster or reader endpoint): vendor://host:port, Oracle vendor://host:port/SERVICE."
              + " The agents' db_target of that address counts as this database from now on; a"
              + " database discovered under it before is merged into this one (its relations and"
              + " team assignments move). At most 20 per entity. 400 invalid_request (alias:"
              + " invalid, not_database, same_as_identity), 400 limit_exceeded (alias: too_many),"
              + " 409 already_exists (alias: taken by another entity), 409 invalid_state (alias:"
              + " curated_entity: a registered database has that address). Recorded as"
              + " ENTITY_ALIAS_ADDED.")
  public ResponseEnvelope<EntityDtos.Detail> addAlias(
      @Parameter(schema = @Schema(pattern = EntityDtos.ID_PATTERN)) @PathVariable("entityId")
          String entityId,
      @RequestBody(required = false) EntityDtos.AliasRequest body,
      HttpServletRequest request) {
    long id = EntitiesController.parseId(entityId);
    if (body == null || body.alias() == null || body.alias().isBlank()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("alias", "required");
    }
    return ResponseEnvelope.builder(
            detail(administration.addAlias(id, body.alias(), principal(), request)))
        .build();
  }

  /** Removes an alias an administrator added. */
  @DeleteMapping("/api/v1/admin/entities/{entityId}/aliases")
  @ArgosAudit(AuditEvent.ENTITY_ALIAS_REMOVED)
  @Operation(
      operationId = "admin_entities_aliases_remove",
      summary = "Remove an alias of a database",
      description =
          "alias: the alias as listed. The address no longer counts as this database (a later"
              + " db_target of it registers a database of its own). 404 not_found for an unknown"
              + " alias, 409 invalid_state (alias: owned_by_integration) for an alias of a"
              + " monitoring target. Recorded as ENTITY_ALIAS_REMOVED.")
  public ResponseEnvelope<EntityDtos.Detail> removeAlias(
      @Parameter(schema = @Schema(pattern = EntityDtos.ID_PATTERN)) @PathVariable("entityId")
          String entityId,
      @RequestParam("alias") String alias,
      HttpServletRequest request) {
    long id = EntitiesController.parseId(entityId);
    return ResponseEnvelope.builder(
            detail(administration.removeAlias(id, alias, principal(), request)))
        .build();
  }

  /** The databases (or hosts) assigned to a team. */
  @GetMapping("/api/v1/admin/teams/{teamId}/entities")
  @Operation(
      operationId = "admin_teams_entities_list",
      summary = "Databases or hosts of a team",
      description =
          "The entities of one kind assigned to the team (C-289, C-341 (1): its members see them),"
              + " by name, at most 200: databases (kind=database, the default) or hosts"
              + " (kind=host). Network devices assigned to the team (on the device, C-307 PD-5)"
              + " are not listed here.")
  @ArgosLimits(rowsMax = 200)
  @ArgosSource({"memory:entity_catalog"})
  public ResponseEnvelope<List<EntityDtos.Entity>> teamEntities(
      @PathVariable("teamId") String teamId,
      @Parameter(description = "database (default) or host")
          @RequestParam(value = "kind", required = false)
          @Nullable String kind) {
    UUID id = ObjectAccessPolicy.requireUuidV4(teamId, "teamId");
    return ResponseEnvelope.builder(rows(catalog.teamEntities(id, teamKind(kind)))).build();
  }

  /** Replaces the databases (or hosts) assigned to a team. */
  @PutMapping("/api/v1/admin/teams/{teamId}/entities")
  @ArgosAudit(AuditEvent.TEAM_ENTITIES_CHANGED)
  @Operation(
      operationId = "admin_teams_entities_replace",
      summary = "Replace the databases or hosts of a team",
      description =
          "entity_ids is the complete new set of entity ids of one kind (at most 200): databases"
              + " (kind=database, the default) or hosts (kind=host, ADR-0011 C-341 (1): members"
              + " of the team see these hosts and a host-down incident gets the team). Members of"
              + " the team see these entities and the team tag of each names the team. Only the"
              + " team's entities of that kind are replaced: its other entities, and its network"
              + " devices (assigned on the device, C-307 PD-5), stay. 404 for an unknown team, 400"
              + " invalid_request (entity_ids: invalid, not_found, not_database, not_host; kind:"
              + " invalid), 400 limit_exceeded (entity_ids: too_many). Recorded as"
              + " TEAM_ENTITIES_CHANGED.")
  public ResponseEnvelope<List<EntityDtos.Entity>> replaceTeamEntities(
      @PathVariable("teamId") String teamId,
      @Parameter(description = "database (default) or host")
          @RequestParam(value = "kind", required = false)
          @Nullable String kind,
      @RequestBody(required = false) EntityDtos.TeamEntitiesRequest body,
      HttpServletRequest request) {
    UUID id = ObjectAccessPolicy.requireUuidV4(teamId, "teamId");
    EntityKind k = teamKind(kind);
    if (body == null || body.entityIds() == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("entity_ids", "required");
    }
    return ResponseEnvelope.builder(
            rows(administration.replaceTeamEntities(id, k, body.entityIds(), principal(), request)))
        .build();
  }

  /** The kind of a team entity list: database (default) or host. */
  private static EntityKind teamKind(@Nullable String kind) {
    if (kind == null || kind.isBlank() || "database".equals(kind)) {
      return EntityKind.DATABASE;
    }
    if ("host".equals(kind)) {
      return EntityKind.HOST;
    }
    throw new ApiException(ErrorCode.INVALID_REQUEST, "kind must be database or host")
        .detail("kind", "invalid");
  }

  private EntityDtos.Detail detail(EntityCatalog.Details d) {
    long id = d.view().id();
    Map<Long, EntityCatalog.UsedBy> usedBy =
        catalog.usedBy(List.of(id), catalog.visibility(principal()), EntityDtos.Entity.USED_BY_MAX);
    return EntityDtos.Detail.of(d, catalog.rowInfo(List.of(id)).get(id), usedBy.get(id));
  }

  private List<EntityDtos.Entity> rows(List<EntityView> views) {
    List<Long> ids = new ArrayList<>();
    views.forEach(v -> ids.add(v.id()));
    Map<Long, EntityCatalog.RowInfo> info = catalog.rowInfo(ids);
    Map<Long, EntityCatalog.UsedBy> usedBy =
        catalog.usedBy(ids, catalog.visibility(principal()), EntityDtos.Entity.USED_BY_MAX);
    List<EntityDtos.Entity> out = new ArrayList<>();
    for (EntityView v : views) {
      out.add(EntityDtos.Entity.of(v, info.get(v.id()), usedBy.get(v.id())));
    }
    return out;
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }
}
