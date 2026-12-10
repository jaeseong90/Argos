/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.facility;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The facility tables of V040 (docs/25 section 1): sites, rooms, racks, structures and rack items.
 * Every write runs in {@link #inTransaction} after {@link #lock()} (one advisory lock for all
 * facility writes: they are rare, and the overlap and limit checks read the state they guard), and
 * names the version it read ({@code WHERE id = ? AND version = ?}).
 */
@Repository
public class FacilityRepository {

  private static final int QUERY_TIMEOUT_SECONDS = 10;
  private static final int TRANSACTION_TIMEOUT_SECONDS = 30;

  /**
   * A site.
   *
   * @param id the id
   * @param name the name
   * @param description the description, or null
   * @param version the version
   * @param updatedAt last changed
   */
  public record SiteRow(
      UUID id, String name, @Nullable String description, int version, Instant updatedAt) {}

  /**
   * A room.
   *
   * @param id the id
   * @param siteId the site
   * @param name the name
   * @param gridCols columns
   * @param gridRows rows
   * @param notes notes, or null
   * @param version the version
   */
  public record RoomRow(
      UUID id,
      UUID siteId,
      String name,
      int gridCols,
      int gridRows,
      @Nullable String notes,
      int version) {}

  /**
   * A rack.
   *
   * @param id the id
   * @param roomId the room
   * @param name the name
   * @param uHeight height in U
   * @param numbering bottom_up or top_down
   * @param x column
   * @param y row
   * @param w width in cells
   * @param h depth in cells
   * @param facing N, E, S or W
   * @param notes notes, or null
   * @param version the version
   */
  public record RackRow(
      UUID id,
      UUID roomId,
      String name,
      int uHeight,
      String numbering,
      int x,
      int y,
      int w,
      int h,
      String facing,
      @Nullable String notes,
      int version) {}

  /**
   * A structure.
   *
   * @param id the id
   * @param roomId the room
   * @param kind the kind
   * @param label the label, or null
   * @param x column
   * @param y row
   * @param w width
   * @param h depth
   * @param version the version
   */
  public record StructureRow(
      UUID id,
      UUID roomId,
      String kind,
      @Nullable String label,
      int x,
      int y,
      int w,
      int h,
      int version) {}

  /**
   * A rack item.
   *
   * @param id the id
   * @param rackId the rack
   * @param uStart the lowest U
   * @param uSize the U it takes
   * @param face front, rear or full
   * @param kind device, patch_panel, blank, pdu or other
   * @param entityId the entity, or null (a label item, or the entity was deleted)
   * @param deletedEntityId the entity that was deleted (the trigger of V040), or null
   * @param label the label, or null
   * @param notes notes, or null
   * @param version the version
   */
  public record ItemRow(
      UUID id,
      UUID rackId,
      int uStart,
      int uSize,
      String face,
      String kind,
      @Nullable Long entityId,
      @Nullable Long deletedEntityId,
      @Nullable String label,
      @Nullable String notes,
      int version) {}

  /**
   * Where an entity is mounted.
   *
   * @param entityId the entity
   * @param siteId the site
   * @param siteName its name
   * @param roomId the room
   * @param roomName its name
   * @param rackId the rack
   * @param rackName its name
   * @param itemId the item
   * @param uStart the lowest U
   * @param uSize the U it takes
   * @param face front, rear or full
   */
  public record Placement(
      long entityId,
      UUID siteId,
      String siteName,
      UUID roomId,
      String roomName,
      UUID rackId,
      String rackName,
      UUID itemId,
      int uStart,
      int uSize,
      String face) {}

  private static final String SITE_COLUMNS = "id, name, description, version, updated_at";
  private static final String ROOM_COLUMNS =
      "id, site_id, name, grid_cols, grid_rows, notes, version";
  private static final String RACK_COLUMNS =
      "id, room_id, name, u_height, numbering, x, y, w, h, facing, notes, version";
  private static final String STRUCTURE_COLUMNS = "id, room_id, kind, label, x, y, w, h, version";
  private static final String ITEM_COLUMNS =
      "id, rack_id, u_start, u_size, face, kind, entity_id, deleted_entity_id, label, notes,"
          + " version";
  private static final String PLACEMENT_COLUMNS =
      "i.entity_id, s.id AS site_id, s.name AS site_name, r.id AS room_id, r.name AS room_name,"
          + " k.id AS rack_id, k.name AS rack_name, i.id AS item_id, i.u_start, i.u_size, i.face";
  private static final String PLACEMENT_FROM =
      " FROM argos.facility_rack_items i JOIN argos.facility_racks k ON k.id = i.rack_id JOIN"
          + " argos.facility_rooms r ON r.id = k.room_id JOIN argos.facility_sites s ON s.id ="
          + " r.site_id";

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;

  public FacilityRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
    TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    tx.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
    this.transactions = tx;
  }

  /** Runs {@code work} in one transaction. */
  public <T> T inTransaction(Supplier<T> work) {
    return transactions.execute(status -> work.get());
  }

  /** Takes the facility write lock until the transaction ends. */
  public void lock() {
    jdbc.execute("SELECT pg_advisory_xact_lock(hashtext('argos.facility'))");
  }

  // --- reads ---

  public List<SiteRow> sites() {
    return jdbc.query(
        "SELECT " + SITE_COLUMNS + " FROM argos.facility_sites ORDER BY lower(name), id",
        (rs, n) -> site(rs));
  }

  public Optional<SiteRow> site(UUID id) {
    return jdbc
        .query(
            "SELECT " + SITE_COLUMNS + " FROM argos.facility_sites WHERE id = ?",
            (rs, n) -> site(rs),
            id)
        .stream()
        .findFirst();
  }

  public List<RoomRow> rooms() {
    return jdbc.query(
        "SELECT " + ROOM_COLUMNS + " FROM argos.facility_rooms ORDER BY lower(name), id",
        (rs, n) -> room(rs));
  }

  public Optional<RoomRow> room(UUID id) {
    return jdbc
        .query(
            "SELECT " + ROOM_COLUMNS + " FROM argos.facility_rooms WHERE id = ?",
            (rs, n) -> room(rs),
            id)
        .stream()
        .findFirst();
  }

  public List<RackRow> racks() {
    return jdbc.query(
        "SELECT " + RACK_COLUMNS + " FROM argos.facility_racks ORDER BY lower(name), id",
        (rs, n) -> rack(rs));
  }

  public List<RackRow> racksOfRoom(UUID roomId) {
    return jdbc.query(
        "SELECT " + RACK_COLUMNS + " FROM argos.facility_racks WHERE room_id = ? ORDER BY y, x",
        (rs, n) -> rack(rs),
        roomId);
  }

  public Optional<RackRow> rack(UUID id) {
    return jdbc
        .query(
            "SELECT " + RACK_COLUMNS + " FROM argos.facility_racks WHERE id = ?",
            (rs, n) -> rack(rs),
            id)
        .stream()
        .findFirst();
  }

  public List<StructureRow> structuresOfRoom(UUID roomId) {
    return jdbc.query(
        "SELECT "
            + STRUCTURE_COLUMNS
            + " FROM argos.facility_structures WHERE room_id = ? ORDER BY y, x, id",
        (rs, n) -> structure(rs),
        roomId);
  }

  public Optional<StructureRow> structure(UUID id) {
    return jdbc
        .query(
            "SELECT " + STRUCTURE_COLUMNS + " FROM argos.facility_structures WHERE id = ?",
            (rs, n) -> structure(rs),
            id)
        .stream()
        .findFirst();
  }

  /** Every item (the rollups of the site list: at most 20,000 rows). */
  public List<ItemRow> items() {
    return jdbc.query(
        "SELECT " + ITEM_COLUMNS + " FROM argos.facility_rack_items", (rs, n) -> item(rs));
  }

  public List<ItemRow> itemsOfRack(UUID rackId) {
    return jdbc.query(
        "SELECT "
            + ITEM_COLUMNS
            + " FROM argos.facility_rack_items WHERE rack_id = ? ORDER BY u_start, face, id",
        (rs, n) -> item(rs),
        rackId);
  }

  public List<ItemRow> itemsOfRoom(UUID roomId) {
    return jdbc.query(
        "SELECT i."
            + ITEM_COLUMNS.replace(", ", ", i.")
            + " FROM argos.facility_rack_items i JOIN argos.facility_racks k ON k.id = i.rack_id"
            + " WHERE k.room_id = ?",
        (rs, n) -> item(rs),
        roomId);
  }

  public Optional<ItemRow> item(UUID id) {
    return jdbc
        .query(
            "SELECT " + ITEM_COLUMNS + " FROM argos.facility_rack_items WHERE id = ?",
            (rs, n) -> item(rs),
            id)
        .stream()
        .findFirst();
  }

  /** Where an entity is mounted, by site, room, rack and U. */
  public List<Placement> placements(long entityId, int max) {
    return jdbc.query(
        "SELECT "
            + PLACEMENT_COLUMNS
            + PLACEMENT_FROM
            + " WHERE i.entity_id = ? ORDER BY lower(s.name), lower(r.name), lower(k.name),"
            + " i.u_start LIMIT ?",
        (rs, n) -> placement(rs),
        entityId,
        max);
  }

  /** The first place each entity is mounted (by site, room, rack and U). */
  public Map<Long, Placement> firstPlacements(Collection<Long> entityIds) {
    Map<Long, Placement> out = new HashMap<>();
    if (entityIds.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT DISTINCT ON (i.entity_id) "
            + PLACEMENT_COLUMNS
            + PLACEMENT_FROM
            + " WHERE i.entity_id = ANY (?) ORDER BY i.entity_id, lower(s.name), lower(r.name),"
            + " lower(k.name), i.u_start",
        (PreparedStatement ps) ->
            ps.setArray(1, ps.getConnection().createArrayOf("bigint", entityIds.toArray())),
        (ResultSet rs) -> {
          Placement p = placement(rs);
          out.put(p.entityId(), p);
        });
    return out;
  }

  /** The entity ids mounted in any rack (the unplaced panel of docs/26 section 4.6). */
  public Set<Long> mountedEntityIds() {
    Set<Long> out = new HashSet<>();
    jdbc.query(
        "SELECT DISTINCT entity_id FROM argos.facility_rack_items WHERE entity_id IS NOT NULL",
        (ResultSet rs) -> {
          out.add(rs.getLong(1));
        });
    return out;
  }

  /** Every place the entities are mounted, by site, room, rack and U, at most {@code max}. */
  public List<Placement> placementsOf(Collection<Long> entityIds, int max) {
    if (entityIds.isEmpty()) {
      return List.of();
    }
    return jdbc.query(
        "SELECT "
            + PLACEMENT_COLUMNS
            + PLACEMENT_FROM
            + " WHERE i.entity_id = ANY (?) ORDER BY lower(s.name), lower(r.name), lower(k.name),"
            + " i.u_start LIMIT ?",
        (PreparedStatement ps) -> {
          ps.setArray(1, ps.getConnection().createArrayOf("bigint", entityIds.toArray()));
          ps.setInt(2, max);
        },
        (rs, n) -> placement(rs));
  }

  /**
   * A rack or a labelled item whose name or label contains a text (facility find, docs/26 section
   * 3.1.6).
   *
   * @param itemId the item, or null for a rack
   * @param entityId the item's entity, or null
   * @param label the item's label, or null
   * @param uStart its first U (0 for a rack)
   * @param uSize its size (0 for a rack)
   * @param face its face, or null for a rack
   */
  public record TextHit(
      UUID siteId,
      String siteName,
      UUID roomId,
      String roomName,
      UUID rackId,
      String rackName,
      @Nullable UUID itemId,
      @Nullable Long entityId,
      @Nullable String label,
      int uStart,
      int uSize,
      @Nullable String face) {}

  /**
   * Racks whose name and items whose label contains {@code text} (case ignored, LIKE wildcards
   * taken literally), racks first, at most {@code max} of each.
   */
  public List<TextHit> textHits(String text, int max) {
    String like =
        "%"
            + text.toLowerCase(java.util.Locale.ROOT)
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")
            + "%";
    List<TextHit> out = new ArrayList<>();
    jdbc.query(
        "SELECT s.id AS site_id, s.name AS site_name, r.id AS room_id, r.name AS room_name, k.id AS"
            + " rack_id, k.name AS rack_name FROM argos.facility_racks k JOIN argos.facility_rooms"
            + " r ON r.id = k.room_id JOIN argos.facility_sites s ON s.id = r.site_id WHERE"
            + " lower(k.name) LIKE ? ORDER BY lower(s.name), lower(r.name), lower(k.name) LIMIT ?",
        (PreparedStatement ps) -> {
          ps.setString(1, like);
          ps.setInt(2, max);
        },
        (ResultSet rs) -> {
          out.add(
              new TextHit(
                  rs.getObject("site_id", UUID.class),
                  rs.getString("site_name"),
                  rs.getObject("room_id", UUID.class),
                  rs.getString("room_name"),
                  rs.getObject("rack_id", UUID.class),
                  rs.getString("rack_name"),
                  null,
                  null,
                  null,
                  0,
                  0,
                  null));
        });
    jdbc.query(
        "SELECT i.entity_id, s.id AS site_id, s.name AS site_name, r.id AS room_id, r.name AS"
            + " room_name, k.id AS rack_id, k.name AS rack_name, i.id AS item_id, i.u_start,"
            + " i.u_size, i.face, i.label"
            + PLACEMENT_FROM
            + " WHERE i.label IS NOT NULL AND lower(i.label) LIKE ? ORDER BY lower(s.name),"
            + " lower(r.name), lower(k.name), i.u_start LIMIT ?",
        (PreparedStatement ps) -> {
          ps.setString(1, like);
          ps.setInt(2, max);
        },
        (ResultSet rs) -> {
          long e = rs.getLong("entity_id");
          Long entity = rs.wasNull() ? null : e;
          out.add(
              new TextHit(
                  rs.getObject("site_id", UUID.class),
                  rs.getString("site_name"),
                  rs.getObject("room_id", UUID.class),
                  rs.getString("room_name"),
                  rs.getObject("rack_id", UUID.class),
                  rs.getString("rack_name"),
                  rs.getObject("item_id", UUID.class),
                  entity,
                  rs.getString("label"),
                  rs.getInt("u_start"),
                  rs.getInt("u_size"),
                  rs.getString("face")));
        });
    return out;
  }

  public int count(String table) {
    String t =
        switch (table) {
          case "facility_sites",
              "facility_rooms",
              "facility_racks",
              "facility_structures",
              "facility_rack_items" ->
              table;
          default -> throw new IllegalArgumentException(table);
        };
    Integer n = jdbc.queryForObject("SELECT count(*) FROM argos." + t, Integer.class);
    return n == null ? 0 : n;
  }

  public int countItemsOfRack(UUID rackId) {
    Integer n =
        jdbc.queryForObject(
            "SELECT count(*) FROM argos.facility_rack_items WHERE rack_id = ?",
            Integer.class,
            rackId);
    return n == null ? 0 : n;
  }

  // --- writes (inside a transaction after lock()) ---

  public void insertSite(SiteRow r, @Nullable UUID userId, Instant now) {
    Timestamp at = Timestamp.from(now);
    jdbc.update(
        "INSERT INTO argos.facility_sites (id, name, description, version, created_at,"
            + " updated_at, updated_by) VALUES (?, ?, ?, 1, ?, ?, ?)",
        r.id(),
        r.name(),
        r.description(),
        at,
        at,
        userId);
  }

  public boolean updateSite(SiteRow r, int version, @Nullable UUID userId, Instant now) {
    return jdbc.update(
            "UPDATE argos.facility_sites SET name = ?, description = ?, version = version + 1,"
                + " updated_at = ?, updated_by = ? WHERE id = ? AND version = ?",
            r.name(),
            r.description(),
            Timestamp.from(now),
            userId,
            r.id(),
            version)
        == 1;
  }

  public void insertRoom(RoomRow r, @Nullable UUID userId, Instant now) {
    Timestamp at = Timestamp.from(now);
    jdbc.update(
        "INSERT INTO argos.facility_rooms (id, site_id, name, grid_cols, grid_rows, notes,"
            + " version, created_at, updated_at, updated_by) VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?, ?)",
        r.id(),
        r.siteId(),
        r.name(),
        r.gridCols(),
        r.gridRows(),
        r.notes(),
        at,
        at,
        userId);
  }

  public boolean updateRoom(RoomRow r, int version, @Nullable UUID userId, Instant now) {
    return jdbc.update(
            "UPDATE argos.facility_rooms SET name = ?, grid_cols = ?, grid_rows = ?, notes = ?,"
                + " version = version + 1, updated_at = ?, updated_by = ? WHERE id = ? AND"
                + " version = ?",
            r.name(),
            r.gridCols(),
            r.gridRows(),
            r.notes(),
            Timestamp.from(now),
            userId,
            r.id(),
            version)
        == 1;
  }

  public void insertRack(RackRow r, @Nullable UUID userId, Instant now) {
    Timestamp at = Timestamp.from(now);
    jdbc.update(
        "INSERT INTO argos.facility_racks (id, room_id, name, u_height, numbering, x, y, w, h,"
            + " facing, notes, version, created_at, updated_at, updated_by) VALUES (?, ?, ?, ?,"
            + " ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?)",
        r.id(),
        r.roomId(),
        r.name(),
        r.uHeight(),
        r.numbering(),
        r.x(),
        r.y(),
        r.w(),
        r.h(),
        r.facing(),
        r.notes(),
        at,
        at,
        userId);
  }

  public boolean updateRack(RackRow r, int version, @Nullable UUID userId, Instant now) {
    return jdbc.update(
            "UPDATE argos.facility_racks SET name = ?, u_height = ?, numbering = ?, x = ?, y = ?,"
                + " w = ?, h = ?, facing = ?, notes = ?, version = version + 1, updated_at = ?,"
                + " updated_by = ? WHERE id = ? AND version = ?",
            r.name(),
            r.uHeight(),
            r.numbering(),
            r.x(),
            r.y(),
            r.w(),
            r.h(),
            r.facing(),
            r.notes(),
            Timestamp.from(now),
            userId,
            r.id(),
            version)
        == 1;
  }

  public void insertStructure(StructureRow r, @Nullable UUID userId, Instant now) {
    Timestamp at = Timestamp.from(now);
    jdbc.update(
        "INSERT INTO argos.facility_structures (id, room_id, kind, label, x, y, w, h, version,"
            + " created_at, updated_at, updated_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?)",
        r.id(),
        r.roomId(),
        r.kind(),
        r.label(),
        r.x(),
        r.y(),
        r.w(),
        r.h(),
        at,
        at,
        userId);
  }

  public boolean updateStructure(StructureRow r, int version, @Nullable UUID userId, Instant now) {
    return jdbc.update(
            "UPDATE argos.facility_structures SET kind = ?, label = ?, x = ?, y = ?, w = ?, h = ?,"
                + " version = version + 1, updated_at = ?, updated_by = ? WHERE id = ? AND"
                + " version = ?",
            r.kind(),
            r.label(),
            r.x(),
            r.y(),
            r.w(),
            r.h(),
            Timestamp.from(now),
            userId,
            r.id(),
            version)
        == 1;
  }

  public void insertItem(ItemRow r, @Nullable UUID userId, Instant now) {
    Timestamp at = Timestamp.from(now);
    jdbc.update(
        "INSERT INTO argos.facility_rack_items (id, rack_id, u_start, u_size, face, kind,"
            + " entity_id, label, notes, version, created_at, updated_at, updated_by) VALUES (?,"
            + " ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?)",
        ps -> {
          ps.setObject(1, r.id());
          ps.setObject(2, r.rackId());
          ps.setInt(3, r.uStart());
          ps.setInt(4, r.uSize());
          ps.setString(5, r.face());
          ps.setString(6, r.kind());
          setLong(ps, 7, r.entityId());
          ps.setString(8, r.label());
          ps.setString(9, r.notes());
          ps.setTimestamp(10, at);
          ps.setTimestamp(11, at);
          ps.setObject(12, userId);
        });
  }

  public boolean updateItem(ItemRow r, int version, @Nullable UUID userId, Instant now) {
    Timestamp at = Timestamp.from(now);
    return jdbc.update(
            "UPDATE argos.facility_rack_items SET u_start = ?, u_size = ?, face = ?, kind = ?,"
                + " entity_id = ?, deleted_entity_id = CASE WHEN ?::bigint IS NULL THEN"
                + " deleted_entity_id END, label = ?, notes = ?, version = version + 1,"
                + " updated_at = ?, updated_by = ? WHERE id = ? AND version = ?",
            ps -> {
              ps.setInt(1, r.uStart());
              ps.setInt(2, r.uSize());
              ps.setString(3, r.face());
              ps.setString(4, r.kind());
              setLong(ps, 5, r.entityId());
              setLong(ps, 6, r.entityId());
              ps.setString(7, r.label());
              ps.setString(8, r.notes());
              ps.setTimestamp(9, at);
              ps.setObject(10, userId);
              ps.setObject(11, r.id());
              ps.setInt(12, version);
            })
        == 1;
  }

  /**
   * Gives a rack a name without a new version (a batch frees the names it moves around before it
   * writes the final ones; the batch's own update then bumps the version once).
   */
  public void renameRack(UUID id, String name) {
    jdbc.update("UPDATE argos.facility_racks SET name = ? WHERE id = ?", name, id);
  }

  /**
   * Deletes a row of a facility table when its version is still {@code version} (children go with
   * it: ON DELETE CASCADE).
   *
   * @return whether a row went
   */
  public boolean delete(String table, UUID id, int version) {
    String t =
        switch (table) {
          case "facility_sites",
              "facility_rooms",
              "facility_racks",
              "facility_structures",
              "facility_rack_items" ->
              table;
          default -> throw new IllegalArgumentException(table);
        };
    return jdbc.update("DELETE FROM argos." + t + " WHERE id = ? AND version = ?", id, version)
        == 1;
  }

  // --- rows ---

  private static void setLong(PreparedStatement ps, int i, @Nullable Long v) throws SQLException {
    if (v == null) {
      ps.setNull(i, Types.BIGINT);
    } else {
      ps.setLong(i, v);
    }
  }

  private static SiteRow site(ResultSet rs) throws SQLException {
    return new SiteRow(
        rs.getObject("id", UUID.class),
        rs.getString("name"),
        rs.getString("description"),
        rs.getInt("version"),
        rs.getTimestamp("updated_at").toInstant());
  }

  private static RoomRow room(ResultSet rs) throws SQLException {
    return new RoomRow(
        rs.getObject("id", UUID.class),
        rs.getObject("site_id", UUID.class),
        rs.getString("name"),
        rs.getInt("grid_cols"),
        rs.getInt("grid_rows"),
        rs.getString("notes"),
        rs.getInt("version"));
  }

  private static RackRow rack(ResultSet rs) throws SQLException {
    return new RackRow(
        rs.getObject("id", UUID.class),
        rs.getObject("room_id", UUID.class),
        rs.getString("name"),
        rs.getInt("u_height"),
        rs.getString("numbering"),
        rs.getInt("x"),
        rs.getInt("y"),
        rs.getInt("w"),
        rs.getInt("h"),
        rs.getString("facing"),
        rs.getString("notes"),
        rs.getInt("version"));
  }

  private static StructureRow structure(ResultSet rs) throws SQLException {
    return new StructureRow(
        rs.getObject("id", UUID.class),
        rs.getObject("room_id", UUID.class),
        rs.getString("kind"),
        rs.getString("label"),
        rs.getInt("x"),
        rs.getInt("y"),
        rs.getInt("w"),
        rs.getInt("h"),
        rs.getInt("version"));
  }

  private static ItemRow item(ResultSet rs) throws SQLException {
    long e = rs.getLong("entity_id");
    Long entity = rs.wasNull() ? null : e;
    long g = rs.getLong("deleted_entity_id");
    Long gone = rs.wasNull() ? null : g;
    return new ItemRow(
        rs.getObject("id", UUID.class),
        rs.getObject("rack_id", UUID.class),
        rs.getInt("u_start"),
        rs.getInt("u_size"),
        rs.getString("face"),
        rs.getString("kind"),
        entity,
        gone,
        rs.getString("label"),
        rs.getString("notes"),
        rs.getInt("version"));
  }

  private static Placement placement(ResultSet rs) throws SQLException {
    return new Placement(
        rs.getLong("entity_id"),
        rs.getObject("site_id", UUID.class),
        rs.getString("site_name"),
        rs.getObject("room_id", UUID.class),
        rs.getString("room_name"),
        rs.getObject("rack_id", UUID.class),
        rs.getString("rack_name"),
        rs.getObject("item_id", UUID.class),
        rs.getInt("u_start"),
        rs.getInt("u_size"),
        rs.getString("face"));
  }
}
