/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.customdashboard;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.customdashboard.CustomDashboardService;
import io.argos.server.customdashboard.DashboardDefinitions;
import io.argos.server.storage.postgres.customdashboard.DashboardRepository.DashboardRow;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Bodies of {@code /api/v1/dashboards} (14 §4.18, 15 §9.14, ADR-0010 C-266). Requests are read as
 * JSON and validated field by field (unknown fields answer {@code 400 invalid_request}); the {@code
 * *Request} records here only document them. Request and response records are separate types (a
 * component schema is either a request or a response). Titles, descriptions, names and every string
 * of a definition are user content: clients render them as text only (16 §9).
 */
final class CustomDashboardDtos {

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final TypeReference<Map<String, Object>> OBJECT = new TypeReference<>() {};

  private static final String DEFINITION_DESCRIPTION =
      "The layout and widgets (15 §9.14): {version: 1, variables: {apps: [app id], env, instance},"
          + " widgets: [{id, type: timeseries|number|toplist|table|xlog|active|alerts|note, title,"
          + " x 0-11, y, w 2-12 (x + w <= 12), h 1-4, options}]}. At most 50 widgets and 256 KB of"
          + " compact JSON; unknown fields are refused. Widget data comes from the collected"
          + " catalogue: dashboard API series, instance metric names and statistics sort fields"
          + " (no query language). Applications and instances are ids or the variables $apps and"
          + " $instance.";

  private CustomDashboardDtos() {}

  // --- requests (documentation of the JSON the controller reads) -------------------------------

  /** {@code POST /dashboards}. */
  @Schema(name = "CustomDashboardCreateRequest")
  record CreateRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED, minLength = 1, maxLength = 120) String title,
      @Schema(maxLength = 500, description = "Line breaks allowed; blank is none")
          @Nullable String description,
      @Schema(
              allowableValues = {"private", "shared"},
              description = "private (default): the owner only; shared: every signed-in user")
          @Nullable String visibility,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = DEFINITION_DESCRIPTION)
          Map<String, Object> definition) {}

  /** {@code PUT /dashboards/{dashboardId}}: the whole dashboard and the revision it was read at. */
  @Schema(name = "CustomDashboardUpdateRequest")
  record UpdateRequest(
      @Schema(requiredMode = RequiredMode.REQUIRED, minLength = 1, maxLength = 120) String title,
      @Schema(maxLength = 500, description = "Line breaks allowed; blank or absent is none")
          @Nullable String description,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              allowableValues = {"private", "shared"})
          String visibility,
      @Schema(requiredMode = RequiredMode.REQUIRED, description = DEFINITION_DESCRIPTION)
          Map<String, Object> definition,
      @Schema(
              requiredMode = RequiredMode.REQUIRED,
              minimum = "1",
              description =
                  "The revision the client read; 409 invalid_state (detail revision: conflict)"
                      + " when the dashboard changed since")
          Integer revision) {}

  /** {@code POST /dashboards/{dashboardId}/duplicate}. */
  @Schema(name = "CustomDashboardDuplicateRequest")
  record DuplicateRequest(
      @Schema(maxLength = 120, description = "The copy's title; absent: the source's title")
          @Nullable String title) {}

  // --- responses -------------------------------------------------------------------------------

  /** One dashboard of the list (no definition). */
  @Schema(name = "CustomDashboardSummary")
  record Summary(
      @JsonProperty("dashboard_id") String dashboardId,
      @ArgosUntrusted String title,
      @ArgosUntrusted @Nullable String description,
      @Schema(allowableValues = {"private", "shared"}) String visibility,
      @JsonProperty("owner_id") String ownerId,
      @JsonProperty("owner_name") @ArgosUntrusted String ownerName,
      @Schema(description = "The caller may change and delete it (owner or administrator)")
          @JsonProperty("can_edit")
          boolean canEdit,
      int revision,
      @JsonProperty("widget_count") int widgetCount,
      @JsonProperty("created_at") Instant createdAt,
      @JsonProperty("updated_at") Instant updatedAt,
      @JsonProperty("updated_by_name") @ArgosUntrusted @Nullable String updatedByName) {

    static Summary of(DashboardRow r, ArgosPrincipal p) {
      return new Summary(
          r.id().toString(),
          r.title(),
          r.description(),
          r.visibility(),
          r.ownerId().toString(),
          r.ownerName(),
          CustomDashboardService.editable(p, r),
          r.revision(),
          r.widgetCount(),
          millis(r.createdAt()),
          millis(r.updatedAt()),
          r.updatedByName());
    }
  }

  /** A dashboard with its definition. */
  @Schema(name = "CustomDashboard")
  record Dashboard(
      @JsonProperty("dashboard_id") String dashboardId,
      @ArgosUntrusted String title,
      @ArgosUntrusted @Nullable String description,
      @Schema(allowableValues = {"private", "shared"}) String visibility,
      @JsonProperty("owner_id") String ownerId,
      @JsonProperty("owner_name") @ArgosUntrusted String ownerName,
      @Schema(description = "The caller may change and delete it (owner or administrator)")
          @JsonProperty("can_edit")
          boolean canEdit,
      @Schema(description = "Raised by every update; send it back with PUT") int revision,
      @JsonProperty("definition_version") int definitionVersion,
      @JsonProperty("widget_count") int widgetCount,
      @JsonProperty("created_at") Instant createdAt,
      @JsonProperty("updated_at") Instant updatedAt,
      @JsonProperty("updated_by_name") @ArgosUntrusted @Nullable String updatedByName,
      @Schema(description = DEFINITION_DESCRIPTION) Map<String, Object> definition) {

    static Dashboard of(DashboardRow r, ArgosPrincipal p) {
      String json = Objects.requireNonNull(r.definitionJson(), "definition");
      return new Dashboard(
          r.id().toString(),
          r.title(),
          r.description(),
          r.visibility(),
          r.ownerId().toString(),
          r.ownerName(),
          CustomDashboardService.editable(p, r),
          r.revision(),
          r.definitionVersion(),
          r.widgetCount(),
          millis(r.createdAt()),
          millis(r.updatedAt()),
          r.updatedByName(),
          JSON.convertValue(DashboardDefinitions.parseStored(json), OBJECT));
    }
  }

  private static Instant millis(Instant instant) {
    return instant.truncatedTo(ChronoUnit.MILLIS);
  }
}
