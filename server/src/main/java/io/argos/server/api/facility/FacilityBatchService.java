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
import io.argos.server.storage.postgres.facility.FacilityRepository;
import io.argos.server.storage.postgres.facility.FacilityRepository.ItemRow;
import io.argos.server.storage.postgres.facility.FacilityRepository.RackRow;
import io.argos.server.storage.postgres.facility.FacilityRepository.RoomRow;
import io.argos.server.storage.postgres.facility.FacilityRepository.StructureRow;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * The batch writes of a facility edit session (docs/26 section 4.2, ADR-0011 C-328): every change
 * of a room's floor plan (racks and structures, and the room's own grid) or of a rack's items, sent
 * once when the operator saves. One transaction, all or nothing:
 *
 * <ol>
 *   <li>Every op is checked on its own (op, target, id, version, ref; field names {@code
 *       ops[i].<field>}).
 *   <li>Under the facility write lock, each update and delete must name an object of this room or
 *       rack at the version read; otherwise 409 {@code version_conflict} with one detail per stale
 *       op ({@code ops[i].version: stale}, {@code ops[i].id: gone}, {@code room.version: stale}).
 *       The answer carries no current values (the error body holds field and reason only,
 *       DSN-14-05): the editor reads the room or rack again to show the difference.
 *   <li>The fields of each op: a create takes the defaults of the single writes for what it does
 *       not carry, an update keeps the current value (an empty text clears notes or a label, an
 *       empty entity_id unmounts the entity).
 *   <li>The final layout is checked whatever the order of the ops: inside the grid or the rack, no
 *       overlap, rack names unique in the room, a rack not lower than its items, the limits.
 *   <li>Then the writes, and one {@code FACILITY_CHANGED} audit record with the counts.
 * </ol>
 *
 * An item whose entity the user may not see answers like an unknown item ({@code ops[i].id: gone}),
 * an entity the user may not see like an unknown one ({@code entity_not_found}); hidden items still
 * block the U they take (SEC-136).
 */
@Service
public class FacilityBatchService {

  /** Ops of a room batch at most. */
  static final int MAX_ROOM_OPS = 500;

  /** Ops of a rack batch at most. */
  static final int MAX_RACK_OPS = 200;

  private static final Pattern REF = Pattern.compile(FacilityBatchDtos.REF_PATTERN);
  private static final Set<String> OPS = Set.of("create", "update", "delete");
  private static final Set<String> ROOM_TARGETS = Set.of("rack", "structure");

  private final FacilityRepository repo;
  private final FacilityService facility;
  private final EntityStatusService statuses;
  private final AuditService audit;
  private final Clock clock;

  public FacilityBatchService(
      FacilityRepository repo,
      FacilityService facility,
      EntityStatusService statuses,
      AuditService audit,
      Clock clock) {
    this.repo = repo;
    this.facility = facility;
    this.statuses = statuses;
    this.audit = audit;
    this.clock = clock;
  }

  // =============================================================================================
  // room batch
  // =============================================================================================

  /**
   * One op of a room batch, its kind known.
   *
   * @param index its index
   * @param op create, update or delete
   * @param rack whether it is of a rack (else of a structure)
   * @param id the object (update, delete; a new id for create)
   * @param version the version read (update, delete)
   * @param source the op as sent
   */
  private record RoomStep(
      int index, String op, boolean rack, UUID id, int version, FacilityBatchDtos.RoomOp source) {}

  FacilityBatchDtos.RoomBatchResult roomBatch(
      ArgosPrincipal p,
      UUID roomId,
      FacilityBatchDtos.@Nullable RoomBatchRequest body,
      Actor actor) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("body", "required");
    }
    List<FacilityBatchDtos.RoomOp> ops = body.ops() == null ? List.of() : body.ops();
    if (ops.size() > MAX_ROOM_OPS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 500 operations per batch")
          .detail("ops", "too_many");
    }
    if (ops.isEmpty() && body.room() == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("ops", "required");
    }
    boolean dry = Boolean.TRUE.equals(body.dryRun());
    FieldErrors e = new FieldErrors();
    RoomRow patch = null;
    int roomVersion = 0;
    if (body.room() != null) {
      FacilityBatchDtos.RoomPatch r = body.room();
      String name = e.name(r.name(), "room.name", FacilityService.MAX_ROOM_NAME);
      int cols =
          e.integer(r.gridCols(), "room.grid_cols", FacilityRules.MIN_COLS, FacilityRules.MAX_COLS);
      int rows =
          e.integer(r.gridRows(), "room.grid_rows", FacilityRules.MIN_ROWS, FacilityRules.MAX_ROWS);
      String notes = e.text(r.notes(), "room.notes", FacilityService.MAX_NOTES, true);
      if (r.version() == null) {
        e.add("room.version", "required");
      } else {
        roomVersion = r.version();
      }
      patch = new RoomRow(roomId, new UUID(0, 0), name, cols, rows, notes, 1);
    }
    List<RoomStep> steps = new ArrayList<>();
    Set<UUID> named = new HashSet<>();
    for (int i = 0; i < ops.size(); i++) {
      FacilityBatchDtos.RoomOp o = ops.get(i);
      String f = "ops[" + i + "].";
      if (o == null) {
        e.add("ops[" + i + "]", "required");
        continue;
      }
      String op = e.choice(o.op(), f + "op", OPS, null);
      String target = e.choice(o.target(), f + "target", ROOM_TARGETS, null);
      if (!OPS.contains(op) || !ROOM_TARGETS.contains(target)) {
        continue;
      }
      UUID id = stepId(op, o.id(), o.ref(), o.version(), f, named, e);
      if (id != null) {
        int version = o.version() == null ? 0 : o.version();
        steps.add(new RoomStep(i, op, target.equals("rack"), id, version, o));
      }
    }
    e.throwIfAny();
    RoomRow roomPatch = patch;
    int roomVersionRead = roomVersion;
    List<FacilityBatchDtos.Created> created = new ArrayList<>();
    RoomRow[] before = new RoomRow[1];
    write(
        () -> {
          RoomRow room = repo.room(roomId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
          before[0] = room;
          Map<UUID, RackRow> racks = new LinkedHashMap<>();
          for (RackRow k : repo.racksOfRoom(roomId)) {
            racks.put(k.id(), k);
          }
          Map<UUID, StructureRow> structures = new LinkedHashMap<>();
          for (StructureRow t : repo.structuresOfRoom(roomId)) {
            structures.put(t.id(), t);
          }
          // Versions first: a stale session gets 409 whatever else it holds.
          ApiException conflict = new ApiException(ErrorCode.VERSION_CONFLICT);
          boolean stale = false;
          if (roomPatch != null && room.version() != roomVersionRead) {
            conflict.detail("room.version", "stale");
            stale = true;
          }
          for (RoomStep s : steps) {
            if (s.op().equals("create")) {
              continue;
            }
            Integer current =
                s.rack()
                    ? (racks.containsKey(s.id()) ? racks.get(s.id()).version() : null)
                    : (structures.containsKey(s.id()) ? structures.get(s.id()).version() : null);
            if (current == null) {
              conflict.detail("ops[" + s.index() + "].id", "gone");
              stale = true;
            } else if (current != s.version()) {
              conflict.detail("ops[" + s.index() + "].version", "stale");
              stale = true;
            }
          }
          if (stale) {
            throw conflict;
          }
          // The rows after each op (an update keeps what it does not carry).
          FieldErrors g = new FieldErrors();
          Map<Integer, RackRow> rackRows = new HashMap<>();
          Map<Integer, StructureRow> structureRows = new HashMap<>();
          for (RoomStep s : steps) {
            if (s.op().equals("delete")) {
              continue;
            }
            String field = "ops[" + s.index() + "].";
            if (s.rack()) {
              RackRow old = racks.get(s.id());
              RackRow k = rackRow(s.id(), roomId, s.source(), old, field, g);
              rackRows.put(s.index(), k);
              if (old != null && k.uHeight() < old.uHeight()) {
                for (ItemRow item : repo.itemsOfRack(s.id())) {
                  if (!new Span(item.uStart(), item.uSize(), item.face()).inside(k.uHeight())) {
                    g.add(field + "u_height", "outside_rack");
                    break;
                  }
                }
              }
            } else {
              structureRows.put(
                  s.index(),
                  structureRow(s.id(), roomId, s.source(), structures.get(s.id()), field, g));
            }
          }
          g.throwIfAny();
          // The final layout.
          RoomRow finalRoom =
              roomPatch == null
                  ? room
                  : new RoomRow(
                      roomId,
                      room.siteId(),
                      roomPatch.name(),
                      roomPatch.gridCols(),
                      roomPatch.gridRows(),
                      roomPatch.notes(),
                      room.version());
          Map<UUID, RackRow> finalRacks = new LinkedHashMap<>(racks);
          Map<UUID, StructureRow> finalStructures = new LinkedHashMap<>(structures);
          Map<UUID, Integer> opOf = new HashMap<>();
          int racksDelta = 0;
          int structuresDelta = 0;
          for (RoomStep s : steps) {
            opOf.put(s.id(), s.index());
            if (s.op().equals("delete")) {
              if (s.rack()) {
                finalRacks.remove(s.id());
                racksDelta--;
              } else {
                finalStructures.remove(s.id());
                structuresDelta--;
              }
              continue;
            }
            if (s.rack()) {
              finalRacks.put(s.id(), rackRows.get(s.index()));
            } else {
              finalStructures.put(s.id(), structureRows.get(s.index()));
            }
            if (s.op().equals("create")) {
              if (s.rack()) {
                racksDelta++;
              } else {
                structuresDelta++;
              }
            }
          }
          if (racksDelta > 0
              && repo.count("facility_racks") + racksDelta > FacilityService.MAX_RACKS) {
            throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 2000 racks")
                .detail("racks", "too_many");
          }
          if (structuresDelta > 0
              && repo.count("facility_structures") + structuresDelta
                  > FacilityService.MAX_STRUCTURES) {
            throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 2000 structures")
                .detail("structures", "too_many");
          }
          checkLayout(finalRoom, finalRacks, finalStructures, opOf, roomPatch != null);
          if (dry) {
            return;
          }
          // The writes: deletes, names moved out of the way, the room, updates, creates.
          for (RoomStep s : steps) {
            if (s.op().equals("delete")
                && !repo.delete(
                    s.rack() ? "facility_racks" : "facility_structures", s.id(), s.version())) {
              throw new ApiException(ErrorCode.VERSION_CONFLICT)
                  .detail("ops[" + s.index() + "].version", "stale");
            }
          }
          for (RoomStep s : steps) {
            if (s.op().equals("update") && s.rack()) {
              RackRow old = racks.get(s.id());
              if (!old.name().equalsIgnoreCase(rackRows.get(s.index()).name())) {
                repo.renameRack(s.id(), temporaryName(s.id()));
              }
            }
          }
          if (roomPatch != null
              && !repo.updateRoom(finalRoom, roomVersionRead, p.userId(), clock.instant())) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT).detail("room.version", "stale");
          }
          for (RoomStep s : steps) {
            if (!s.op().equals("update")) {
              continue;
            }
            boolean ok =
                s.rack()
                    ? repo.updateRack(
                        rackRows.get(s.index()), s.version(), p.userId(), clock.instant())
                    : repo.updateStructure(
                        structureRows.get(s.index()), s.version(), p.userId(), clock.instant());
            if (!ok) {
              throw new ApiException(ErrorCode.VERSION_CONFLICT)
                  .detail("ops[" + s.index() + "].version", "stale");
            }
          }
          for (RoomStep s : steps) {
            if (!s.op().equals("create")) {
              continue;
            }
            if (s.rack()) {
              repo.insertRack(rackRows.get(s.index()), p.userId(), clock.instant());
            } else {
              repo.insertStructure(structureRows.get(s.index()), p.userId(), clock.instant());
            }
            created.add(
                new FacilityBatchDtos.Created(
                    s.index(),
                    s.source().ref(),
                    s.rack() ? "rack" : "structure",
                    s.id().toString()));
          }
        });
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("dry_run", dry);
    after.put("ops", steps.size());
    for (RoomStep s : steps) {
      after.merge(
          s.op() + "_" + (s.rack() ? "racks" : "structures"),
          1,
          (x, y) -> (Integer) x + (Integer) y);
    }
    if (roomPatch != null) {
      after.put("room_changed", true);
    }
    audit.record(
        AuditEvent.FACILITY_CHANGED,
        actor,
        new Target(FacilityService.Kind.ROOM.target, roomId.toString(), before[0].name()),
        AuditResult.success(dry ? "batch_dry_run" : "batch"),
        null,
        after);
    return new FacilityBatchDtos.RoomBatchResult(
        dry,
        counts(steps.stream().map(RoomStep::op).toList()),
        dry ? List.of() : List.copyOf(created),
        dry ? null : facility.room(p, roomId));
  }

  /**
   * The final layout of a room: every rack and structure inside the grid, no two over the same
   * cell, rack names unique (case ignored). A problem is reported on the op that touched the object
   * ({@code ops[i].x: outside_grid|overlap}, {@code ops[i].name: taken}); an untouched object
   * outside a smaller grid on {@code room.grid_cols} or {@code room.grid_rows}.
   */
  private static void checkLayout(
      RoomRow room,
      Map<UUID, RackRow> racks,
      Map<UUID, StructureRow> structures,
      Map<UUID, Integer> opOf,
      boolean roomChanged) {
    FieldErrors g = new FieldErrors();
    List<UUID> ids = new ArrayList<>();
    List<Cells> cells = new ArrayList<>();
    racks.forEach(
        (id, k) -> {
          ids.add(id);
          cells.add(new Cells(k.x(), k.y(), k.w(), k.h()));
        });
    structures.forEach(
        (id, t) -> {
          ids.add(id);
          cells.add(new Cells(t.x(), t.y(), t.w(), t.h()));
        });
    int cols = room.gridCols();
    int rows = room.gridRows();
    int[] owner = new int[cols * rows];
    for (int n = 0; n < ids.size(); n++) {
      Cells c = cells.get(n);
      Integer op = opOf.get(ids.get(n));
      if (!c.inside(cols, rows)) {
        if (op != null) {
          g.add("ops[" + op + "].x", "outside_grid");
        } else if (roomChanged) {
          g.add(c.x() + c.w() > cols ? "room.grid_cols" : "room.grid_rows", "outside_grid");
        }
        continue;
      }
      for (int y = c.y(); y < c.y() + c.h(); y++) {
        for (int x = c.x(); x < c.x() + c.w(); x++) {
          int at = y * cols + x;
          if (owner[at] == 0) {
            owner[at] = n + 1;
            continue;
          }
          Integer blame = op != null ? op : opOf.get(ids.get(owner[at] - 1));
          if (blame != null) {
            g.add("ops[" + blame + "].x", "overlap");
          }
        }
      }
    }
    Map<String, UUID> names = new HashMap<>();
    for (RackRow k : racks.values()) {
      UUID prior = names.putIfAbsent(k.name().toLowerCase(Locale.ROOT), k.id());
      if (prior != null) {
        Integer blame = opOf.containsKey(k.id()) ? opOf.get(k.id()) : opOf.get(prior);
        if (blame != null) {
          g.add("ops[" + blame + "].name", "taken");
        }
      }
    }
    g.throwIfAny();
  }

  /** A name no rack can be given (32 characters, starts with a tilde). */
  private static String temporaryName(UUID id) {
    return ("~" + id.toString().replace("-", "")).substring(0, FacilityService.MAX_RACK_NAME);
  }

  /** A rack after an op: the op's fields, else those of {@code base} (an update), else defaults. */
  private static RackRow rackRow(
      UUID id,
      UUID roomId,
      FacilityBatchDtos.RoomOp o,
      @Nullable RackRow base,
      String f,
      FieldErrors e) {
    String name =
        o.name() == null && base != null
            ? base.name()
            : e.name(o.name(), f + "name", FacilityService.MAX_RACK_NAME);
    if (name.startsWith("~")) {
      e.add(f + "name", "invalid");
    }
    int u =
        e.integer(
            o.uHeight(),
            f + "u_height",
            1,
            FacilityRules.MAX_U_HEIGHT,
            base != null ? base.uHeight() : FacilityRules.DEFAULT_U_HEIGHT);
    String numbering =
        e.choice(
            o.numbering(),
            f + "numbering",
            FacilityRules.NUMBERINGS,
            base != null ? base.numbering() : "bottom_up");
    int x =
        base != null && o.x() == null
            ? base.x()
            : e.integer(o.x(), f + "x", 0, FacilityRules.MAX_COLS - 1);
    int y =
        base != null && o.y() == null
            ? base.y()
            : e.integer(o.y(), f + "y", 0, FacilityRules.MAX_ROWS - 1);
    int w = e.integer(o.w(), f + "w", 1, FacilityRules.MAX_RACK_CELLS, base != null ? base.w() : 1);
    int h = e.integer(o.h(), f + "h", 1, FacilityRules.MAX_RACK_CELLS, base != null ? base.h() : 1);
    String facing =
        e.choice(
            o.facing(), f + "facing", FacilityRules.FACINGS, base != null ? base.facing() : "S");
    String notes =
        o.notes() == null && base != null
            ? base.notes()
            : e.text(o.notes(), f + "notes", FacilityService.MAX_NOTES, true);
    return new RackRow(id, roomId, name, u, numbering, x, y, w, h, facing, notes, 1);
  }

  /** A structure after an op, as {@link #rackRow}. */
  private static StructureRow structureRow(
      UUID id,
      UUID roomId,
      FacilityBatchDtos.RoomOp o,
      @Nullable StructureRow base,
      String f,
      FieldErrors e) {
    String kind =
        e.choice(
            o.kind(), f + "kind", FacilityRules.STRUCTURE_KINDS, base != null ? base.kind() : null);
    String label =
        o.label() == null && base != null
            ? base.label()
            : e.text(o.label(), f + "label", FacilityService.MAX_STRUCTURE_LABEL, false);
    int x =
        base != null && o.x() == null
            ? base.x()
            : e.integer(o.x(), f + "x", 0, FacilityRules.MAX_COLS - 1);
    int y =
        base != null && o.y() == null
            ? base.y()
            : e.integer(o.y(), f + "y", 0, FacilityRules.MAX_ROWS - 1);
    int w =
        base != null && o.w() == null
            ? base.w()
            : e.integer(o.w(), f + "w", 1, FacilityRules.MAX_COLS);
    int h =
        base != null && o.h() == null
            ? base.h()
            : e.integer(o.h(), f + "h", 1, FacilityRules.MAX_ROWS);
    return new StructureRow(id, roomId, kind, label, x, y, w, h, 1);
  }

  // =============================================================================================
  // rack batch
  // =============================================================================================

  /**
   * One op of a rack batch.
   *
   * @param index its index
   * @param op create, update or delete
   * @param id the item (a new id for create)
   * @param version the version read (update, delete)
   * @param source the op as sent
   */
  private record RackStep(
      int index, String op, UUID id, int version, FacilityBatchDtos.RackOp source) {}

  FacilityBatchDtos.RackBatchResult rackBatch(
      ArgosPrincipal p,
      UUID rackId,
      FacilityBatchDtos.@Nullable RackBatchRequest body,
      Actor actor) {
    if (body == null) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("body", "required");
    }
    List<FacilityBatchDtos.RackOp> ops = body.ops() == null ? List.of() : body.ops();
    if (ops.size() > MAX_RACK_OPS) {
      throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 200 operations per batch")
          .detail("ops", "too_many");
    }
    if (ops.isEmpty()) {
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("ops", "required");
    }
    boolean dry = Boolean.TRUE.equals(body.dryRun());
    FieldErrors e = new FieldErrors();
    List<RackStep> steps = new ArrayList<>();
    Set<UUID> named = new HashSet<>();
    for (int i = 0; i < ops.size(); i++) {
      FacilityBatchDtos.RackOp o = ops.get(i);
      String f = "ops[" + i + "].";
      if (o == null) {
        e.add("ops[" + i + "]", "required");
        continue;
      }
      String op = e.choice(o.op(), f + "op", OPS, null);
      if (!OPS.contains(op)) {
        continue;
      }
      UUID id = stepId(op, o.id(), o.ref(), o.version(), f, named, e);
      if (id != null) {
        steps.add(new RackStep(i, op, id, o.version() == null ? 0 : o.version(), o));
      }
    }
    e.throwIfAny();
    // Entities named by the ops: the user must see them (entity_not_found otherwise, SEC-136).
    Map<Integer, Long> entities = new HashMap<>();
    for (RackStep s : steps) {
      String raw = s.source().entityId();
      if (s.op().equals("delete") || raw == null || raw.isBlank()) {
        continue;
      }
      String field = "ops[" + s.index() + "].entity_id";
      try {
        long id = EntityIds.parse(raw.strip());
        if (facility.mountable(p, id)) {
          entities.put(s.index(), id);
        } else {
          e.add(field, "entity_not_found");
        }
      } catch (IllegalArgumentException ex) {
        e.add(field, "invalid");
      }
    }
    e.throwIfAny();
    List<FacilityBatchDtos.Created> created = new ArrayList<>();
    String[] rackName = new String[1];
    write(
        () -> {
          RackRow rack = repo.rack(rackId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
          rackName[0] = rack.name();
          Map<UUID, ItemRow> items = new LinkedHashMap<>();
          List<Long> mounted = new ArrayList<>();
          for (ItemRow item : repo.itemsOfRack(rackId)) {
            items.put(item.id(), item);
            if (item.entityId() != null) {
              mounted.add(item.entityId());
            }
          }
          Set<Long> visible = statuses.visible(p, mounted);
          ApiException conflict = new ApiException(ErrorCode.VERSION_CONFLICT);
          boolean stale = false;
          for (RackStep s : steps) {
            if (s.op().equals("create")) {
              continue;
            }
            ItemRow cur = items.get(s.id());
            if (cur == null || (cur.entityId() != null && !visible.contains(cur.entityId()))) {
              conflict.detail("ops[" + s.index() + "].id", "gone");
              stale = true;
            } else if (cur.version() != s.version()) {
              conflict.detail("ops[" + s.index() + "].version", "stale");
              stale = true;
            }
          }
          if (stale) {
            throw conflict;
          }
          FieldErrors g = new FieldErrors();
          Map<Integer, ItemRow> rows = new HashMap<>();
          for (RackStep s : steps) {
            if (!s.op().equals("delete")) {
              rows.put(
                  s.index(),
                  itemRow(
                      s.id(),
                      rackId,
                      s.source(),
                      items.get(s.id()),
                      entities.get(s.index()),
                      "ops[" + s.index() + "].",
                      g));
            }
          }
          g.throwIfAny();
          Map<UUID, ItemRow> finalItems = new LinkedHashMap<>(items);
          Map<UUID, Integer> opOf = new HashMap<>();
          int delta = 0;
          for (RackStep s : steps) {
            opOf.put(s.id(), s.index());
            switch (s.op()) {
              case "delete" -> {
                finalItems.remove(s.id());
                delta--;
              }
              case "update" -> finalItems.put(s.id(), rows.get(s.index()));
              default -> {
                finalItems.put(s.id(), rows.get(s.index()));
                delta++;
              }
            }
          }
          if (finalItems.size() > FacilityService.MAX_ITEMS_PER_RACK) {
            throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 120 items per rack")
                .detail("items_per_rack", "too_many");
          }
          if (delta > 0 && repo.count("facility_rack_items") + delta > FacilityService.MAX_ITEMS) {
            throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 20000 items")
                .detail("items", "too_many");
          }
          checkRack(rack, finalItems, opOf);
          if (dry) {
            return;
          }
          for (RackStep s : steps) {
            if (s.op().equals("delete")
                && !repo.delete("facility_rack_items", s.id(), s.version())) {
              throw new ApiException(ErrorCode.VERSION_CONFLICT)
                  .detail("ops[" + s.index() + "].version", "stale");
            }
          }
          for (RackStep s : steps) {
            if (s.op().equals("update")
                && !repo.updateItem(
                    rows.get(s.index()), s.version(), p.userId(), clock.instant())) {
              throw new ApiException(ErrorCode.VERSION_CONFLICT)
                  .detail("ops[" + s.index() + "].version", "stale");
            }
          }
          for (RackStep s : steps) {
            if (s.op().equals("create")) {
              repo.insertItem(rows.get(s.index()), p.userId(), clock.instant());
              created.add(
                  new FacilityBatchDtos.Created(
                      s.index(), s.source().ref(), "item", s.id().toString()));
            }
          }
        });
    Map<String, Object> after = new LinkedHashMap<>();
    after.put("dry_run", dry);
    after.put("ops", steps.size());
    for (RackStep s : steps) {
      after.merge(s.op() + "_items", 1, (x, y) -> (Integer) x + (Integer) y);
    }
    audit.record(
        AuditEvent.FACILITY_CHANGED,
        actor,
        new Target(FacilityService.Kind.RACK.target, rackId.toString(), rackName[0]),
        AuditResult.success(dry ? "batch_dry_run" : "batch"),
        null,
        after);
    return new FacilityBatchDtos.RackBatchResult(
        dry,
        counts(steps.stream().map(RackStep::op).toList()),
        dry ? List.of() : List.copyOf(created),
        dry ? null : facility.rack(p, rackId));
  }

  /**
   * The final items of a rack: each inside the rack, no two on the same U of the same face (hidden
   * items included); reported on the op that touched the item ({@code ops[i].u_start}).
   */
  private static void checkRack(RackRow rack, Map<UUID, ItemRow> items, Map<UUID, Integer> opOf) {
    FieldErrors g = new FieldErrors();
    List<ItemRow> list = new ArrayList<>(items.values());
    for (int n = 0; n < list.size(); n++) {
      ItemRow a = list.get(n);
      Integer op = opOf.get(a.id());
      Span s = new Span(a.uStart(), a.uSize(), a.face());
      if (!s.inside(rack.uHeight())) {
        if (op != null) {
          g.add("ops[" + op + "].u_start", "outside_rack");
        }
        continue;
      }
      for (int m = n + 1; m < list.size(); m++) {
        ItemRow b = list.get(m);
        if (s.conflicts(new Span(b.uStart(), b.uSize(), b.face()))) {
          Integer blame = opOf.get(b.id()) != null ? opOf.get(b.id()) : op;
          if (blame != null) {
            g.add("ops[" + blame + "].u_start", "overlap");
          }
        }
      }
    }
    g.throwIfAny();
  }

  /**
   * An item after an op: the op's fields, else those of {@code base} (an update), else defaults. An
   * empty label or notes clears it; an empty entity_id unmounts the entity.
   */
  private static ItemRow itemRow(
      UUID id,
      UUID rackId,
      FacilityBatchDtos.RackOp o,
      @Nullable ItemRow base,
      @Nullable Long entity,
      String f,
      FieldErrors e) {
    int start =
        base != null && o.uStart() == null
            ? base.uStart()
            : e.integer(o.uStart(), f + "u_start", 1, FacilityRules.MAX_U_HEIGHT);
    int size =
        e.integer(
            o.uSize(), f + "u_size", 1, FacilityRules.MAX_U_SIZE, base != null ? base.uSize() : 1);
    String face =
        e.choice(o.face(), f + "face", FacilityRules.FACES, base != null ? base.face() : null);
    Long ent = entity;
    if (ent == null && base != null && o.entityId() == null) {
      ent = base.entityId();
    }
    String label =
        o.label() == null && base != null
            ? base.label()
            : e.text(o.label(), f + "label", FacilityService.MAX_ITEM_LABEL, false);
    if (ent == null && label == null) {
      e.add(f + "label", "required");
    }
    String defaultKind = ent != null ? "device" : "other";
    String kind =
        e.choice(
            o.kind(),
            f + "kind",
            FacilityRules.ITEM_KINDS,
            base != null ? base.kind() : defaultKind);
    String notes =
        o.notes() == null && base != null
            ? base.notes()
            : e.text(o.notes(), f + "notes", FacilityService.MAX_NOTES, true);
    return new ItemRow(id, rackId, start, size, face, kind, ent, null, label, notes, 1);
  }

  // =============================================================================================
  // shared
  // =============================================================================================

  /**
   * The id an op names: a new id for a create (its ref checked), the id it names for an update or a
   * delete (with the version read, each id once per batch); null when missing or malformed.
   */
  private static @Nullable UUID stepId(
      String op,
      @Nullable String rawId,
      @Nullable String ref,
      @Nullable Integer version,
      String f,
      Set<UUID> named,
      FieldErrors e) {
    if (op.equals("create")) {
      if (ref != null && !REF.matcher(ref).matches()) {
        e.add(f + "ref", "invalid");
      }
      return UUID.randomUUID();
    }
    UUID id = uuid(rawId, f + "id", e);
    if (version == null) {
      e.add(f + "version", "required");
    }
    if (id != null && !named.add(id)) {
      e.add(f + "id", "duplicate");
    }
    return id;
  }

  private static FacilityBatchDtos.Counts counts(List<String> ops) {
    int c = 0;
    int u = 0;
    int d = 0;
    for (String op : ops) {
      switch (op) {
        case "create" -> c++;
        case "update" -> u++;
        default -> d++;
      }
    }
    return new FacilityBatchDtos.Counts(c, u, d);
  }

  private void write(Runnable work) {
    try {
      repo.inTransaction(
          () -> {
            repo.lock();
            work.run();
            return null;
          });
    } catch (DuplicateKeyException ex) {
      // Rack names are checked on the final layout; only the room name of the site is left.
      throw new ApiException(ErrorCode.ALREADY_EXISTS, "The name is taken")
          .detail("room.name", "taken");
    }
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
}
