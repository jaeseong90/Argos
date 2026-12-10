/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.facility;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.argos.server.api.openapi.ArgosUntrusted;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.RequiredMode;
import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * The JSON of the facility API ({@code /api/v1/facility}, {@code /api/v1/status-grid}; docs/25
 * sections 1, 3, 4.1, ADR-0011 C-322). Operator text (names, descriptions, labels, notes) and
 * entity names are {@code x-argos-untrusted}: render as text only (SEC-131). An entity the user may
 * not see is a {@code hidden} item without name, label, status or metrics (SEC-132). Writes carry
 * the {@code version} read (409 {@code version_conflict}). Request and response records are
 * separate.
 */
final class FacilityDtos {

  private FacilityDtos() {}

  /** An entity id: unsigned decimal. */
  static final String ENTITY_ID_PATTERN = "^[0-9]{1,20}$";

  /** The status values of an entity, a rack or a room. */
  static final String STATUS_DOC =
      "down > warning > unknown > ok (the worst of the visible mounted entities); empty for a rack"
          + " without a visible entity";

  // --- shared ---

  /** Entities by status (visible ones), and the hidden and deleted ones. */
  @Schema(name = "FacilityCounts")
  record Counts(
      @Schema(requiredMode = RequiredMode.REQUIRED) int down,
      @Schema(requiredMode = RequiredMode.REQUIRED) int warning,
      @Schema(requiredMode = RequiredMode.REQUIRED) int unknown,
      @Schema(requiredMode = RequiredMode.REQUIRED) int ok,
      @Schema(
              description = "Mounted entities the user may not see (no status)",
              requiredMode = RequiredMode.REQUIRED)
          int hidden,
      @Schema(description = "Items whose entity was deleted", requiredMode = RequiredMode.REQUIRED)
          int deleted) {}

  /**
   * The key figures of a mounted entity; which are set depends on the kind (docs/25 3.2): network
   * devices CPU, memory, temperature, interfaces and open alerts; hosts CPU, memory, disk and
   * instances; databases the collection status, active and blocked sessions.
   */
  @Schema(name = "FacilityMetrics")
  record Metrics(
      @JsonProperty("cpu_percent") @Nullable Double cpuPercent,
      @JsonProperty("memory_percent") @Nullable Double memoryPercent,
      @Schema(description = "The highest temperature sensor of a device, Celsius")
          @JsonProperty("temperature_max_c")
          @Nullable Double temperatureMaxC,
      @JsonProperty("interfaces_up") @Nullable Integer interfacesUp,
      @JsonProperty("interfaces_total") @Nullable Integer interfacesTotal,
      @JsonProperty("open_alerts") @Nullable Integer openAlerts,
      @Schema(description = "The fullest disk of a host, percent") @JsonProperty("disk_max_percent")
          @Nullable Double diskMaxPercent,
      @Schema(description = "Agent instances on a host") @Nullable Integer instances,
      @Schema(
              description = "The collection status of a database",
              allowableValues = {"ok", "warning", "critical", "unknown", "not_monitored"})
          @JsonProperty("collection_status")
          @Nullable String collectionStatus,
      @Schema(description = "Active sessions of a database (DB load)")
          @JsonProperty("active_sessions")
          @Nullable Double activeSessions,
      @Schema(description = "Blocked sessions of a database") @JsonProperty("blocked_sessions")
          @Nullable Double blockedSessions) {}

  /** The entity a rack item stands for. */
  @Schema(name = "FacilityEntity")
  record EntityRef(
      @Schema(pattern = ENTITY_ID_PATTERN, requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(
              allowableValues = {"network_device", "host", "database"},
              requiredMode = RequiredMode.REQUIRED)
          String kind,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @Schema(description = "The management address of a device") @Nullable String address,
      @Schema(description = "The device type of a network device (router, switch, ...)")
          @JsonProperty("device_type")
          @Nullable String deviceType,
      @Schema(
              description = "The state of a network device as in /network/devices",
              allowableValues = {"unknown", "up", "unresponsive", "down", "disabled"})
          @Nullable String state) {}

  // --- sites and rooms ---

  /** A room in the site list. */
  @Schema(name = "FacilityRoomSummary")
  record RoomSummary(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("grid_cols") int gridCols,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("grid_rows") int gridRows,
      @Schema(requiredMode = RequiredMode.REQUIRED) int racks,
      @Schema(
              description = STATUS_DOC,
              allowableValues = {"down", "warning", "unknown", "ok", "empty"},
              requiredMode = RequiredMode.REQUIRED)
          String status,
      @Schema(requiredMode = RequiredMode.REQUIRED) Counts counts,
      @Schema(requiredMode = RequiredMode.REQUIRED) int version) {}

  /** {@code GET /facility/sites}: one site with its rooms. */
  @Schema(name = "FacilitySite")
  record Site(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @ArgosUntrusted @Nullable String description,
      @Schema(requiredMode = RequiredMode.REQUIRED) int version,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("updated_at") Instant updatedAt,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<RoomSummary> rooms) {}

  /** A rack on the floor plan. */
  @Schema(name = "FacilityRackCell")
  record RackCell(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @Schema(requiredMode = RequiredMode.REQUIRED) int x,
      @Schema(requiredMode = RequiredMode.REQUIRED) int y,
      @Schema(requiredMode = RequiredMode.REQUIRED) int w,
      @Schema(requiredMode = RequiredMode.REQUIRED) int h,
      @Schema(
              description = "The direction the front faces",
              allowableValues = {"N", "E", "S", "W"},
              requiredMode = RequiredMode.REQUIRED)
          String facing,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("u_height") int uHeight,
      @Schema(
              description = STATUS_DOC,
              allowableValues = {"down", "warning", "unknown", "ok", "empty"},
              requiredMode = RequiredMode.REQUIRED)
          String status,
      @Schema(requiredMode = RequiredMode.REQUIRED) Counts counts,
      @Schema(requiredMode = RequiredMode.REQUIRED) int items,
      @Schema(requiredMode = RequiredMode.REQUIRED) int version,
      @Schema(
              description = "The U numbering (the floor plan editor keeps it, docs/26 4.4)",
              allowableValues = {"bottom_up", "top_down"},
              requiredMode = RequiredMode.REQUIRED)
          String numbering,
      @ArgosUntrusted @Nullable String notes) {}

  /** A structure on the floor plan (no status). */
  @Schema(name = "FacilityStructure")
  record Structure(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(
              allowableValues = {
                "aisle", "wall", "door", "ups", "cooling", "pillar", "pdu", "other"
              },
              requiredMode = RequiredMode.REQUIRED)
          String kind,
      @ArgosUntrusted @Nullable String label,
      @Schema(requiredMode = RequiredMode.REQUIRED) int x,
      @Schema(requiredMode = RequiredMode.REQUIRED) int y,
      @Schema(requiredMode = RequiredMode.REQUIRED) int w,
      @Schema(requiredMode = RequiredMode.REQUIRED) int h,
      @Schema(requiredMode = RequiredMode.REQUIRED) int version) {}

  /** {@code GET /facility/rooms/{roomId}}. */
  @Schema(name = "FacilityRoom")
  record Room(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("site_id") String siteId,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("site_name") @ArgosUntrusted
          String siteName,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("grid_cols") int gridCols,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("grid_rows") int gridRows,
      @ArgosUntrusted @Nullable String notes,
      @Schema(requiredMode = RequiredMode.REQUIRED) int version,
      @Schema(
              description = STATUS_DOC,
              allowableValues = {"down", "warning", "unknown", "ok", "empty"},
              requiredMode = RequiredMode.REQUIRED)
          String status,
      @Schema(requiredMode = RequiredMode.REQUIRED) Counts counts,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<RackCell> racks,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<Structure> structures,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("as_of") Instant asOf) {}

  // --- racks ---

  /** One mounted item of a rack. */
  @Schema(name = "FacilityRackItem")
  record Item(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("u_start") int uStart,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("u_size") int uSize,
      @Schema(
              allowableValues = {"front", "rear", "full"},
              requiredMode = RequiredMode.REQUIRED)
          String face,
      @Schema(
              allowableValues = {"device", "patch_panel", "blank", "pdu", "other"},
              requiredMode = RequiredMode.REQUIRED)
          String kind,
      @Schema(
              description =
                  "entity: a visible entity; label: a labelled item without entity; hidden: an"
                      + " entity the user may not see (no name, label, notes, status or metrics);"
                      + " deleted: the entity was deleted (label holds its last name)",
              allowableValues = {"entity", "label", "hidden", "deleted"},
              requiredMode = RequiredMode.REQUIRED)
          // A closed value, marked because the lint treats every "target" as collected (14 §2.10).
          @ArgosUntrusted
          String target,
      @Schema(description = "The entity of an entity item") @Nullable EntityRef entity,
      @Schema(description = "The operator label (null for hidden items)") @ArgosUntrusted
          @Nullable String label,
      @ArgosUntrusted @Nullable String notes,
      @Schema(
              description = "The entity status; null for label, hidden and deleted items",
              allowableValues = {"down", "warning", "unknown", "ok"})
          @Nullable String status,
      @Schema(description = "Key figures of an entity item, null otherwise")
          @Nullable Metrics metrics,
      @Schema(requiredMode = RequiredMode.REQUIRED) int version) {}

  /** {@code GET /facility/racks/{rackId}}. */
  @Schema(name = "FacilityRack")
  record Rack(
      @Schema(requiredMode = RequiredMode.REQUIRED) String id,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("room_id") String roomId,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("room_name") @ArgosUntrusted
          String roomName,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("site_id") String siteId,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("site_name") @ArgosUntrusted
          String siteName,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("u_height") int uHeight,
      @Schema(
              description = "bottom_up: U1 at the bottom; top_down: U1 at the top",
              allowableValues = {"bottom_up", "top_down"},
              requiredMode = RequiredMode.REQUIRED)
          String numbering,
      @Schema(requiredMode = RequiredMode.REQUIRED) int x,
      @Schema(requiredMode = RequiredMode.REQUIRED) int y,
      @Schema(requiredMode = RequiredMode.REQUIRED) int w,
      @Schema(requiredMode = RequiredMode.REQUIRED) int h,
      @Schema(
              allowableValues = {"N", "E", "S", "W"},
              requiredMode = RequiredMode.REQUIRED)
          String facing,
      @ArgosUntrusted @Nullable String notes,
      @Schema(requiredMode = RequiredMode.REQUIRED) int version,
      @Schema(
              description = STATUS_DOC,
              allowableValues = {"down", "warning", "unknown", "ok", "empty"},
              requiredMode = RequiredMode.REQUIRED)
          String status,
      @Schema(requiredMode = RequiredMode.REQUIRED) Counts counts,
      @Schema(description = "By u_start, then face", requiredMode = RequiredMode.REQUIRED)
          List<Item> items,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("as_of") Instant asOf) {}

  /** {@code GET /facility/locate}: one place an entity is mounted. */
  @Schema(name = "FacilityLocation")
  record Location(
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("site_id") String siteId,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String site,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("room_id") String roomId,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String room,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("rack_id") String rackId,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String rack,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("item_id") String itemId,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("u_start") int uStart,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("u_size") int uSize,
      @Schema(
              allowableValues = {"front", "rear", "full"},
              requiredMode = RequiredMode.REQUIRED)
          String face) {}

  // --- write requests ---

  /** {@code POST /facility/sites}, {@code PUT /facility/sites/{siteId}}. */
  @Schema(name = "FacilitySiteRequest")
  record SiteRequest(
      @Schema(description = "1 to 64 characters, unique", requiredMode = RequiredMode.REQUIRED)
          String name,
      @Schema(description = "At most 256 characters") @Nullable String description,
      @Schema(description = "Required to replace (409 version_conflict)")
          @Nullable Integer version) {}

  /** {@code POST /facility/rooms}, {@code PUT /facility/rooms/{roomId}}. */
  @Schema(name = "FacilityRoomRequest")
  record RoomRequest(
      @Schema(description = "Required to create; cannot change") @JsonProperty("site_id")
          @Nullable String siteId,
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
      @Schema(description = "Required to replace (409 version_conflict)")
          @Nullable Integer version) {}

  /** {@code POST /facility/racks}, {@code PUT /facility/racks/{rackId}}. */
  @Schema(name = "FacilityRackRequest")
  record RackRequest(
      @Schema(description = "Required to create; cannot change") @JsonProperty("room_id")
          @Nullable String roomId,
      @Schema(
              description = "1 to 32 characters, unique in the room",
              requiredMode = RequiredMode.REQUIRED)
          String name,
      @Schema(description = "1 to 60, default 42") @JsonProperty("u_height")
          @Nullable Integer uHeight,
      @Schema(
              allowableValues = {"bottom_up", "top_down"},
              description = "Default bottom_up")
          @Nullable String numbering,
      @Schema(description = "Column, 0-based", requiredMode = RequiredMode.REQUIRED) Integer x,
      @Schema(description = "Row, 0-based", requiredMode = RequiredMode.REQUIRED) Integer y,
      @Schema(description = "1 or 2 cells, default 1") @Nullable Integer w,
      @Schema(description = "1 or 2 cells, default 1") @Nullable Integer h,
      @Schema(
              allowableValues = {"N", "E", "S", "W"},
              description = "Default S")
          @Nullable String facing,
      @Schema(description = "At most 256 characters") @Nullable String notes,
      @Schema(description = "Required to replace (409 version_conflict)")
          @Nullable Integer version) {}

  /** {@code POST /facility/structures}, {@code PUT /facility/structures/{structureId}}. */
  @Schema(name = "FacilityStructureRequest")
  record StructureRequest(
      @Schema(description = "Required to create; cannot change") @JsonProperty("room_id")
          @Nullable String roomId,
      @Schema(
              allowableValues = {
                "aisle", "wall", "door", "ups", "cooling", "pillar", "pdu", "other"
              },
              requiredMode = RequiredMode.REQUIRED)
          String kind,
      @Schema(description = "At most 32 characters") @Nullable String label,
      @Schema(requiredMode = RequiredMode.REQUIRED) Integer x,
      @Schema(requiredMode = RequiredMode.REQUIRED) Integer y,
      @Schema(description = "At least 1, inside the grid", requiredMode = RequiredMode.REQUIRED)
          Integer w,
      @Schema(description = "At least 1, inside the grid", requiredMode = RequiredMode.REQUIRED)
          Integer h,
      @Schema(description = "Required to replace (409 version_conflict)")
          @Nullable Integer version) {}

  /** {@code POST /facility/items}, {@code PUT /facility/items/{itemId}}. */
  @Schema(name = "FacilityItemRequest")
  record ItemRequest(
      @Schema(description = "Required to create; cannot change") @JsonProperty("rack_id")
          @Nullable String rackId,
      @Schema(
              description = "The lowest U it occupies, from 1",
              requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("u_start")
          Integer uStart,
      @Schema(description = "1 to 20, default 1") @JsonProperty("u_size") @Nullable Integer uSize,
      @Schema(
              allowableValues = {"front", "rear", "full"},
              description = "Default full",
              requiredMode = RequiredMode.REQUIRED)
          String face,
      @Schema(
              allowableValues = {"device", "patch_panel", "blank", "pdu", "other"},
              description = "Default device with an entity, other without")
          @Nullable String kind,
      @Schema(
              description =
                  "A visible network_device, host or database entity (unsigned decimal); 400"
                      + " entity_id: entity_not_found otherwise",
              pattern = ENTITY_ID_PATTERN)
          @JsonProperty("entity_id")
          @Nullable String entityId,
      @Schema(description = "At most 64 characters; required without entity")
          @Nullable String label,
      @Schema(description = "At most 256 characters") @Nullable String notes,
      @Schema(description = "Required to replace (409 version_conflict)")
          @Nullable Integer version) {}

  /** {@code POST /facility/import}. */
  @Schema(name = "FacilityImportRequest")
  record ImportRequest(
      @Schema(
              description =
                  "CSV with the header site,room,rack,u_start,u_size,face,entity,label,kind (RFC"
                      + " 4180 quoting); entity is a device name or address, a host name, a"
                      + " database name or an entity id; at most 2,000 data rows and 1 MB",
              requiredMode = RequiredMode.REQUIRED)
          String csv,
      @Schema(description = "Validate only (default false)") @JsonProperty("dry_run")
          @Nullable Boolean dryRun) {}

  /** The outcome of one CSV row. */
  @Schema(name = "FacilityImportRow")
  record ImportRow(
      @Schema(
              description = "The data row number (1 = the first row after the header)",
              requiredMode = RequiredMode.REQUIRED)
          int line,
      @Schema(
              allowableValues = {"create", "update", "error"},
              requiredMode = RequiredMode.REQUIRED)
          String action,
      @Schema(
              description =
                  "The reason of an error: entity_not_found, entity_ambiguous, overlap,"
                      + " outside_rack, invalid_u_start, invalid_u_size, invalid_face,"
                      + " invalid_kind, invalid_label, label_required, invalid_name, room_full,"
                      + " duplicate_row, limit_exceeded, hidden_item, extra_columns")
          @Nullable String reason,
      @Schema(description = "The item created or updated (null on a dry run create)")
          @JsonProperty("item_id")
          @Nullable String itemId) {}

  /** {@code POST /facility/import}. */
  @Schema(name = "FacilityImportResult")
  record ImportResult(
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("dry_run") boolean dryRun,
      @Schema(requiredMode = RequiredMode.REQUIRED) int rows,
      @Schema(requiredMode = RequiredMode.REQUIRED) int created,
      @Schema(requiredMode = RequiredMode.REQUIRED) int updated,
      @Schema(requiredMode = RequiredMode.REQUIRED) int failed,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("sites_created") int sitesCreated,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("rooms_created") int roomsCreated,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("racks_created") int racksCreated,
      @Schema(requiredMode = RequiredMode.REQUIRED) List<ImportRow> results) {}

  // --- status grid ---

  /** One tile of the status grid. */
  @Schema(name = "StatusGridTile")
  record Tile(
      @Schema(pattern = ENTITY_ID_PATTERN, requiredMode = RequiredMode.REQUIRED)
          @JsonProperty("entity_id")
          String entityId,
      @Schema(
              allowableValues = {"network_device", "host", "database"},
              requiredMode = RequiredMode.REQUIRED)
          String kind,
      @Schema(requiredMode = RequiredMode.REQUIRED) @ArgosUntrusted String name,
      @Schema(
              allowableValues = {"down", "warning", "unknown", "ok"},
              requiredMode = RequiredMode.REQUIRED)
          String status,
      @Schema(description = "Open alerts of a network device") @JsonProperty("open_alerts")
          @Nullable Integer openAlerts) {}

  /** {@code GET /status-grid}. */
  @Schema(name = "StatusGrid")
  record StatusGrid(
      @Schema(
              allowableValues = {"network_device", "host", "database"},
              requiredMode = RequiredMode.REQUIRED)
          String kind,
      @Schema(description = "Matching visible entities", requiredMode = RequiredMode.REQUIRED)
          int total,
      @Schema(requiredMode = RequiredMode.REQUIRED) Counts counts,
      @Schema(description = "At most 500 tiles", requiredMode = RequiredMode.REQUIRED)
          List<Tile> tiles,
      @Schema(description = "total - tiles shown", requiredMode = RequiredMode.REQUIRED) int more,
      @Schema(requiredMode = RequiredMode.REQUIRED) @JsonProperty("as_of") Instant asOf) {}
}
