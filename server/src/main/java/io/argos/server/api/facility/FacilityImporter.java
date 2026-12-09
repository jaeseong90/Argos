/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.api.facility;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import io.argos.server.auth.ArgosPrincipal;
import io.argos.server.entity.api.EntityIds;
import io.argos.server.facility.FacilityCsv;
import io.argos.server.facility.FacilityRules;
import io.argos.server.facility.FacilityRules.Cells;
import io.argos.server.facility.FacilityRules.Span;
import io.argos.server.storage.postgres.facility.FacilityRepository;
import io.argos.server.storage.postgres.facility.FacilityRepository.ItemRow;
import io.argos.server.storage.postgres.facility.FacilityRepository.RackRow;
import io.argos.server.storage.postgres.facility.FacilityRepository.RoomRow;
import io.argos.server.storage.postgres.facility.FacilityRepository.SiteRow;
import io.argos.server.storage.postgres.facility.FacilityRepository.StructureRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The facility CSV import (docs/25 section 3.4). Under the facility lock it reads the state, checks
 * every row against it and the rows before it (sites, rooms and racks a row creates are seen by the
 * next rows), and writes the valid rows together unless it is a dry run. A row whose parents do not
 * exist creates them only when the row itself is valid. An entity is a visible network device (name
 * or management address), host or database (name), or an entity id; an entity the user may not see
 * answers {@code entity_not_found} as an unknown one (SEC-132).
 */
final class FacilityImporter {

  /** Data rows at most. */
  static final int MAX_ROWS = 2000;

  /** Characters of the CSV at most (1 MB). */
  static final int MAX_CHARS = 1_048_576;

  private static final Pattern DIGITS = Pattern.compile("[0-9]{1,20}");

  private final FacilityRepository repo;
  private final EntityStatusService statuses;

  FacilityImporter(FacilityRepository repo, EntityStatusService statuses) {
    this.repo = repo;
    this.statuses = statuses;
  }

  /** One write of the import, in row order. */
  private sealed interface Op {}

  private record NewSite(SiteRow row) implements Op {}

  private record NewRoom(RoomRow row) implements Op {}

  private record NewRack(RackRow row) implements Op {}

  private record NewItem(ItemRow row) implements Op {}

  private record ChangedItem(ItemRow row, int version) implements Op {}

  /** A refused row. */
  private static final class RowError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    final String reason;

    RowError(String reason) {
      super(reason, null, false, false);
      this.reason = reason;
    }
  }

  /** The facility state the rows are checked against (and change). */
  private final class Model {
    final Map<String, SiteRow> sites = new HashMap<>();
    final Map<String, RoomRow> rooms = new HashMap<>();
    final Map<String, RackRow> racks = new HashMap<>();
    final Map<UUID, List<Cells>> floor = new HashMap<>();
    final Map<UUID, List<ItemRow>> items = new HashMap<>();
    int siteCount;
    int roomCount;
    int rackCount;
    int itemCount;

    Model() {
      for (SiteRow s : repo.sites()) {
        sites.put(lower(s.name()), s);
      }
      for (RoomRow r : repo.rooms()) {
        rooms.put(r.siteId() + "\u0000" + lower(r.name()), r);
      }
      for (RackRow k : repo.racks()) {
        racks.put(k.roomId() + "\u0000" + lower(k.name()), k);
        floor
            .computeIfAbsent(k.roomId(), x -> new ArrayList<>())
            .add(new Cells(k.x(), k.y(), k.w(), k.h()));
      }
      for (RoomRow r : rooms.values()) {
        for (StructureRow t : repo.structuresOfRoom(r.id())) {
          floor
              .computeIfAbsent(r.id(), x -> new ArrayList<>())
              .add(new Cells(t.x(), t.y(), t.w(), t.h()));
        }
      }
      for (ItemRow i : repo.items()) {
        items.computeIfAbsent(i.rackId(), x -> new ArrayList<>()).add(i);
        itemCount++;
      }
      siteCount = sites.size();
      roomCount = rooms.size();
      rackCount = racks.size();
    }
  }

  /** The entities rows may name. */
  private record Entities(Set<Long> ids, Map<String, Set<Long>> byName) {}

  FacilityDtos.ImportResult run(ArgosPrincipal p, String csv, boolean dryRun, Instant now) {
    if (csv.length() > MAX_CHARS) {
      throw new ApiException(ErrorCode.PAYLOAD_TOO_LARGE).detail("csv", "too_large");
    }
    List<FacilityCsv.Row> rows;
    try {
      rows = FacilityCsv.parse(csv, MAX_ROWS);
    } catch (FacilityCsv.CsvException e) {
      if (e.reason().equals("too_many_rows")) {
        throw new ApiException(ErrorCode.LIMIT_EXCEEDED, "At most 2,000 rows")
            .detail("rows", "too_many");
      }
      throw new ApiException(ErrorCode.INVALID_REQUEST).detail("csv", e.reason());
    }
    Entities entities = entities(p);
    return repo.inTransaction(
        () -> {
          repo.lock();
          Model m = new Model();
          List<Op> ops = new ArrayList<>();
          List<FacilityDtos.ImportRow> results = new ArrayList<>();
          Set<String> seen = new HashSet<>();
          int created = 0;
          int updated = 0;
          int failed = 0;
          int sitesCreated = 0;
          int roomsCreated = 0;
          int racksCreated = 0;
          for (FacilityCsv.Row row : rows) {
            try {
              List<Op> rowOps = row(p, row, m, entities, seen);
              for (Op op : rowOps) {
                if (op instanceof NewSite) {
                  sitesCreated++;
                } else if (op instanceof NewRoom) {
                  roomsCreated++;
                } else if (op instanceof NewRack) {
                  racksCreated++;
                }
              }
              Op last = rowOps.get(rowOps.size() - 1);
              if (last instanceof ChangedItem c) {
                updated++;
                results.add(
                    new FacilityDtos.ImportRow(
                        row.line(), "update", null, c.row().id().toString()));
              } else {
                created++;
                results.add(
                    new FacilityDtos.ImportRow(
                        row.line(),
                        "create",
                        null,
                        dryRun ? null : ((NewItem) last).row().id().toString()));
              }
              ops.addAll(rowOps);
            } catch (RowError e) {
              failed++;
              results.add(new FacilityDtos.ImportRow(row.line(), "error", e.reason, null));
            }
          }
          if (!dryRun) {
            for (Op op : ops) {
              switch (op) {
                case NewSite s -> repo.insertSite(s.row(), p.userId(), now);
                case NewRoom r -> repo.insertRoom(r.row(), p.userId(), now);
                case NewRack k -> repo.insertRack(k.row(), p.userId(), now);
                case NewItem i -> repo.insertItem(i.row(), p.userId(), now);
                case ChangedItem c -> {
                  if (!repo.updateItem(c.row(), c.version(), p.userId(), now)) {
                    throw new ApiException(ErrorCode.VERSION_CONFLICT).detail("version", "stale");
                  }
                }
              }
            }
          }
          return new FacilityDtos.ImportResult(
              dryRun,
              rows.size(),
              created,
              updated,
              failed,
              sitesCreated,
              roomsCreated,
              racksCreated,
              results);
        });
  }

  private List<Op> row(
      ArgosPrincipal p, FacilityCsv.Row row, Model m, Entities entities, Set<String> seen) {
    if (row.values().containsKey("_extra")) {
      throw new RowError("extra_columns");
    }
    String site = name(row.get("site"), FacilityService.MAX_SITE_NAME);
    String room = name(row.get("room"), FacilityService.MAX_ROOM_NAME);
    String rack = name(row.get("rack"), FacilityService.MAX_RACK_NAME);
    int start = integer(row.get("u_start"), 1, FacilityRules.MAX_U_HEIGHT, null, "invalid_u_start");
    int size = integer(row.get("u_size"), 1, FacilityRules.MAX_U_SIZE, 1, "invalid_u_size");
    String face = row.get("face").toLowerCase(Locale.ROOT);
    if (!FacilityRules.FACES.contains(face)) {
      throw new RowError("invalid_face");
    }
    String labelText = row.get("label");
    String label = labelText.isEmpty() ? null : labelText;
    if (label != null
        && (label.length() > FacilityService.MAX_ITEM_LABEL
            || FacilityRules.control(label, false))) {
      throw new RowError("invalid_label");
    }
    Long entity = entity(row.get("entity"), entities);
    if (entity == null && label == null) {
      throw new RowError("label_required");
    }
    String kindText = row.get("kind").toLowerCase(Locale.ROOT);
    String kind = kindText.isEmpty() ? (entity != null ? "device" : "other") : kindText;
    if (!FacilityRules.ITEM_KINDS.contains(kind)) {
      throw new RowError("invalid_kind");
    }
    List<Op> ops = new ArrayList<>();
    // Parents (written to the model only when the row is valid).
    SiteRow siteRow = m.sites.get(lower(site));
    boolean newSite = siteRow == null;
    if (newSite) {
      if (m.siteCount >= FacilityService.MAX_SITES) {
        throw new RowError("limit_exceeded");
      }
      siteRow = new SiteRow(UUID.randomUUID(), site, null, 1, Instant.EPOCH);
      ops.add(new NewSite(siteRow));
    }
    String roomKey = siteRow.id() + "\u0000" + lower(room);
    RoomRow roomRow = newSite ? null : m.rooms.get(roomKey);
    boolean newRoom = roomRow == null;
    if (newRoom) {
      if (m.roomCount >= FacilityService.MAX_ROOMS) {
        throw new RowError("limit_exceeded");
      }
      roomRow =
          new RoomRow(
              UUID.randomUUID(),
              siteRow.id(),
              room,
              FacilityRules.IMPORT_ROOM_COLS,
              FacilityRules.IMPORT_ROOM_ROWS,
              null,
              1);
      ops.add(new NewRoom(roomRow));
    }
    String rackKey = roomRow.id() + "\u0000" + lower(rack);
    RackRow rackRow = newRoom ? null : m.racks.get(rackKey);
    boolean newRack = rackRow == null;
    if (newRack) {
      if (m.rackCount >= FacilityService.MAX_RACKS) {
        throw new RowError("limit_exceeded");
      }
      List<Cells> taken = newRoom ? List.of() : m.floor.getOrDefault(roomRow.id(), List.of());
      Optional<Cells> free = FacilityRules.firstFree(roomRow.gridCols(), roomRow.gridRows(), taken);
      if (free.isEmpty()) {
        throw new RowError("room_full");
      }
      rackRow =
          new RackRow(
              UUID.randomUUID(),
              roomRow.id(),
              rack,
              FacilityRules.DEFAULT_U_HEIGHT,
              "bottom_up",
              free.get().x(),
              free.get().y(),
              1,
              1,
              "S",
              null,
              1);
      ops.add(new NewRack(rackRow));
    }
    Span span = new Span(start, size, face);
    if (!span.inside(rackRow.uHeight())) {
      throw new RowError("outside_rack");
    }
    String itemKey = rackRow.id() + "\u0000" + face + "\u0000" + start;
    if (seen.contains(itemKey)) {
      throw new RowError("duplicate_row");
    }
    List<ItemRow> inRack = newRack ? List.of() : m.items.getOrDefault(rackRow.id(), List.of());
    ItemRow existing = null;
    for (ItemRow i : inRack) {
      if (i.face().equals(face) && i.uStart() == start) {
        existing = i;
        break;
      }
    }
    if (existing != null
        && existing.entityId() != null
        && !statuses.visible(p, List.of(existing.entityId())).contains(existing.entityId())) {
      throw new RowError("hidden_item");
    }
    for (ItemRow i : inRack) {
      boolean self = existing != null && i.id().equals(existing.id());
      if (!self && span.conflicts(new Span(i.uStart(), i.uSize(), i.face()))) {
        throw new RowError("overlap");
      }
    }
    ItemRow item;
    if (existing != null) {
      item =
          new ItemRow(
              existing.id(),
              existing.rackId(),
              start,
              size,
              face,
              kind,
              entity,
              entity == null ? existing.deletedEntityId() : null,
              label,
              existing.notes(),
              existing.version());
      ops.add(new ChangedItem(item, existing.version()));
    } else {
      if (inRack.size() >= FacilityService.MAX_ITEMS_PER_RACK
          || m.itemCount >= FacilityService.MAX_ITEMS) {
        throw new RowError("limit_exceeded");
      }
      item =
          new ItemRow(
              UUID.randomUUID(),
              rackRow.id(),
              start,
              size,
              face,
              kind,
              entity,
              null,
              label,
              null,
              1);
      ops.add(new NewItem(item));
    }
    // The row is valid: the model sees it.
    if (newSite) {
      m.sites.put(lower(site), siteRow);
      m.siteCount++;
    }
    if (newRoom) {
      m.rooms.put(roomKey, roomRow);
      m.roomCount++;
    }
    if (newRack) {
      m.racks.put(rackKey, rackRow);
      m.rackCount++;
      m.floor
          .computeIfAbsent(roomRow.id(), x -> new ArrayList<>())
          .add(new Cells(rackRow.x(), rackRow.y(), rackRow.w(), rackRow.h()));
    }
    List<ItemRow> list = m.items.computeIfAbsent(rackRow.id(), x -> new ArrayList<>());
    if (existing != null) {
      list.remove(existing);
    } else {
      m.itemCount++;
    }
    list.add(item);
    seen.add(itemKey);
    return ops;
  }

  private Entities entities(ArgosPrincipal p) {
    Map<Long, EntityStatusService.Info> visible = statuses.mountable(p);
    Map<String, Set<Long>> byName = new HashMap<>();
    for (EntityStatusService.Info i : visible.values()) {
      byName.computeIfAbsent(lower(i.name()), k -> new HashSet<>()).add(i.id());
      if (i.address() != null) {
        byName.computeIfAbsent(lower(i.address()), k -> new HashSet<>()).add(i.id());
      }
    }
    return new Entities(visible.keySet(), byName);
  }

  private static @Nullable Long entity(String text, Entities entities) {
    if (text.isEmpty()) {
      return null;
    }
    if (DIGITS.matcher(text).matches()) {
      try {
        long id = EntityIds.parse(text);
        if (entities.ids().contains(id)) {
          return id;
        }
      } catch (IllegalArgumentException e) {
        // not an id: a name of digits
      }
    }
    Set<Long> found = entities.byName().getOrDefault(lower(text), Set.of());
    if (found.size() > 1) {
      throw new RowError("entity_ambiguous");
    }
    if (found.isEmpty()) {
      throw new RowError("entity_not_found");
    }
    return found.iterator().next();
  }

  private static String name(String value, int max) {
    if (value.isEmpty() || value.length() > max || FacilityRules.control(value, false)) {
      throw new RowError("invalid_name");
    }
    return value;
  }

  private static int integer(
      String value, int min, int max, @Nullable Integer fallback, String reason) {
    if (value.isEmpty()) {
      if (fallback == null) {
        throw new RowError(reason);
      }
      return fallback;
    }
    try {
      int v = Integer.parseInt(value);
      if (v < min || v > max) {
        throw new RowError(reason);
      }
      return v;
    } catch (NumberFormatException e) {
      throw new RowError(reason);
    }
  }

  private static String lower(String s) {
    return s.toLowerCase(Locale.ROOT);
  }
}
