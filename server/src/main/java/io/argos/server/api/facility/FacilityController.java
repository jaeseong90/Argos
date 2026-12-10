/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.facility;

import io.argos.server.api.Envelope;
import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.api.openapi.ArgosAudit;
import io.argos.server.api.openapi.ArgosLimits;
import io.argos.server.api.openapi.ArgosSource;
import io.argos.server.api.query.ResponseEnvelope;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.auth.RequiresRole;
import io.argos.server.auth.Role;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.facility.FacilityRules;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * The facility views: {@code /api/v1/facility} (docs/25 section 3, ADR-0011 C-322). Sites hold
 * computer rooms (a grid of cells), rooms hold racks and structures, racks hold items in U
 * positions; an item stands for a network device, a host or a database entity, or carries a label.
 * Status rolls up from the mounted entities the user may see (SEC-132: a hidden entity is a {@code
 * hidden} item without name, label or status). Viewers read; operators and administrators write
 * (SEC-133, audit {@code FACILITY_CHANGED} and {@code FACILITY_IMPORTED}); every write but create
 * names the {@code version} it read (409 {@code version_conflict}). The editor v2 of docs/26
 * chapter 4 (ADR-0011 C-328) saves an edit session in one batch, lists the unplaced entities and
 * finds where things are (SEC-135, SEC-136).
 */
@RestController
@RequestMapping("/api/v1/facility")
public class FacilityController {

  private static final String WRITE_ERRORS =
      " 400 invalid_request with one detail per field (overlap, outside_grid, outside_rack,"
          + " entity_not_found, ...), limit_exceeded beyond the limits (sites 50, rooms 200, racks"
          + " 2,000, structures 2,000, items 20,000 and 120 per rack); 409 already_exists (name:"
          + " taken) and version_conflict (version: stale); 404 for an unknown parent.";

  private final FacilityService facility;
  private final FacilityBatchService batches;
  private final FacilityLookupService lookup;

  public FacilityController(
      FacilityService facility, FacilityBatchService batches, FacilityLookupService lookup) {
    this.facility = facility;
    this.batches = batches;
    this.lookup = lookup;
  }

  // --- reads ---

  @GetMapping("/sites")
  @RequiresRole(Role.VIEWER)
  @ArgosLimits(rowsMax = FacilityService.MAX_SITES)
  @ArgosSource({"postgres:facility_sites", "postgres:facility_rooms", "postgres:facility_racks"})
  @Operation(
      operationId = "facility_sites_list",
      summary = "Facility sites",
      description =
          "Every site by name with its rooms: the racks of each room and the status of its"
              + " visible mounted entities (worst first: down, warning, unknown, ok; empty"
              + " without one) with counts by status, hidden and deleted.")
  public Envelope<List<FacilityDtos.Site>> sites() {
    return Envelope.of(facility.sites(principal()));
  }

  @GetMapping("/rooms/{roomId}")
  @RequiresRole(Role.VIEWER)
  // Racks and structures never overlap: at most one per cell of the largest grid.
  @ArgosLimits(rowsMax = FacilityRules.MAX_COLS * FacilityRules.MAX_ROWS)
  @ArgosSource({
    "postgres:facility_rooms",
    "postgres:facility_racks",
    "postgres:facility_structures"
  })
  @Operation(
      operationId = "facility_rooms_get",
      summary = "Facility room",
      description =
          "The grid, the racks (position, facing, status, counts) and the structures of a room;"
              + " 404 for an unknown room.")
  public Envelope<FacilityDtos.Room> room(@PathVariable("roomId") String roomId) {
    return Envelope.of(facility.room(principal(), uuid(roomId, "roomId")));
  }

  @GetMapping("/racks/{rackId}")
  @RequiresRole(Role.VIEWER)
  @ArgosLimits(rowsMax = FacilityService.MAX_ITEMS_PER_RACK)
  @ArgosSource({"postgres:facility_racks", "postgres:facility_rack_items", "memory:ndm_runner"})
  @Operation(
      operationId = "facility_racks_get",
      summary = "Facility rack",
      description =
          "A rack and its items: U position, face, kind, the entity (network device, host or"
              + " database) with its status and key figures, or the label. An entity the user may"
              + " not see is a hidden item (no name, label, notes, status or figures); a deleted"
              + " entity is a deleted item carrying its last name. 404 for an unknown rack.")
  public Envelope<FacilityDtos.Rack> rack(@PathVariable("rackId") String rackId) {
    return Envelope.of(facility.rack(principal(), uuid(rackId, "rackId")));
  }

  @GetMapping("/locate")
  @RequiresRole(Role.VIEWER)
  @ArgosLimits(rowsMax = FacilityService.MAX_LOCATIONS)
  @ArgosSource({"postgres:facility_rack_items"})
  @Operation(
      operationId = "facility_locate",
      summary = "Where an entity is mounted",
      description =
          "The racks an entity is mounted in (an empty list when none). 404 for an entity the"
              + " user may not see.")
  public Envelope<List<FacilityDtos.Location>> locate(
      @Parameter(schema = @Schema(pattern = FacilityDtos.ENTITY_ID_PATTERN))
          @RequestParam(value = "entity", required = false)
          @Nullable String entity) {
    if (entity == null || entity.isBlank()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("entity", "required");
    }
    long id;
    try {
      id = EntityIds.parse(entity.strip());
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("entity", "invalid");
    }
    return Envelope.of(facility.locate(principal(), id));
  }

  @GetMapping("/unplaced")
  @RequiresRole(Role.VIEWER)
  @ArgosLimits(rowsMax = FacilityLookupService.MAX_UNPLACED)
  @ArgosSource({"postgres:facility_rack_items", "postgres:entities", "memory:ndm_runner"})
  @Operation(
      operationId = "facility_unplaced_list",
      summary = "Entities no rack holds",
      description =
          "The monitored network devices, hosts and databases you may see that are mounted in no"
              + " rack, by name (docs/26 section 4.6): kind (network_device, host or database),"
              + " q (part of the name or address, at most 64 characters). Pages of 200:"
              + " meta.next_cursor and truncated when there are more.")
  public ResponseEnvelope<List<FacilityBatchDtos.Unplaced>> unplaced(
      @Parameter(schema = @Schema(allowableValues = {"network_device", "host", "database"}))
          @RequestParam(value = "kind", required = false)
          @Nullable String kind,
      @RequestParam(value = "q", required = false) @Nullable String q,
      @RequestParam(value = "cursor", required = false) @Nullable String cursor) {
    return lookup.unplaced(principal(), kind, q, cursor);
  }

  @GetMapping("/search")
  @RequiresRole(Role.VIEWER)
  @ArgosLimits(rowsMax = FacilityLookupService.MAX_HITS)
  @ArgosSource({"postgres:facility_rack_items", "postgres:facility_racks", "postgres:entities"})
  @Operation(
      operationId = "facility_search",
      summary = "Find in the facility",
      description =
          "Where things are (docs/26 section 3.1.6): mounted entities you may see whose name or"
              + " address holds q, items whose label holds q (not items of entities you may not"
              + " see) and racks whose name holds q, each with its site, room, rack and U. q: 1"
              + " to 64 characters, case ignored. At most 50.")
  public Envelope<List<FacilityBatchDtos.SearchHit>> search(
      @RequestParam(value = "q", required = false) @Nullable String q) {
    return Envelope.of(lookup.search(principal(), q));
  }

  // --- batches (edit sessions) ---

  @PostMapping("/rooms/{roomId}/batch")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_rooms_batch",
      summary = "Save a floor plan edit session",
      description =
          "Every change of an edit session at once (docs/26 section 4.2): room (name, grid,"
              + " notes and the version read), ops (at most 500: create, update or delete of a"
              + " rack or a structure with the fields of the single writes; update and delete"
              + " name id and the version read), dry_run. One transaction, all or nothing. 409"
              + " version_conflict when anything changed since it was read (details ops[i].version:"
              + " stale, ops[i].id: gone, room.version: stale; read the room again to see what);"
              + " then the final layout is checked whatever the order of the ops: 400"
              + " invalid_request with details ops[i].<field> (outside_grid, overlap, taken,"
              + " ...), limit_exceeded beyond the limits (ops 500, racks 2,000, structures"
              + " 2,000); 409 already_exists (room.name: taken). One FACILITY_CHANGED record with"
              + " the counts.")
  public Envelope<FacilityBatchDtos.RoomBatchResult> roomBatch(
      @PathVariable("roomId") String roomId,
      @RequestBody(required = false) FacilityBatchDtos.@Nullable RoomBatchRequest body,
      HttpServletRequest request) {
    UUID id = uuid(roomId, "roomId");
    ArgosPrincipal p = principal();
    return Envelope.of(batches.roomBatch(p, id, body, Actor.user(p, request)));
  }

  @PostMapping("/racks/{rackId}/batch")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_racks_batch",
      summary = "Save a rack edit session",
      description =
          "Every change of the items of a rack at once (docs/26 section 4.2): ops (at most 200:"
              + " create, update or delete of an item with the fields of the single writes;"
              + " update and delete name id and the version read), dry_run. One transaction, all"
              + " or nothing. 409 version_conflict (ops[i].version: stale, ops[i].id: gone, also"
              + " for an item whose entity you may not see); 400 invalid_request with details"
              + " ops[i].<field> (outside_rack, overlap, entity_not_found, ...), limit_exceeded"
              + " beyond 200 ops or 120 items per rack. One FACILITY_CHANGED record with the"
              + " counts.")
  public Envelope<FacilityBatchDtos.RackBatchResult> rackBatch(
      @PathVariable("rackId") String rackId,
      @RequestBody(required = false) FacilityBatchDtos.@Nullable RackBatchRequest body,
      HttpServletRequest request) {
    UUID id = uuid(rackId, "rackId");
    ArgosPrincipal p = principal();
    return Envelope.of(batches.rackBatch(p, id, body, Actor.user(p, request)));
  }

  // --- sites ---

  @PostMapping("/sites")
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_sites_create",
      summary = "Create a site",
      description = "name 1 to 64 characters (unique), description at most 256." + WRITE_ERRORS)
  public Envelope<FacilityDtos.Site> createSite(
      @RequestBody(required = false) FacilityDtos.@Nullable SiteRequest body,
      HttpServletRequest request) {
    ArgosPrincipal p = principal();
    return Envelope.of(facility.createSite(p, required(body), Actor.user(p, request)));
  }

  @PutMapping("/sites/{siteId}")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_sites_update",
      summary = "Replace a site",
      description = "As for create, plus version." + WRITE_ERRORS)
  public Envelope<FacilityDtos.Site> updateSite(
      @PathVariable("siteId") String siteId,
      @RequestBody(required = false) FacilityDtos.@Nullable SiteRequest body,
      HttpServletRequest request) {
    UUID id = uuid(siteId, "siteId");
    ArgosPrincipal p = principal();
    return Envelope.of(facility.updateSite(p, id, required(body), Actor.user(p, request)));
  }

  @DeleteMapping("/sites/{siteId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_sites_delete",
      summary = "Delete a site",
      description =
          "With its rooms, racks, structures and items. version: the version read (409"
              + " version_conflict).")
  public void deleteSite(
      @PathVariable("siteId") String siteId,
      @RequestParam(value = "version", required = false) @Nullable Integer version,
      HttpServletRequest request) {
    UUID id = uuid(siteId, "siteId");
    ArgosPrincipal p = principal();
    facility.delete(FacilityService.Kind.SITE, id, version(version), Actor.user(p, request));
  }

  // --- rooms ---

  @PostMapping("/rooms")
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_rooms_create",
      summary = "Create a room",
      description =
          "site_id, name 1 to 64 (unique in the site), grid_cols 4 to 60, grid_rows 4 to 40,"
              + " notes at most 256."
              + WRITE_ERRORS)
  public Envelope<FacilityDtos.Room> createRoom(
      @RequestBody(required = false) FacilityDtos.@Nullable RoomRequest body,
      HttpServletRequest request) {
    ArgosPrincipal p = principal();
    return Envelope.of(facility.createRoom(p, required(body), Actor.user(p, request)));
  }

  @PutMapping("/rooms/{roomId}")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_rooms_update",
      summary = "Replace a room",
      description =
          "As for create (the site cannot change), plus version; the grid cannot shrink below a"
              + " rack or a structure (outside_grid)."
              + WRITE_ERRORS)
  public Envelope<FacilityDtos.Room> updateRoom(
      @PathVariable("roomId") String roomId,
      @RequestBody(required = false) FacilityDtos.@Nullable RoomRequest body,
      HttpServletRequest request) {
    UUID id = uuid(roomId, "roomId");
    ArgosPrincipal p = principal();
    return Envelope.of(facility.updateRoom(p, id, required(body), Actor.user(p, request)));
  }

  @DeleteMapping("/rooms/{roomId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_rooms_delete",
      summary = "Delete a room",
      description = "With its racks, structures and items. version: the version read.")
  public void deleteRoom(
      @PathVariable("roomId") String roomId,
      @RequestParam(value = "version", required = false) @Nullable Integer version,
      HttpServletRequest request) {
    UUID id = uuid(roomId, "roomId");
    ArgosPrincipal p = principal();
    facility.delete(FacilityService.Kind.ROOM, id, version(version), Actor.user(p, request));
  }

  // --- racks ---

  @PostMapping("/racks")
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_racks_create",
      summary = "Create a rack",
      description =
          "room_id, name 1 to 32 (unique in the room), u_height 1 to 60 (default 42), numbering,"
              + " x, y, w and h (1 or 2 cells) inside the grid and not over another rack or a"
              + " structure, facing."
              + WRITE_ERRORS)
  public Envelope<FacilityDtos.Rack> createRack(
      @RequestBody(required = false) FacilityDtos.@Nullable RackRequest body,
      HttpServletRequest request) {
    ArgosPrincipal p = principal();
    return Envelope.of(facility.createRack(p, required(body), Actor.user(p, request)));
  }

  @PutMapping("/racks/{rackId}")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_racks_update",
      summary = "Replace a rack",
      description =
          "As for create (the room cannot change), plus version; u_height cannot shrink below an"
              + " item (outside_rack)."
              + WRITE_ERRORS)
  public Envelope<FacilityDtos.Rack> updateRack(
      @PathVariable("rackId") String rackId,
      @RequestBody(required = false) FacilityDtos.@Nullable RackRequest body,
      HttpServletRequest request) {
    UUID id = uuid(rackId, "rackId");
    ArgosPrincipal p = principal();
    return Envelope.of(facility.updateRack(p, id, required(body), Actor.user(p, request)));
  }

  @DeleteMapping("/racks/{rackId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_racks_delete",
      summary = "Delete a rack",
      description = "With its items. version: the version read.")
  public void deleteRack(
      @PathVariable("rackId") String rackId,
      @RequestParam(value = "version", required = false) @Nullable Integer version,
      HttpServletRequest request) {
    UUID id = uuid(rackId, "rackId");
    ArgosPrincipal p = principal();
    facility.delete(FacilityService.Kind.RACK, id, version(version), Actor.user(p, request));
  }

  // --- structures ---

  @PostMapping("/structures")
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_structures_create",
      summary = "Create a structure",
      description =
          "room_id, kind, label at most 32, x, y, w, h inside the grid and not over a rack or"
              + " another structure."
              + WRITE_ERRORS)
  public Envelope<FacilityDtos.Structure> createStructure(
      @RequestBody(required = false) FacilityDtos.@Nullable StructureRequest body,
      HttpServletRequest request) {
    ArgosPrincipal p = principal();
    return Envelope.of(facility.createStructure(p, required(body), Actor.user(p, request)));
  }

  @PutMapping("/structures/{structureId}")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_structures_update",
      summary = "Replace a structure",
      description = "As for create (the room cannot change), plus version." + WRITE_ERRORS)
  public Envelope<FacilityDtos.Structure> updateStructure(
      @PathVariable("structureId") String structureId,
      @RequestBody(required = false) FacilityDtos.@Nullable StructureRequest body,
      HttpServletRequest request) {
    UUID id = uuid(structureId, "structureId");
    ArgosPrincipal p = principal();
    return Envelope.of(facility.updateStructure(p, id, required(body), Actor.user(p, request)));
  }

  @DeleteMapping("/structures/{structureId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_structures_delete",
      summary = "Delete a structure",
      description = "version: the version read.")
  public void deleteStructure(
      @PathVariable("structureId") String structureId,
      @RequestParam(value = "version", required = false) @Nullable Integer version,
      HttpServletRequest request) {
    UUID id = uuid(structureId, "structureId");
    ArgosPrincipal p = principal();
    facility.delete(FacilityService.Kind.STRUCTURE, id, version(version), Actor.user(p, request));
  }

  // --- items ---

  @PostMapping("/items")
  @ResponseStatus(HttpStatus.CREATED)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_items_create",
      summary = "Mount an item",
      description =
          "rack_id, u_start and u_size inside the rack, face (front and rear items may share a U;"
              + " full takes both), kind, entity_id (a network device, host or database the user"
              + " may see) and/or label (required without an entity), notes."
              + WRITE_ERRORS)
  public Envelope<FacilityDtos.Item> createItem(
      @RequestBody(required = false) FacilityDtos.@Nullable ItemRequest body,
      HttpServletRequest request) {
    ArgosPrincipal p = principal();
    return Envelope.of(facility.createItem(p, required(body), Actor.user(p, request)));
  }

  @PutMapping("/items/{itemId}")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_items_update",
      summary = "Replace an item",
      description =
          "As for create (the rack cannot change), plus version. 404 for an item whose entity"
              + " the user may not see."
              + WRITE_ERRORS)
  public Envelope<FacilityDtos.Item> updateItem(
      @PathVariable("itemId") String itemId,
      @RequestBody(required = false) FacilityDtos.@Nullable ItemRequest body,
      HttpServletRequest request) {
    UUID id = uuid(itemId, "itemId");
    ArgosPrincipal p = principal();
    return Envelope.of(facility.updateItem(p, id, required(body), Actor.user(p, request)));
  }

  @DeleteMapping("/items/{itemId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_CHANGED)
  @Operation(
      operationId = "facility_items_delete",
      summary = "Remove an item",
      description = "version: the version read. 404 for an item whose entity the user may not see.")
  public void deleteItem(
      @PathVariable("itemId") String itemId,
      @RequestParam(value = "version", required = false) @Nullable Integer version,
      HttpServletRequest request) {
    UUID id = uuid(itemId, "itemId");
    ArgosPrincipal p = principal();
    facility.deleteItem(p, id, version(version), Actor.user(p, request));
  }

  // --- import ---

  @PostMapping("/import")
  @RequiresRole(Role.OPERATOR)
  @ArgosAudit(AuditEvent.FACILITY_IMPORTED)
  @ArgosLimits(rowsMax = FacilityImporter.MAX_ROWS)
  @Operation(
      operationId = "facility_import",
      summary = "Import rack items from CSV",
      description =
          "Header site,room,rack,u_start,u_size,face,entity,label,kind. Missing sites, rooms (20"
              + " x 10 cells) and racks (42U, the first free cell) are created; a row whose rack"
              + " already holds an item at the same u_start and face updates it. Rows are checked"
              + " one by one and the valid ones are applied together (dry_run: none); every row"
              + " gets an action and, on error, a reason. An entity the user may not see answers"
              + " entity_not_found as an unknown one. At most 2,000 rows (limit_exceeded) and 1"
              + " MB (payload_too_large).")
  public Envelope<FacilityDtos.ImportResult> importCsv(
      @RequestBody(required = false) FacilityDtos.@Nullable ImportRequest body,
      HttpServletRequest request) {
    if (body == null || body.csv() == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("csv", "required");
    }
    ArgosPrincipal p = principal();
    return Envelope.of(
        facility.importCsv(
            p, body.csv(), Boolean.TRUE.equals(body.dryRun()), Actor.user(p, request)));
  }

  // --- helpers ---

  static ArgosPrincipal principal() {
    return ArgosPrincipal.current().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
  }

  static UUID uuid(@Nullable String text, String field) {
    try {
      if (text == null || text.length() != 36) {
        throw new IllegalArgumentException(field);
      }
      return UUID.fromString(text);
    } catch (IllegalArgumentException e) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail(field, "invalid");
    }
  }

  private static <T> T required(@Nullable T body) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("body", "required");
    }
    return body;
  }

  private static int version(@Nullable Integer version) {
    if (version == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("version", "required");
    }
    return version;
  }
}
