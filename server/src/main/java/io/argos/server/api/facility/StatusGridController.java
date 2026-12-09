/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.facility;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The data of the {@code status_grid} dashboard widget (docs/25 section 4.1): one tile per visible
 * entity of a kind with the same status as the facility views, so the wall board, the rack and the
 * room agree.
 */
@RestController
@RequestMapping("/api/v1/status-grid")
public class StatusGridController {

  private final EntityStatusService statuses;

  public StatusGridController(EntityStatusService statuses) {
    this.statuses = statuses;
  }

  @GetMapping
  @RequiresRole(Role.VIEWER)
  @ArgosLimits(rowsMax = EntityStatusService.MAX_TILES)
  @ArgosSource({"memory:ndm_runner", "postgres:entities", "memory:instance_state"})
  @Operation(
      operationId = "status_grid_get",
      summary = "Status grid",
      description =
          "The visible entities of a kind (network_device, host or database) with their status"
              + " (down, warning, unknown, ok: the rules of the facility views) and counts by"
              + " status. team, namespace, type (device type of network devices) and tag (key or"
              + " key:value) narrow the entities, each repeatable (values of one filter are"
              + " alternatives). sort problems_first (default: down, warning, unknown, ok, then"
              + " name) or name. At most 500 tiles (more: the rest).")
  public Envelope<FacilityDtos.StatusGrid> grid(
      @Parameter(
              schema =
                  @Schema(
                      allowableValues = {"network_device", "host", "database"},
                      requiredMode = Schema.RequiredMode.REQUIRED))
          @RequestParam(value = "kind", required = false)
          @Nullable String kind,
      @RequestParam(value = "team", required = false) @Nullable List<String> team,
      @RequestParam(value = "namespace", required = false) @Nullable List<String> namespace,
      @RequestParam(value = "type", required = false) @Nullable List<String> type,
      @RequestParam(value = "tag", required = false) @Nullable List<String> tag,
      @Parameter(schema = @Schema(allowableValues = {"problems_first", "name"}))
          @RequestParam(value = "sort", required = false)
          @Nullable String sort) {
    if (kind == null || kind.isBlank()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("kind", "required");
    }
    if (!EntityStatusService.KINDS.contains(kind)) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("kind", "invalid");
    }
    String order = sort == null || sort.isBlank() ? "problems_first" : sort;
    if (!order.equals("problems_first") && !order.equals("name")) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("sort", "invalid");
    }
    EntityStatusService.GridFilter f =
        EntityStatusService.GridFilter.of(kind, team, namespace, type, tag);
    return Envelope.of(statuses.grid(FacilityController.principal(), f, order));
  }
}
