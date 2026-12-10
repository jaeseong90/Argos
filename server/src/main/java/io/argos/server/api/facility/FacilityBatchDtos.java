/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.facility;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The JSON of the facility editor v2 (docs/26 chapter 4, ADR-0011 C-328): the batch writes of an
 * edit session, the unplaced entities panel and facility find. Requests and responses are separate
 * records. Operator text (names, labels, notes) and entity names are {@code x-argos-untrusted}:
 * render as text only (SEC-131).
 */
final class FacilityBatchDtos {

  private FacilityBatchDtos() {}

  /** A client reference of a created object: 1 to 32 letters, digits, underscores, hyphens. */
  static final String REF_PATTERN = "^[A-Za-z0-9_-]{1,32}$";

  // --- room batch ---

  /** The room fields a room batch replaces. */
  @Schema(name = "FacilityRoomPatch")
  record RoomPatch(
      @Schema(
              description = "1 to 64 characters, unique in the site",
              requiredMode = RequiredMode.REQUIRED)
          String name,
      @Schema(description = "4 to 60 cells", requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("grid_cols")
          Integer gridCols,
      @Schema(description = "4 to 40 cells", requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("grid_rows")
          Integer gridRows,
      @Schema(description = "At most 256 characters") @Nullable String notes,
      @Schema(description = "The room version read", requiredMode = RequiredMode.REQUIRED)
          Integer version) {}

  /** One operation of a room batch. */
  @Schema(name = "FacilityRoomBatchOp")
  record RoomOp(
      @Schema(
              allowableValues = {"create", "update", "delete"},
              requiredMode = RequiredMode.REQUIRED)
          String op,
      @Schema(
              allowableValues = {"rack", "structure"},
              requiredMode = RequiredMode.REQUIRED)
          String target,
      @Schema(description = "The rack or structure (update, delete)") @Nullable String id,
      @Schema(description = "The version read (update, delete)") @Nullable Integer version,
      @Schema(
              description =
                  "A client reference of a created object, echoed in created[] with its new id",
              pattern = REF_PATTERN)
          @Nullable String ref,
      @Schema(description = "Rack: 1 to 32 characters, unique in the room") @Nullable String name,
      @Schema(description = "Rack: 1 to 60, default 42") @JsonProperty("u_height")
          @Nullable Integer uHeight,
      @Schema(
              allowableValues = {"bottom_up", "top_down"},
              description = "Rack: default bottom_up")
          @Nullable String numbering,
      @Schema(description = "Column, 0-based") @Nullable Integer x,
      @Schema(description = "Row, 0-based") @Nullable Integer y,
      @Schema(description = "Rack: 1 or 2 (default 1); structure: 1 to 60") @Nullable Integer w,
      @Schema(description = "Rack: 1 or 2 (default 1); structure: 1 to 40") @Nullable Integer h,
      @Schema(
              allowableValues = {"N", "E", "S", "W"},
              description = "Rack: default S")
          @Nullable String facing,
      @Schema(description = "Rack: at most 256 characters") @Nullable String notes,
      @Schema(
              allowableValues = {
                "aisle", "wall", "door", "ups", "cooling", "pillar", "pdu", "other"
              },
              description = "Structure: required")
          @Nullable String kind,
      @Schema(description = "Structure: at most 32 characters") @Nullable String label) {}

  /** {@code POST /facility/rooms/{roomId}/batch}. */
  @Schema(name = "FacilityRoomBatchRequest")
  record RoomBatchRequest(
      @Schema(description = "Replace the room's name, grid and notes too") @Nullable RoomPatch room,
      @Schema(description = "At most 500", requiredMode = RequiredMode.REQUIRED) List<RoomOp> ops,
      @Schema(description = "Validate only (default false)") @JsonProperty("dry_run")
          @Nullable Boolean dryRun) {}

  // --- rack batch ---

  /** One operation of a rack batch. */
  @Schema(name = "FacilityRackBatchOp")
  record RackOp(
      @Schema(
              allowableValues = {"create", "update", "delete"},
              requiredMode = RequiredMode.REQUIRED)
          String op,
      @Schema(description = "The item (update, delete)") @Nullable String id,
      @Schema(description = "The version read (update, delete)") @Nullable Integer version,
      @Schema(
              description =
                  "A client reference of a created item, echoed in created[] with its new id",
              pattern = REF_PATTERN)
          @Nullable String ref,
      @Schema(description = "The lowest U it occupies, from 1") @JsonProperty("u_start")
          @Nullable Integer uStart,
      @Schema(description = "1 to 20, default 1") @JsonProperty("u_size") @Nullable Integer uSize,
      @Schema(allowableValues = {"front", "rear", "full"}) @Nullable String face,
      @Schema(
              allowableValues = {"device", "patch_panel", "blank", "pdu", "other"},
              description = "Default device with an entity, other without")
          @Nullable String kind,
      @Schema(
              description = "A visible network_device, host or database entity",
              pattern = FacilityDtos.ENTITY_ID_PATTERN)
          @JsonProperty("entity_id")
          @Nullable String entityId,
      @Schema(description = "At most 64 characters; required without entity")
          @Nullable String label,
      @Schema(description = "At most 256 characters") @Nullable String notes) {}

  /** {@code POST /facility/racks/{rackId}/batch}. */
  @Schema(name = "FacilityRackBatchRequest")
  record RackBatchRequest(
      @Schema(description = "At most 200", requiredMode = RequiredMode.REQUIRED) List<RackOp> ops,
      @Schema(description = "Validate only (default false)") @JsonProperty("dry_run")
          @Nullable Boolean dryRun) {}

  // --- results ---

  /** An object a batch created. */
  @Schema(name = "FacilityBatchCreated")
  record Created(
      @Schema(description = "The op's index", requiredMode = RequiredMode.REQUIRED) int op,
      @Schema(description = "The op's ref") @Nullable String ref,
      @Schema(
              allowableValues = {"rack", "structure", "item"},
              requiredMode = RequiredMode.REQUIRED)
          @ArgosUntrusted
          String target,
      @Schema(description = "The new id", requiredMode = RequiredMode.REQUIRED) String id) {}

  /** What a batch did (or would do on a dry run). */
  @Schema(name = "FacilityBatchCounts")
  record Counts(
      @Schema(requiredMode = RequiredMode.REQUIRED) int created,
      @Schema(requiredMode = RequiredMode.REQUIRED) int updated,
      @Schema(requiredMode = RequiredMode.REQUIRED) int deleted) {}

  /** {@code POST /facility/rooms/{roomId}/batch}. */
  @Schema(name = "FacilityRoomBatchResult")
  record RoomBatchResult(
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("dry_run") boolean dryRun,
      @Schema(requiredMode = RequiredMode.REQUIRED) Counts counts,
      @Schema(description = "Empty on a dry run", requiredMode = RequiredMode.REQUIRED)
          List<Created> created,
      @Schema(description = "The room after the batch; null on a dry run")
          FacilityDtos.@Nullable Room room) {}

  /** {@code POST /facility/racks/{rackId}/batch}. */
  @Schema(name = "FacilityRackBatchResult")
  record RackBatchResult(
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("dry_run") boolean dryRun,
      @Schema(requiredMode = RequiredMode.REQUIRED) Counts counts,
      @Schema(description = "Empty on a dry run", requiredMode = RequiredMode.REQUIRED)
          List<Created> created,
      @Schema(description = "The rack after the batch; null on a dry run")
          FacilityDtos.@Nullable Rack rack) {}

  // --- unplaced and find ---

  /** A monitored entity no rack holds. */
  @Schema(name = "FacilityUnplacedEntity")
  record Unplaced(
      @Schema(requiredMode = RequiredMode.REQUIRED) FacilityDtos.EntityRef entity,
      @Schema(
              allowableValues = {"down", "warning", "unknown", "ok"},
              requiredMode = RequiredMode.REQUIRED)
          String status) {}

  /** One place facility find found. */
  @Schema(name = "FacilitySearchHit")
  record SearchHit(
      @Schema(
              description =
                  "entity: a mounted entity's name or address; label: an item's label; rack: a"
                      + " rack's name",
              allowableValues = {"entity", "label", "rack"},
              requiredMode = RequiredMode.REQUIRED)
          String match,
      @Schema(description = "The mounted entity (match entity)")
          FacilityDtos.@Nullable EntityRef entity,
      @Schema(description = "The item's label") @ArgosUntrusted @Nullable String label,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("site_id") String siteId,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String site,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("room_id") String roomId,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String room,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("rack_id") String rackId,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String rack,
      @Schema(description = "The item (match entity or label)") @JsonProperty("item_id")
          @Nullable String itemId,
      @JsonProperty("u_start") @Nullable Integer uStart,
      @JsonProperty("u_size") @Nullable Integer uSize,
      @Schema(allowableValues = {"front", "rear", "full"}) @Nullable String face) {}
}
