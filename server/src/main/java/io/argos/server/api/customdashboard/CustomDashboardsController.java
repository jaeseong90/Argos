/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.customdashboard;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.ObjectAccessPolicy;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.customdashboard.CustomDashboardService;
import io.argos.server.customdashboard.DashboardDefinitions;
import io.argos.server.storage.postgres.customdashboard.DashboardRepository.DashboardRow;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * User-defined dashboards: {@code /api/v1/dashboards} (F-U15, ADR-0010 C-266; 14 §4.18, 15 §9.14).
 * Every signed-in role lists, reads, creates and duplicates; the owner and administrators change
 * and delete ({@link CustomDashboardService}, 16 §7.10, §7.11). Writes take the session cookie and
 * the CSRF header like every other write (14 §2.2).
 *
 * <p>Dashboards are views over data Argos already collects and change neither collection, alerting
 * nor access, so their changes write no audit event ({@code x-argos-audit: none}; the 16 §11.1
 * catalogue is closed, C-238 (5)).
 */
@RestController
@RequestMapping("/api/v1/dashboards")
@RequiresRole(Role.VIEWER)
public class CustomDashboardsController {

  private static final String NO_AUDIT =
      "A dashboard is a user's view of collected data and changes neither collection, alerting"
          + " nor access (16 §11.1 closed catalogue, ADR-0010 C-266)";

  private static final Set<String> CREATE_FIELDS =
      Set.of("title", "description", "visibility", "definition", "team_ids");
  private static final Set<String> UPDATE_FIELDS =
      Set.of("title", "description", "visibility", "definition", "revision", "team_ids");
  private static final Set<String> DUPLICATE_FIELDS = Set.of("title");

  private final CustomDashboardService service;

  public CustomDashboardsController(CustomDashboardService service) {
    this.service = service;
  }

  /** The caller's dashboards and the shared ones. */
  @GetMapping
  @Operation(
      operationId = "custom_dashboards_list",
      summary = "Custom dashboards",
      description =
          "The caller's own dashboards and every shared one, newest change first, at most 500"
              + " (meta.truncated at the limit), without definitions.")
  @ArgosLimits(rowsMax = CustomDashboardService.MAX_LIST, timeoutS = 10)
  @ArgosSource({"postgres:dashboards"})
  public Envelope<List<CustomDashboardDtos.Summary>> list() {
    ArgosPrincipal p = principal();
    CustomDashboardService.Listing listing = service.list(p);
    List<CustomDashboardDtos.Summary> out =
        listing.rows().stream().map(r -> CustomDashboardDtos.Summary.of(r, p)).toList();
    return Envelope.of(out, listing.truncated());
  }

  /** Creates a dashboard owned by the caller. */
  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  @ArgosAudit(none = NO_AUDIT)
  @Operation(
      operationId = "custom_dashboards_create",
      summary = "Create a custom dashboard",
      description =
          "The caller owns it. 400 invalid_request with one detail per invalid field (unknown"
              + " fields included), limit_exceeded above 50 widgets, payload_too_large above"
              + " 256 KB; 409 invalid_state (detail dashboards: too_many) when the caller owns"
              + " 100 dashboards.")
  public Envelope<CustomDashboardDtos.Dashboard> create(
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              required = true,
              content =
                  @Content(
                      schema = @Schema(implementation = CustomDashboardDtos.CreateRequest.class)))
          @RequestBody(required = false)
          @Nullable JsonNode body) {
    JsonNode b = object(body, CREATE_FIELDS);
    ArgosPrincipal p = principal();
    CustomDashboardService.Draft draft =
        new CustomDashboardService.Draft(
            DashboardDefinitions.title(text(b, "title")),
            DashboardDefinitions.description(text(b, "description")),
            DashboardDefinitions.visibility(text(b, "visibility")),
            DashboardDefinitions.validate(b.get("definition")),
            teamIds(b.get("team_ids")));
    return Envelope.of(CustomDashboardDtos.Dashboard.of(service.create(p, draft), p));
  }

  /** One dashboard with its definition. */
  @GetMapping("/{dashboardId}")
  @Operation(
      operationId = "custom_dashboards_get",
      summary = "One custom dashboard",
      description =
          "404 not_found when it does not exist or is another user's private dashboard"
              + " (administrators included: existence stays hidden).")
  @ArgosLimits(rowsMax = 1, timeoutS = 10)
  @ArgosSource({"postgres:dashboards"})
  public Envelope<CustomDashboardDtos.Dashboard> get(
      @PathVariable("dashboardId") String dashboardId) {
    ArgosPrincipal p = principal();
    return Envelope.of(CustomDashboardDtos.Dashboard.of(service.get(p, id(dashboardId)), p));
  }

  /** Replaces a dashboard (owner or administrator). */
  @PutMapping("/{dashboardId}")
  @ArgosAudit(none = NO_AUDIT)
  @Operation(
      operationId = "custom_dashboards_update",
      summary = "Replace a custom dashboard",
      description =
          "The owner or an administrator (403 not_owner otherwise). The whole dashboard with the"
              + " revision it was read at; 409 invalid_state (detail revision: conflict) when it"
              + " changed since, nothing is changed then. Validation as for create.")
  public Envelope<CustomDashboardDtos.Dashboard> update(
      @PathVariable("dashboardId") String dashboardId,
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              required = true,
              content =
                  @Content(
                      schema = @Schema(implementation = CustomDashboardDtos.UpdateRequest.class)))
          @RequestBody(required = false)
          @Nullable JsonNode body) {
    UUID id = id(dashboardId);
    JsonNode b = object(body, UPDATE_FIELDS);
    ArgosPrincipal p = principal();
    int revision = revision(b.get("revision"));
    String visibilityText = text(b, "visibility");
    if (visibilityText == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The dashboard is invalid")
          .detail("visibility", "required");
    }
    CustomDashboardService.Draft draft =
        new CustomDashboardService.Draft(
            DashboardDefinitions.title(text(b, "title")),
            DashboardDefinitions.description(text(b, "description")),
            DashboardDefinitions.visibility(visibilityText),
            DashboardDefinitions.validate(b.get("definition")),
            teamIds(b.get("team_ids")));
    return Envelope.of(CustomDashboardDtos.Dashboard.of(service.update(p, id, revision, draft), p));
  }

  /** Deletes a dashboard (owner or administrator). */
  @DeleteMapping("/{dashboardId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @ArgosAudit(none = NO_AUDIT)
  @Operation(
      operationId = "custom_dashboards_delete",
      summary = "Delete a custom dashboard",
      description = "The owner or an administrator (403 not_owner otherwise).")
  public void delete(@PathVariable("dashboardId") String dashboardId) {
    service.delete(principal(), id(dashboardId));
  }

  /** Copies a readable dashboard into a new private dashboard of the caller. */
  @PostMapping("/{dashboardId}/duplicate")
  @ResponseStatus(HttpStatus.CREATED)
  @ArgosAudit(none = NO_AUDIT)
  @Operation(
      operationId = "custom_dashboards_duplicate",
      summary = "Duplicate a custom dashboard",
      description =
          "Any dashboard the caller can read; the copy is the caller's and private. The body is"
              + " optional ({title}); 409 invalid_state when the caller owns 100 dashboards.")
  public Envelope<CustomDashboardDtos.Dashboard> duplicate(
      @PathVariable("dashboardId") String dashboardId,
      @io.swagger.v3.oas.annotations.parameters.RequestBody(
              content =
                  @Content(
                      schema =
                          @Schema(implementation = CustomDashboardDtos.DuplicateRequest.class)))
          @RequestBody(required = false)
          @Nullable JsonNode body) {
    UUID id = id(dashboardId);
    String title = null;
    if (body != null && !body.isNull()) {
      JsonNode b = object(body, DUPLICATE_FIELDS);
      String t = text(b, "title");
      title = t == null ? null : DashboardDefinitions.title(t);
    }
    ArgosPrincipal p = principal();
    DashboardRow copy = service.duplicate(p, id, title);
    return Envelope.of(CustomDashboardDtos.Dashboard.of(copy, p));
  }

  /**
   * {@code team_ids}: an array of at most {@value CustomDashboardService#MAX_TEAMS} team ids
   * (UUIDv4), duplicates dropped; absent or null is none.
   *
   * @throws ApiException 400 {@code invalid_request} ({@code team_ids: invalid}), 400 {@code
   *     limit_exceeded} ({@code team_ids: too_many})
   */
  private static List<UUID> teamIds(@Nullable JsonNode node) {
    if (node == null || node.isNull()) {
      return List.of();
    }
    if (!node.isArray()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The dashboard is invalid")
          .detail("team_ids", "invalid");
    }
    if (node.size() > CustomDashboardService.MAX_TEAMS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 10 teams")
          .detail("team_ids", "too_many");
    }
    Set<UUID> out = new LinkedHashSet<>();
    for (JsonNode item : node) {
      if (!item.isString() || !ObjectAccessPolicy.isUuidV4(item.asString())) {
        throw new ApiException(ErrorCode.INVALID_REQUEST, "The dashboard is invalid")
            .detail("team_ids", "invalid");
      }
      out.add(UUID.fromString(item.asString()));
    }
    return List.copyOf(out);
  }

  /** The body as an object with only the {@code allowed} fields. */
  private static JsonNode object(@Nullable JsonNode body, Set<String> allowed) {
    if (body == null || !body.isObject()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The body must be a JSON object")
          .detail("body", "required");
    }
    ApiException unknown = null;
    for (String f : body.propertyNames()) {
      if (!allowed.contains(f)) {
        if (unknown == null) {
          unknown = new ApiException(ErrorCode.INVALID_REQUEST, "The dashboard is invalid");
        }
        unknown.detail(f, "unknown_field");
      }
    }
    if (unknown != null) {
      throw unknown;
    }
    return body;
  }

  /** A string field, or null when absent or null. */
  private static @Nullable String text(JsonNode b, String field) {
    JsonNode v = b.get(field);
    if (v == null || v.isNull()) {
      return null;
    }
    if (!v.isString()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The dashboard is invalid")
          .detail(field, "not_a_string");
    }
    return v.asString();
  }

  private static int revision(@Nullable JsonNode v) {
    if (v == null || v.isNull()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The dashboard is invalid")
          .detail("revision", "required");
    }
    if (!v.isIntegralNumber() || !v.canConvertToInt() || v.asInt() < 1) {
      throw new ApiException(ErrorCode.INVALID_REQUEST, "The dashboard is invalid")
          .detail("revision", "invalid");
    }
    return v.asInt();
  }

  private static UUID id(String text) {
    return ObjectAccessPolicy.requireUuidV4(text, "dashboardId");
  }

  private static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }
}
