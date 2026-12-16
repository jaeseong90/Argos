/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.entities;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.CursorCodec;
import io.argos.server.api.query.QueryLimits;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.entity.EntityCatalog;
import io.argos.server.entity.EntityTagRules;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.entity.api.EntityKind;
import io.argos.server.entity.api.EntityView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The entity catalog API (ADR-0011 C-295 (1), C-301; 14 §4.23): {@code GET /api/v1/entities},
 * {@code /{entityId}} and {@code /{entityId}/relations}. Every answer follows the entity visibility
 * of C-289 ({@code EntityAccess}): an entity the user may not see answers 404 {@code not_found}
 * exactly like an unknown one, lists and relations leave hidden entities out without saying so.
 * Memory only: the catalog never reads a store on these paths.
 */
@RestController
@RequestMapping("/api/v1/entities")
@RequiresRole(Role.VIEWER)
public class EntitiesController {

  /** Rows of a page by default. */
  static final int DEFAULT_LIMIT = 50;

  /** Rows of a page at most (C-295 (1)). */
  static final int MAX_LIMIT = 200;

  /** Tag filters of one request at most. */
  static final int MAX_TAG_FILTERS = 10;

  /** Relations of one answer at most. */
  static final int MAX_RELATIONS = 1_000;

  /** Longest {@code q}. */
  static final int MAX_Q_CHARS = 128;

  /** Characters of the name kept in a cursor (the id finds the row; the name is the fallback). */
  static final int CURSOR_NAME_CHARS = 60;

  static final String OPERATION = "entities_list";

  private final EntityCatalog catalog;
  private final CursorCodec cursors;

  public EntitiesController(EntityCatalog catalog, CursorCodec cursors) {
    this.catalog = catalog;
    this.cursors = cursors;
  }

  /** A page of entities. */
  @GetMapping
  @Operation(
      operationId = "entities_list",
      summary = "Entities",
      description =
          "The entities the user may see (C-289) in (kind, name, id) order. kind: service,"
              + " instance, host, database, network_device, network_interface or aws_resource"
              + " (C-347: an AWS resource of an account connection's extra CloudWatch metrics or"
              + " the account and region that carries aws_collection_ok). q: part of the name or identity, ignoring case (at"
              + " most 128 characters). tag=key:value, repeated (at most 10): every key must match,"
              + " values of one key are alternatives; tag=key: (empty value) asks for the key with"
              + " any value; tag=team:NAME matches any team of an entity. team: a team id or"
              + " mine (the teams of the caller). Pages of limit (default 50, at"
              + " most 200) continue with cursor = meta.next_cursor.")
  @ArgosLimits(rowsMax = MAX_LIMIT)
  @ArgosSource({"memory:entity_catalog"})
  public ResponseEnvelope<List<EntityDtos.Entity>> list(
      @Parameter(
              description = "service, instance, host or database",
              schema =
                  @Schema(
                      allowableValues = {
                        "service",
                        "instance",
                        "host",
                        "database",
                        "network_device",
                        "network_interface",
                        "aws_resource"
                      }))
          @RequestParam(value = "kind", required = false)
          String kind,
      @Parameter(description = "Part of the name or identity, ignoring case")
          @RequestParam(value = "q", required = false)
          String q,
      @Parameter(description = "key:value, repeated") @RequestParam(value = "tag", required = false)
          List<String> tags,
      @Parameter(
              description =
                  "A team id (UUIDv4) or mine (the teams of the caller): entities that belong to"
                      + " it, assigned or through their applications")
          @RequestParam(value = "team", required = false)
          String team,
      @Parameter(description = "The service and instances of this application")
          @RequestParam(value = "app_id", required = false)
          Integer appId,
      @Parameter(description = "The entity of this instance")
          @RequestParam(value = "instance_id", required = false)
          Integer instanceId,
      @RequestParam(value = "cursor", required = false) String cursor,
      @Parameter(description = "Rows of a page, at most 200 (default 50)")
          @RequestParam(value = "limit", required = false)
          Integer limit) {
    ArgosPrincipal principal = principal();
    EntityKind k = kind(kind);
    String text = QueryLimits.text("q", q);
    if (text != null && text.strip().length() > MAX_Q_CHARS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "q is longer than 128 characters")
          .detail("q", "too_long");
    }
    Map<String, List<String>> filters = filters(tags);
    Set<UUID> teams = teams(team, principal);
    int n = QueryLimits.limit("limit", limit, DEFAULT_LIMIT, MAX_LIMIT);
    if ((appId != null && appId <= 0) || (instanceId != null && instanceId <= 0)) {
      throw new ApiException(ErrorCode.FILTER_INVALID, "app_id and instance_id are positive")
          .detail(appId != null && appId <= 0 ? "app_id" : "instance_id", "must_be_positive");
    }
    String scope = scope(k, text, filters, team + "|" + appId + "|" + instanceId);
    EntityCatalog.ListKey after = null;
    String c = QueryLimits.text("cursor", cursor);
    if (c != null && !c.isEmpty()) {
      after = after(cursors.decode(scope, c));
    }
    EntityCatalog.Visibility visibility = catalog.visibility(principal);
    EntityCatalog.Page<EntityView> page =
        catalog.list(k, text, filters, teams, appId, instanceId, visibility, after, n);
    List<Long> ids = new ArrayList<>();
    page.items().forEach(v -> ids.add(v.id()));
    Map<Long, EntityCatalog.RowInfo> info = catalog.rowInfo(ids);
    Map<Long, EntityCatalog.UsedBy> usedBy =
        catalog.usedBy(ids, visibility, EntityDtos.Entity.USED_BY_MAX);
    List<EntityDtos.Entity> out = new ArrayList<>();
    for (EntityView v : page.items()) {
      out.add(EntityDtos.Entity.of(v, info.get(v.id()), usedBy.get(v.id())));
    }
    String next = null;
    if (page.more() && !page.items().isEmpty()) {
      EntityView last = page.items().get(page.items().size() - 1);
      String name = last.name().toLowerCase(Locale.ROOT);
      next =
          cursors.encode(
              scope,
              List.of(
                  EntityIds.format(last.id()),
                  last.kind().key(),
                  name.length() <= CURSOR_NAME_CHARS
                      ? name
                      : name.substring(0, CURSOR_NAME_CHARS)));
    }
    return ResponseEnvelope.builder(out).truncated(page.more()).nextCursor(next).build();
  }

  /** One entity. */
  @GetMapping("/{entityId}")
  @Operation(
      operationId = "entities_get",
      summary = "An entity",
      description =
          "The entity with its operator tags, the teams it is assigned to and its aliases. 404"
              + " not_found for an unknown entity and for one the user may not see.")
  @ArgosSource({"memory:entity_catalog"})
  public ResponseEnvelope<EntityDtos.Detail> get(
      @Parameter(
              description = "Unsigned decimal entity id",
              schema = @Schema(pattern = EntityDtos.ID_PATTERN))
          @PathVariable("entityId")
          String entityId) {
    long id = visibleId(entityId);
    EntityCatalog.Details d =
        catalog.details(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    Map<Long, EntityCatalog.UsedBy> usedBy =
        catalog.usedBy(List.of(id), catalog.visibility(principal()), EntityDtos.Entity.USED_BY_MAX);
    return ResponseEnvelope.builder(
            EntityDtos.Detail.of(d, catalog.rowInfo(List.of(id)).get(id), usedBy.get(id)))
        .build();
  }

  /** The relations of an entity. */
  @GetMapping("/{entityId}/relations")
  @Operation(
      operationId = "entities_relations",
      summary = "Relations of an entity",
      description =
          "The relations in both directions whose other end the user may see: instance_of,"
              + " runs_on, uses, hosted_on, calls and member_of (direction out: this entity is the"
              + " source). One row per relation and other end (the most recently seen producer),"
              + " by relation and name, at most 1,000 (meta.truncated beyond).")
  @ArgosLimits(rowsMax = MAX_RELATIONS)
  @ArgosSource({"memory:entity_catalog"})
  public ResponseEnvelope<List<EntityDtos.Relation>> relations(
      @Parameter(
              description = "Unsigned decimal entity id",
              schema = @Schema(pattern = EntityDtos.ID_PATTERN))
          @PathVariable("entityId")
          String entityId) {
    ArgosPrincipal principal = principal();
    long id = visibleId(entityId);
    EntityCatalog.Visibility visibility = catalog.visibility(principal);
    EntityCatalog.Page<EntityCatalog.RelationView> page =
        catalog.relationViews(id, visibility, MAX_RELATIONS);
    List<Long> ids = new ArrayList<>();
    page.items().forEach(r -> ids.add(r.other().id()));
    Map<Long, EntityCatalog.RowInfo> info = catalog.rowInfo(ids);
    Map<Long, EntityCatalog.UsedBy> usedBy =
        catalog.usedBy(ids, visibility, EntityDtos.Entity.USED_BY_MAX);
    List<EntityDtos.Relation> out = new ArrayList<>();
    for (EntityCatalog.RelationView r : page.items()) {
      EntityCatalog.RowInfo ri = info.get(r.other().id());
      out.add(
          new EntityDtos.Relation(
              r.relation().key(),
              r.outgoing() ? "out" : "in",
              EntityDtos.Entity.of(r.other(), ri, usedBy.get(r.other().id())),
              r.source(),
              EntityDtos.millis(r.firstSeen()),
              EntityDtos.millis(r.lastSeen())));
    }
    return ResponseEnvelope.builder(out).truncated(page.more()).build();
  }

  // --- helpers --------------------------------------------------------------------------------

  private long visibleId(String text) {
    long id = parseId(text);
    if (!catalog.canSee(principal(), id)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return id;
  }

  /** An entity id of a path; 400 {@code invalid_request} ({@code entityId: invalid}) otherwise. */
  static long parseId(String text) {
    try {
      return EntityIds.parse(text);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The entity id is an unsigned decimal")
          .detail("entityId", "invalid");
    }
  }

  private static @Nullable EntityKind kind(@Nullable String kind) {
    if (kind == null || kind.isBlank()) {
      return null;
    }
    try {
      return EntityKind.of(kind);
    } catch (IllegalArgumentException e) {
      throw new ApiException(
              ErrorCode.FILTER_INVALID, "kind is service, instance, host or database")
          .detail("kind", "unsupported_value");
    }
  }

  /** The tag filters of {@code tag=key:value} parameters. */
  static Map<String, List<String>> filters(@Nullable List<String> tags) {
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

  private EntityCatalog.@Nullable ListKey after(List<String> values) {
    if (values.size() != 3) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("cursor", "invalid");
    }
    long id;
    EntityKind kind;
    try {
      id = EntityIds.parse(values.get(0));
      kind = EntityKind.of(values.get(1));
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.FILTER_INVALID).detail("cursor", "invalid");
    }
    // The row of the cursor where it is now (its name may have changed); the stored key when it
    // is gone.
    return catalog
        .find(id)
        .map(EntityCatalog.ListKey::of)
        .orElse(new EntityCatalog.ListKey(kind, values.get(2), id));
  }

  /** The team filter: a team id, or the teams of the caller for {@code mine}; null for none. */
  private @Nullable Set<UUID> teams(@Nullable String team, ArgosPrincipal principal) {
    if (team == null || team.isBlank()) {
      return null;
    }
    if ("mine".equals(team.strip())) {
      return catalog.teamsOfUser(principal.userId());
    }
    if (!ObjectAccessPolicy.isUuidV4(team.strip())) {
      throw new ApiException(ErrorCode.FILTER_INVALID, "team is a team id or mine")
          .detail("team", "invalid");
    }
    return Set.of(UUID.fromString(team.strip()));
  }

  private static String scope(
      @Nullable EntityKind kind,
      @Nullable String q,
      Map<String, List<String>> filters,
      @Nullable String team) {
    Map<String, Object> parts = new LinkedHashMap<>();
    parts.put("team", team == null ? "" : team.strip());
    parts.put("kind", kind == null ? "" : kind.key());
    parts.put("q", q == null ? "" : q.strip().toLowerCase(Locale.ROOT));
    parts.put("tags", filters.toString());
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256")
              .digest(parts.toString().getBytes(StandardCharsets.UTF_8));
      return OPERATION + "|" + HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }
}
