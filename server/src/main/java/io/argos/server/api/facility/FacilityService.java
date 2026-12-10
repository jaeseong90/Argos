/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.facility;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.audit.Actor;
import io.argos.server.audit.AuditEvent;
import io.argos.server.audit.AuditResult;
import io.argos.server.audit.AuditService;
import io.argos.server.audit.Target;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.facility.FacilityRules;
import io.argos.server.facility.FacilityRules.Cells;
import io.argos.server.facility.FacilityRules.Span;
import io.argos.server.facility.FacilityRules.Status;
import io.argos.server.storage.postgres.facility.FacilityRepository;
import io.argos.server.storage.postgres.facility.FacilityRepository.ItemRow;
import io.argos.server.storage.postgres.facility.FacilityRepository.Placement;
import io.argos.server.storage.postgres.facility.FacilityRepository.RackRow;
import io.argos.server.storage.postgres.facility.FacilityRepository.RoomRow;
import io.argos.server.storage.postgres.facility.FacilityRepository.SiteRow;
import io.argos.server.storage.postgres.facility.FacilityRepository.StructureRow;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * Facility sites, rooms, racks, structures and rack items (docs/25 section 3). Reads roll the
 * status of the visible mounted entities up to racks, rooms and sites; an entity the user may not
 * see is a {@code hidden} item (no name, label, notes, status or figures) and cannot be changed
 * (404). Writes run under one advisory lock with the limits, grid and U checks, name the version
 * they read (409 {@code version_conflict}) and are audited ({@code FACILITY_CHANGED}).
 */
@Service
public class FacilityService {

  static final int MAX_SITES = 50;
  static final int MAX_ROOMS = 200;
  static final int MAX_RACKS = 2000;
  static final int MAX_STRUCTURES = 2000;
  static final int MAX_ITEMS = 20_000;
  static final int MAX_ITEMS_PER_RACK = 120;
  static final int MAX_LOCATIONS = 50;

  static final int MAX_SITE_NAME = 64;
  static final int MAX_ROOM_NAME = 64;
  static final int MAX_RACK_NAME = 32;
  static final int MAX_STRUCTURE_LABEL = 32;
  static final int MAX_ITEM_LABEL = 64;
  static final int MAX_NOTES = 256;

  /** The kinds of facility objects. */
  enum Kind {
    SITE("facility_sites", "facility_site"),
    ROOM("facility_rooms", "facility_room"),
    RACK("facility_racks", "facility_rack"),
    STRUCTURE("facility_structures", "facility_structure"),
    ITEM("facility_rack_items", "facility_rack_item");

    final String table;
    final String target;

    Kind(String table, String target) {
      this.table = table;
      this.target = target;
    }
  }

  private final FacilityRepository repo;
  private final EntityStatusService statuses;
  private final AuditService audit;
  private final Clock clock;
  private final FacilityImporter importer;

  public FacilityService(
      FacilityRepository repo, EntityStatusService statuses, AuditService audit, Clock clock) {
    this.repo = repo;
    this.statuses = statuses;
    this.audit = audit;
    this.clock = clock;
    this.importer = new FacilityImporter(repo, statuses);
  }

  // =============================================================================================
  // reads
  // =============================================================================================

  /** The status of the items of a set of racks as one user sees them. */
  private record Rollup(
      Map<UUID, List<ItemRow>> itemsByRack,
      Set<Long> visible,
      Map<Long, EntityStatusService.Info> infos) {

    Optional<Status> status(UUID rackId) {
      List<Status> s = new ArrayList<>();
      for (ItemRow i : itemsByRack.getOrDefault(rackId, List.of())) {
        EntityStatusService.Info info = i.entityId() == null ? null : infos.get(i.entityId());
        if (info != null && visible.contains(i.entityId())) {
          s.add(info.status());
        }
      }
      return FacilityRules.worst(s);
    }

    int[] counts(UUID rackId) {
      int[] c = new int[6];
      for (ItemRow i : itemsByRack.getOrDefault(rackId, List.of())) {
        if (i.entityId() != null) {
          if (!visible.contains(i.entityId())) {
            c[4]++;
          } else {
            EntityStatusService.Info info = infos.get(i.entityId());
            Status s = info == null ? Status.UNKNOWN : info.status();
            c[
                switch (s) {
                  case DOWN -> 0;
                  case WARNING -> 1;
                  case UNKNOWN -> 2;
                  case OK -> 3;
                }]++;
          }
        } else if (i.deletedEntityId() != null) {
          c[5]++;
        }
      }
      return c;
    }
  }

  private Rollup rollup(ArgosPrincipal p, Collection<ItemRow> items) {
    Map<UUID, List<ItemRow>> byRack = new HashMap<>();
    Set<Long> ids = new HashSet<>();
    for (ItemRow i : items) {
      byRack.computeIfAbsent(i.rackId(), k -> new ArrayList<>()).add(i);
      if (i.entityId() != null) {
        ids.add(i.entityId());
      }
    }
    Set<Long> visible = statuses.visible(p, ids);
    return new Rollup(byRack, visible, statuses.describe(visible));
  }

  private static FacilityDtos.Counts counts(int[] c) {
    return new FacilityDtos.Counts(c[0], c[1], c[2], c[3], c[4], c[5]);
  }

  private static int[] add(int[] a, int[] b) {
    for (int i = 0; i < a.length; i++) {
      a[i] += b[i];
    }
    return a;
  }

  private static String statusKey(Optional<Status> s) {
    return s.map(Status::key).orElse("empty");
  }

  List<FacilityDtos.Site> sites(ArgosPrincipal p) {
    return sites(p, null);
  }

  private List<FacilityDtos.Site> sites(ArgosPrincipal p, @Nullable UUID only) {
    List<RoomRow> rooms = repo.rooms();
    List<RackRow> racks = repo.racks();
    Rollup r = rollup(p, repo.items());
    Map<UUID, List<RackRow>> racksByRoom = new HashMap<>();
    for (RackRow k : racks) {
      racksByRoom.computeIfAbsent(k.roomId(), x -> new ArrayList<>()).add(k);
    }
    Map<UUID, List<FacilityDtos.RoomSummary>> roomsBySite = new HashMap<>();
    for (RoomRow room : rooms) {
      List<Status> s = new ArrayList<>();
      int[] c = new int[6];
      List<RackRow> rr = racksByRoom.getOrDefault(room.id(), List.of());
      for (RackRow k : rr) {
        r.status(k.id()).ifPresent(s::add);
        add(c, r.counts(k.id()));
      }
      roomsBySite
          .computeIfAbsent(room.siteId(), x -> new ArrayList<>())
          .add(
              new FacilityDtos.RoomSummary(
                  room.id().toString(),
                  room.name(),
                  room.gridCols(),
                  room.gridRows(),
                  rr.size(),
                  statusKey(FacilityRules.worst(s)),
                  counts(c),
                  room.version()));
    }
    List<FacilityDtos.Site> out = new ArrayList<>();
    for (SiteRow site : repo.sites()) {
      if (only != null && !only.equals(site.id())) {
        continue;
      }
      out.add(
          new FacilityDtos.Site(
              site.id().toString(),
              site.name(),
              site.description(),
              site.version(),
              millis(site.updatedAt()),
              roomsBySite.getOrDefault(site.id(), List.of())));
    }
    return out;
  }

  FacilityDtos.Room room(ArgosPrincipal p, UUID id) {
    RoomRow room = repo.room(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    SiteRow site =
        repo.site(room.siteId()).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    Rollup r = rollup(p, repo.itemsOfRoom(id));
    List<FacilityDtos.RackCell> cells = new ArrayList<>();
    List<Status> s = new ArrayList<>();
    int[] c = new int[6];
    for (RackRow k : repo.racksOfRoom(id)) {
      Optional<Status> st = r.status(k.id());
      st.ifPresent(s::add);
      int[] kc = r.counts(k.id());
      add(c, kc);
      cells.add(
          new FacilityDtos.RackCell(
              k.id().toString(),
              k.name(),
              k.x(),
              k.y(),
              k.w(),
              k.h(),
              k.facing(),
              k.uHeight(),
              statusKey(st),
              counts(kc),
              r.itemsByRack().getOrDefault(k.id(), List.of()).size(),
              k.version(),
              k.numbering(),
              k.notes()));
    }
    List<FacilityDtos.Structure> structures = new ArrayList<>();
    for (StructureRow t : repo.structuresOfRoom(id)) {
      structures.add(structure(t));
    }
    return new FacilityDtos.Room(
        room.id().toString(),
        site.id().toString(),
        site.name(),
        room.name(),
        room.gridCols(),
        room.gridRows(),
        room.notes(),
        room.version(),
        statusKey(FacilityRules.worst(s)),
        counts(c),
        cells,
        structures,
        now());
  }

  private static FacilityDtos.Structure structure(StructureRow t) {
    return new FacilityDtos.Structure(
        t.id().toString(), t.kind(), t.label(), t.x(), t.y(), t.w(), t.h(), t.version());
  }

  FacilityDtos.Rack rack(ArgosPrincipal p, UUID id) {
    RackRow rack = repo.rack(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    RoomRow room =
        repo.room(rack.roomId()).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    SiteRow site =
        repo.site(room.siteId()).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    List<ItemRow> items = repo.itemsOfRack(id);
    Rollup r = rollup(p, items);
    Map<Long, FacilityDtos.Metrics> metrics = statuses.metrics(p, r.infos().values());
    List<FacilityDtos.Item> out = new ArrayList<>();
    for (ItemRow i : items) {
      out.add(item(i, r, metrics));
    }
    return new FacilityDtos.Rack(
        rack.id().toString(),
        room.id().toString(),
        room.name(),
        site.id().toString(),
        site.name(),
        rack.name(),
        rack.uHeight(),
        rack.numbering(),
        rack.x(),
        rack.y(),
        rack.w(),
        rack.h(),
        rack.facing(),
        rack.notes(),
        rack.version(),
        statusKey(r.status(id)),
        counts(r.counts(id)),
        out,
        now());
  }

  private static FacilityDtos.Item item(
      ItemRow i, Rollup r, Map<Long, FacilityDtos.Metrics> metrics) {
    if (i.entityId() != null && !r.visible().contains(i.entityId())) {
      return new FacilityDtos.Item(
          i.id().toString(),
          i.uStart(),
          i.uSize(),
          i.face(),
          i.kind(),
          "hidden",
          null,
          null,
          null,
          null,
          null,
          i.version());
    }
    if (i.entityId() != null) {
      EntityStatusService.Info info = r.infos().get(i.entityId());
      if (info != null) {
        return new FacilityDtos.Item(
            i.id().toString(),
            i.uStart(),
            i.uSize(),
            i.face(),
            i.kind(),
            "entity",
            info.ref(),
            i.label(),
            i.notes(),
            info.status().key(),
            metrics.get(info.id()),
            i.version());
      }
      // Visible but not (or no longer) described: an entity of the catalogue's past.
      return new FacilityDtos.Item(
          i.id().toString(),
          i.uStart(),
          i.uSize(),
          i.face(),
          i.kind(),
          "deleted",
          null,
          i.label(),
          i.notes(),
          null,
          null,
          i.version());
    }
    return new FacilityDtos.Item(
        i.id().toString(),
        i.uStart(),
        i.uSize(),
        i.face(),
        i.kind(),
        i.deletedEntityId() != null ? "deleted" : "label",
        null,
        i.label(),
        i.notes(),
        null,
        null,
        i.version());
  }

  List<FacilityDtos.Location> locate(ArgosPrincipal p, long entityId) {
    if (statuses.view(entityId) == null
        || !statuses.visible(p, List.of(entityId)).contains(entityId)) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    List<FacilityDtos.Location> out = new ArrayList<>();
    for (Placement x : repo.placements(entityId, MAX_LOCATIONS)) {
      out.add(
          new FacilityDtos.Location(
              x.siteId().toString(),
              x.siteName(),
              x.roomId().toString(),
              x.roomName(),
              x.rackId().toString(),
              x.rackName(),
              x.itemId().toString(),
              x.uStart(),
              x.uSize(),
              x.face()));
    }
    return out;
  }

  // =============================================================================================
  // sites
  // =============================================================================================

  FacilityDtos.Site createSite(ArgosPrincipal p, FacilityDtos.SiteRequest r, Actor actor) {
    FieldErrors e = new FieldErrors();
    String name = e.name(r.name(), "name", MAX_SITE_NAME);
    String description = e.text(r.description(), "description", MAX_NOTES, true);
    e.throwIfAny();
    SiteRow row = new SiteRow(UUID.randomUUID(), name, description, 1, clock.instant());
    write(
        () -> {
          limit("facility_sites", MAX_SITES, "sites");
          repo.insertSite(row, p.userId(), clock.instant());
        });
    changed(actor, Kind.SITE, row.id(), name, "created", null, siteFields(row));
    return sites(p, row.id()).get(0);
  }

  FacilityDtos.Site updateSite(ArgosPrincipal p, UUID id, FacilityDtos.SiteRequest r, Actor actor) {
    FieldErrors e = new FieldErrors();
    String name = e.name(r.name(), "name", MAX_SITE_NAME);
    String description = e.text(r.description(), "description", MAX_NOTES, true);
    int version = version(r.version(), e);
    e.throwIfAny();
    SiteRow old = repo.site(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    SiteRow row = new SiteRow(id, name, description, version, clock.instant());
    write(
        () -> {
          SiteRow now = repo.site(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
          checkVersion(now.version(), version);
          if (!repo.updateSite(row, version, p.userId(), clock.instant())) {
            throw conflict();
          }
        });
    changed(actor, Kind.SITE, id, name, "updated", siteFields(old), siteFields(row));
    return sites(p, id).get(0);
  }

  private static Map<String, Object> siteFields(SiteRow s) {
    Map<String, Object> f = new LinkedHashMap<>();
    f.put("name", s.name());
    f.put("description", s.description());
    return f;
  }

  // =============================================================================================
  // rooms
  // =============================================================================================

  FacilityDtos.Room createRoom(ArgosPrincipal p, FacilityDtos.RoomRequest r, Actor actor) {
    FieldErrors e = new FieldErrors();
    UUID siteId = uuid(r.siteId(), "site_id", e);
    RoomRow draft = roomDraft(UUID.randomUUID(), siteId, r, e);
    e.throwIfAny();
    write(
        () -> {
          if (repo.site(siteId).isEmpty()) {
            throw new ApiException(ErrorCode.NOT_FOUND);
          }
          limit("facility_rooms", MAX_ROOMS, "rooms");
          repo.insertRoom(draft, p.userId(), clock.instant());
        });
    changed(actor, Kind.ROOM, draft.id(), draft.name(), "created", null, roomFields(draft));
    return room(p, draft.id());
  }

  FacilityDtos.Room updateRoom(ArgosPrincipal p, UUID id, FacilityDtos.RoomRequest r, Actor actor) {
    RoomRow old = repo.room(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    FieldErrors e = new FieldErrors();
    if (r.siteId() != null && !r.siteId().equals(old.siteId().toString())) {
      e.add("site_id", "immutable");
    }
    RoomRow draft = roomDraft(id, old.siteId(), r, e);
    int version = version(r.version(), e);
    e.throwIfAny();
    write(
        () -> {
          RoomRow now = repo.room(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
          checkVersion(now.version(), version);
          FieldErrors g = new FieldErrors();
          for (RackRow k : repo.racksOfRoom(id)) {
            if (!new Cells(k.x(), k.y(), k.w(), k.h()).inside(draft.gridCols(), draft.gridRows())) {
              g.add(k.x() + k.w() > draft.gridCols() ? "grid_cols" : "grid_rows", "outside_grid");
            }
          }
          for (StructureRow t : repo.structuresOfRoom(id)) {
            if (!new Cells(t.x(), t.y(), t.w(), t.h()).inside(draft.gridCols(), draft.gridRows())) {
              g.add(t.x() + t.w() > draft.gridCols() ? "grid_cols" : "grid_rows", "outside_grid");
            }
          }
          g.throwIfAny();
          if (!repo.updateRoom(draft, version, p.userId(), clock.instant())) {
            throw conflict();
          }
        });
    changed(actor, Kind.ROOM, id, draft.name(), "updated", roomFields(old), roomFields(draft));
    return room(p, id);
  }

  private static RoomRow roomDraft(
      UUID id, @Nullable UUID siteId, FacilityDtos.RoomRequest r, FieldErrors e) {
    String name = e.name(r.name(), "name", MAX_ROOM_NAME);
    int cols = e.integer(r.gridCols(), "grid_cols", FacilityRules.MIN_COLS, FacilityRules.MAX_COLS);
    int rows = e.integer(r.gridRows(), "grid_rows", FacilityRules.MIN_ROWS, FacilityRules.MAX_ROWS);
    String notes = e.text(r.notes(), "notes", MAX_NOTES, true);
    return new RoomRow(id, siteId == null ? new UUID(0, 0) : siteId, name, cols, rows, notes, 1);
  }

  private static Map<String, Object> roomFields(RoomRow r) {
    Map<String, Object> f = new LinkedHashMap<>();
    f.put("site_id", r.siteId().toString());
    f.put("name", r.name());
    f.put("grid_cols", r.gridCols());
    f.put("grid_rows", r.gridRows());
    f.put("notes", r.notes());
    return f;
  }

  // =============================================================================================
  // racks
  // =============================================================================================

  FacilityDtos.Rack createRack(ArgosPrincipal p, FacilityDtos.RackRequest r, Actor actor) {
    FieldErrors e = new FieldErrors();
    UUID roomId = uuid(r.roomId(), "room_id", e);
    RackRow draft = rackDraft(UUID.randomUUID(), roomId, r, e);
    e.throwIfAny();
    write(
        () -> {
          RoomRow room = repo.room(roomId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
          limit("facility_racks", MAX_RACKS, "racks");
          checkFloor(room, rackCells(draft), draft.id());
          repo.insertRack(draft, p.userId(), clock.instant());
        });
    changed(actor, Kind.RACK, draft.id(), draft.name(), "created", null, rackFields(draft));
    return rack(p, draft.id());
  }

  FacilityDtos.Rack updateRack(ArgosPrincipal p, UUID id, FacilityDtos.RackRequest r, Actor actor) {
    RackRow old = repo.rack(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    FieldErrors e = new FieldErrors();
    if (r.roomId() != null && !r.roomId().equals(old.roomId().toString())) {
      e.add("room_id", "immutable");
    }
    RackRow draft = rackDraft(id, old.roomId(), r, e);
    int version = version(r.version(), e);
    e.throwIfAny();
    write(
        () -> {
          RackRow now = repo.rack(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
          checkVersion(now.version(), version);
          RoomRow room =
              repo.room(now.roomId()).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
          checkFloor(room, rackCells(draft), id);
          for (ItemRow i : repo.itemsOfRack(id)) {
            if (!new Span(i.uStart(), i.uSize(), i.face()).inside(draft.uHeight())) {
              throw new ApiException(ErrorCode.INVALID_REQUEST).detail("u_height", "outside_rack");
            }
          }
          if (!repo.updateRack(draft, version, p.userId(), clock.instant())) {
            throw conflict();
          }
        });
    changed(actor, Kind.RACK, id, draft.name(), "updated", rackFields(old), rackFields(draft));
    return rack(p, id);
  }

  private static RackRow rackDraft(
      UUID id, @Nullable UUID roomId, FacilityDtos.RackRequest r, FieldErrors e) {
    String name = e.name(r.name(), "name", MAX_RACK_NAME);
    int u =
        e.integer(
            r.uHeight(), "u_height", 1, FacilityRules.MAX_U_HEIGHT, FacilityRules.DEFAULT_U_HEIGHT);
    String numbering = e.choice(r.numbering(), "numbering", FacilityRules.NUMBERINGS, "bottom_up");
    int x = e.integer(r.x(), "x", 0, FacilityRules.MAX_COLS - 1);
    int y = e.integer(r.y(), "y", 0, FacilityRules.MAX_ROWS - 1);
    int w = e.integer(r.w(), "w", 1, FacilityRules.MAX_RACK_CELLS, 1);
    int h = e.integer(r.h(), "h", 1, FacilityRules.MAX_RACK_CELLS, 1);
    String facing = e.choice(r.facing(), "facing", FacilityRules.FACINGS, "S");
    String notes = e.text(r.notes(), "notes", MAX_NOTES, true);
    return new RackRow(
        id,
        roomId == null ? new UUID(0, 0) : roomId,
        name,
        u,
        numbering,
        x,
        y,
        w,
        h,
        facing,
        notes,
        1);
  }

  private static Cells rackCells(RackRow k) {
    return new Cells(k.x(), k.y(), k.w(), k.h());
  }

  /** Inside the grid and over no other rack or structure of the room ({@code self} excluded). */
  private void checkFloor(RoomRow room, Cells c, UUID self) {
    if (!c.inside(room.gridCols(), room.gridRows())) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("x", "outside_grid");
    }
    for (RackRow k : repo.racksOfRoom(room.id())) {
      if (!k.id().equals(self) && c.overlaps(rackCells(k))) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("x", "overlap");
      }
    }
    for (StructureRow t : repo.structuresOfRoom(room.id())) {
      if (!t.id().equals(self) && c.overlaps(new Cells(t.x(), t.y(), t.w(), t.h()))) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("x", "overlap");
      }
    }
  }

  private static Map<String, Object> rackFields(RackRow k) {
    Map<String, Object> f = new LinkedHashMap<>();
    f.put("room_id", k.roomId().toString());
    f.put("name", k.name());
    f.put("u_height", k.uHeight());
    f.put("numbering", k.numbering());
    f.put("x", k.x());
    f.put("y", k.y());
    f.put("w", k.w());
    f.put("h", k.h());
    f.put("facing", k.facing());
    f.put("notes", k.notes());
    return f;
  }

  // =============================================================================================
  // structures
  // =============================================================================================

  FacilityDtos.Structure createStructure(
      ArgosPrincipal p, FacilityDtos.StructureRequest r, Actor actor) {
    FieldErrors e = new FieldErrors();
    UUID roomId = uuid(r.roomId(), "room_id", e);
    StructureRow draft = structureDraft(UUID.randomUUID(), roomId, r, e);
    e.throwIfAny();
    write(
        () -> {
          RoomRow room = repo.room(roomId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
          limit("facility_structures", MAX_STRUCTURES, "structures");
          checkFloor(room, structureCells(draft), draft.id());
          repo.insertStructure(draft, p.userId(), clock.instant());
        });
    changed(
        actor,
        Kind.STRUCTURE,
        draft.id(),
        structureName(draft),
        "created",
        null,
        structureFields(draft));
    return structure(repo.structure(draft.id()).orElseThrow());
  }

  FacilityDtos.Structure updateStructure(
      ArgosPrincipal p, UUID id, FacilityDtos.StructureRequest r, Actor actor) {
    StructureRow old = repo.structure(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    FieldErrors e = new FieldErrors();
    if (r.roomId() != null && !r.roomId().equals(old.roomId().toString())) {
      e.add("room_id", "immutable");
    }
    StructureRow draft = structureDraft(id, old.roomId(), r, e);
    int version = version(r.version(), e);
    e.throwIfAny();
    write(
        () -> {
          StructureRow now =
              repo.structure(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
          checkVersion(now.version(), version);
          RoomRow room =
              repo.room(now.roomId()).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
          checkFloor(room, structureCells(draft), id);
          if (!repo.updateStructure(draft, version, p.userId(), clock.instant())) {
            throw conflict();
          }
        });
    changed(
        actor,
        Kind.STRUCTURE,
        id,
        structureName(draft),
        "updated",
        structureFields(old),
        structureFields(draft));
    return structure(repo.structure(id).orElseThrow());
  }

  private static StructureRow structureDraft(
      UUID id, @Nullable UUID roomId, FacilityDtos.StructureRequest r, FieldErrors e) {
    String kind = e.choice(r.kind(), "kind", FacilityRules.STRUCTURE_KINDS, null);
    String label = e.text(r.label(), "label", MAX_STRUCTURE_LABEL, false);
    int x = e.integer(r.x(), "x", 0, FacilityRules.MAX_COLS - 1);
    int y = e.integer(r.y(), "y", 0, FacilityRules.MAX_ROWS - 1);
    int w = e.integer(r.w(), "w", 1, FacilityRules.MAX_COLS);
    int h = e.integer(r.h(), "h", 1, FacilityRules.MAX_ROWS);
    return new StructureRow(
        id, roomId == null ? new UUID(0, 0) : roomId, kind, label, x, y, w, h, 1);
  }

  private static Cells structureCells(StructureRow t) {
    return new Cells(t.x(), t.y(), t.w(), t.h());
  }

  private static String structureName(StructureRow t) {
    return t.label() != null ? t.label() : t.kind();
  }

  private static Map<String, Object> structureFields(StructureRow t) {
    Map<String, Object> f = new LinkedHashMap<>();
    f.put("room_id", t.roomId().toString());
    f.put("kind", t.kind());
    f.put("label", t.label());
    f.put("x", t.x());
    f.put("y", t.y());
    f.put("w", t.w());
    f.put("h", t.h());
    return f;
  }

  // =============================================================================================
  // items
  // =============================================================================================

  FacilityDtos.Item createItem(ArgosPrincipal p, FacilityDtos.ItemRequest r, Actor actor) {
    FieldErrors e = new FieldErrors();
    UUID rackId = uuid(r.rackId(), "rack_id", e);
    ItemRow draft = itemDraft(p, UUID.randomUUID(), rackId, r, e);
    e.throwIfAny();
    write(
        () -> {
          RackRow rack = repo.rack(rackId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
          limit("facility_rack_items", MAX_ITEMS, "items");
          if (repo.countItemsOfRack(rackId) >= MAX_ITEMS_PER_RACK) {
            throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 120 items per rack")
                .detail("items_per_rack", "too_many");
          }
          checkRack(rack, draft);
          repo.insertItem(draft, p.userId(), clock.instant());
        });
    changed(actor, Kind.ITEM, draft.id(), itemName(draft), "created", null, itemFields(draft));
    return itemView(p, draft.id());
  }

  FacilityDtos.Item updateItem(ArgosPrincipal p, UUID id, FacilityDtos.ItemRequest r, Actor actor) {
    ItemRow old = visibleItem(p, id);
    FieldErrors e = new FieldErrors();
    if (r.rackId() != null && !r.rackId().equals(old.rackId().toString())) {
      e.add("rack_id", "immutable");
    }
    ItemRow draft = itemDraft(p, id, old.rackId(), r, e);
    int version = version(r.version(), e);
    e.throwIfAny();
    write(
        () -> {
          ItemRow now = repo.item(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
          checkVersion(now.version(), version);
          RackRow rack =
              repo.rack(now.rackId()).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
          checkRack(rack, draft);
          if (!repo.updateItem(draft, version, p.userId(), clock.instant())) {
            throw conflict();
          }
        });
    changed(actor, Kind.ITEM, id, itemName(draft), "updated", itemFields(old), itemFields(draft));
    return itemView(p, id);
  }

  void deleteItem(ArgosPrincipal p, UUID id, int version, Actor actor) {
    visibleItem(p, id);
    delete(Kind.ITEM, id, version, actor);
  }

  /** An item whose entity (if any) the user may see, or 404 (SEC-132). */
  private ItemRow visibleItem(ArgosPrincipal p, UUID id) {
    ItemRow i = repo.item(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    if (i.entityId() != null
        && !statuses.visible(p, List.of(i.entityId())).contains(i.entityId())) {
      throw new ApiException(ErrorCode.NOT_FOUND);
    }
    return i;
  }

  private ItemRow itemDraft(
      ArgosPrincipal p, UUID id, @Nullable UUID rackId, FacilityDtos.ItemRequest r, FieldErrors e) {
    int start = e.integer(r.uStart(), "u_start", 1, FacilityRules.MAX_U_HEIGHT);
    int size = e.integer(r.uSize(), "u_size", 1, FacilityRules.MAX_U_SIZE, 1);
    String face = e.choice(r.face(), "face", FacilityRules.FACES, null);
    Long entity = null;
    if (r.entityId() != null && !r.entityId().isBlank()) {
      try {
        entity = EntityIds.parse(r.entityId().strip());
      } catch (IllegalArgumentException ex) {
        e.add("entity_id", "invalid");
      }
      if (entity != null && !mountable(p, entity)) {
        e.add("entity_id", "entity_not_found");
      }
    }
    String label = e.text(r.label(), "label", MAX_ITEM_LABEL, false);
    if (entity == null && label == null && !e.has("entity_id")) {
      e.add("label", "required");
    }
    String kind =
        e.choice(r.kind(), "kind", FacilityRules.ITEM_KINDS, entity != null ? "device" : "other");
    String notes = e.text(r.notes(), "notes", MAX_NOTES, true);
    return new ItemRow(
        id,
        rackId == null ? new UUID(0, 0) : rackId,
        start,
        size,
        face,
        kind,
        entity,
        null,
        label,
        notes,
        1);
  }

  /** A network device, host or database entity the user may see. */
  boolean mountable(ArgosPrincipal p, long entityId) {
    var v = statuses.view(entityId);
    return v != null
        && EntityStatusService.KINDS.contains(v.kind().key())
        && statuses.visible(p, List.of(entityId)).contains(entityId);
  }

  /** Inside the rack and over no other item of the same face ({@code draft} itself excluded). */
  private void checkRack(RackRow rack, ItemRow draft) {
    Span s = new Span(draft.uStart(), draft.uSize(), draft.face());
    if (!s.inside(rack.uHeight())) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("u_start", "outside_rack");
    }
    for (ItemRow i : repo.itemsOfRack(rack.id())) {
      if (!i.id().equals(draft.id()) && s.conflicts(new Span(i.uStart(), i.uSize(), i.face()))) {
        throw new ApiException(ErrorCode.INVALID_REQUEST).detail("u_start", "overlap");
      }
    }
  }

  private FacilityDtos.Item itemView(ArgosPrincipal p, UUID id) {
    ItemRow i = repo.item(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    Rollup r = rollup(p, List.of(i));
    return item(i, r, statuses.metrics(p, r.infos().values()));
  }

  private static String itemName(ItemRow i) {
    if (i.label() != null) {
      return i.label();
    }
    return i.entityId() == null ? i.kind() : "entity " + EntityIds.format(i.entityId());
  }

  private static Map<String, Object> itemFields(ItemRow i) {
    Map<String, Object> f = new LinkedHashMap<>();
    f.put("rack_id", i.rackId().toString());
    f.put("u_start", i.uStart());
    f.put("u_size", i.uSize());
    f.put("face", i.face());
    f.put("kind", i.kind());
    f.put("entity_id", i.entityId() == null ? null : EntityIds.format(i.entityId()));
    f.put("label", i.label());
    f.put("notes", i.notes());
    return f;
  }

  // =============================================================================================
  // delete, import, shared
  // =============================================================================================

  void delete(Kind kind, UUID id, int version, Actor actor) {
    String[] name = new String[1];
    write(
        () -> {
          int current;
          switch (kind) {
            case SITE -> {
              SiteRow s = repo.site(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
              current = s.version();
              name[0] = s.name();
            }
            case ROOM -> {
              RoomRow s = repo.room(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
              current = s.version();
              name[0] = s.name();
            }
            case RACK -> {
              RackRow s = repo.rack(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
              current = s.version();
              name[0] = s.name();
            }
            case STRUCTURE -> {
              StructureRow s =
                  repo.structure(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
              current = s.version();
              name[0] = structureName(s);
            }
            default -> {
              ItemRow s = repo.item(id).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
              current = s.version();
              name[0] = itemName(s);
            }
          }
          checkVersion(current, version);
          if (!repo.delete(kind.table, id, version)) {
            throw conflict();
          }
        });
    changed(actor, kind, id, name[0], "deleted", Map.of("version", version), null);
  }

  FacilityDtos.ImportResult importCsv(ArgosPrincipal p, String csv, boolean dryRun, Actor actor) {
    FacilityDtos.ImportResult result = importer.run(p, csv, dryRun, clock.instant());
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("dry_run", result.dryRun());
    after.put("rows", result.rows());
    after.put("created", result.created());
    after.put("updated", result.updated());
    after.put("failed", result.failed());
    after.put("sites_created", result.sitesCreated());
    after.put("rooms_created", result.roomsCreated());
    after.put("racks_created", result.racksCreated());
    audit.record(
        AuditEvent.FACILITY_IMPORTED,
        actor,
        new Target("setting", "facility.import", "Facility import"),
        AuditResult.success(dryRun ? "dry_run" : "applied"),
        null,
        after);
    return result;
  }

  private void write(Runnable work) {
    try {
      repo.inTransaction(
          () -> {
            repo.lock();
            work.run();
            return null;
          });
    } catch (DuplicateKeyException e) {
      throw new ApiException(ErrorCode.ALREADY_EXISTS, "The name is taken").detail("name", "taken");
    }
  }

  private void limit(String table, int max, String field) {
    if (repo.count(table) >= max) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most " + max + " " + field)
          .detail(field, "too_many");
    }
  }

  private static void checkVersion(int current, int version) {
    if (current != version) {
      throw conflict();
    }
  }

  private static ApiException conflict() {
    return new ApiException(ErrorCode.VERSION_CONFLICT).detail("version", "stale");
  }

  private static int version(@Nullable Integer v, FieldErrors e) {
    if (v == null) {
      e.add("version", "required");
      return 0;
    }
    return v;
  }

  private static @Nullable UUID uuid(@Nullable String text, String field, FieldErrors e) {
    if (text == null || text.isBlank()) {
      e.add(field, "required");
      return null;
    }
    try {
      if (text.length() != 36) {
        throw new IllegalArgumentException(field);
      }
      return UUID.fromString(text);
    } catch (IllegalArgumentException ex) {
      e.add(field, "invalid");
      return null;
    }
  }

  private void changed(
      Actor actor,
      Kind kind,
      UUID id,
      String name,
      String what,
      @Nullable Map<String, Object> before,
      @Nullable Map<String, Object> after) {
    Map<String, Object> was = before;
    Map<String, Object> is = after;
    if (before != null && after != null) {
      was = new LinkedHashMap<>();
      is = new LinkedHashMap<>();
      for (String k : after.keySet()) {
        if (!Objects.equals(before.get(k), after.get(k))) {
          was.put(k, before.get(k));
          is.put(k, after.get(k));
        }
      }
    }
    audit.record(
        AuditEvent.FACILITY_CHANGED,
        actor,
        new Target(kind.target, id.toString(), name),
        AuditResult.success(what),
        was,
        is);
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MILLIS);
  }

  private static Instant millis(Instant i) {
    return i.truncatedTo(ChronoUnit.MILLIS);
  }
}
