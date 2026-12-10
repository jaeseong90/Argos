/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.ndm;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@code argos.topology_maps} (V040, docs/25 section 1; annotations V044, docs/26 section 3.4):
 * saved topology maps with optimistic locking. A write names the version it read; the row's version
 * goes up by one.
 */
@Repository
public class TopologyMapRepository {

  private static final int QUERY_TIMEOUT_SECONDS = 10;

  private static final String COLUMNS =
      "m.id, m.name, m.description, m.scope::text AS scope, m.layout::text AS layout,"
          + " m.annotations::text AS annotations, m.layout_mode, m.version, m.created_at,"
          + " m.updated_at, u.username AS updated_by";

  private static final String FROM =
      " FROM argos.topology_maps m LEFT JOIN argos.users u ON u.id = m.updated_by";

  /**
   * One stored map.
   *
   * @param id the id
   * @param name the name
   * @param description the description, or null
   * @param scopeJson the scope object as JSON text
   * @param layoutJson the layout object as JSON text
   * @param annotationsJson the annotations object as JSON text (V044)
   * @param layoutMode auto or manual
   * @param version the version
   * @param createdAt created
   * @param updatedAt last changed
   * @param updatedBy the user name of the last change, or null
   */
  public record StoredMap(
      UUID id,
      String name,
      @Nullable String description,
      String scopeJson,
      String layoutJson,
      String annotationsJson,
      String layoutMode,
      int version,
      Instant createdAt,
      Instant updatedAt,
      @Nullable String updatedBy) {}

  private final JdbcTemplate jdbc;

  public TopologyMapRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /** Every map by name. */
  public List<StoredMap> list() {
    return jdbc.query(
        "SELECT " + COLUMNS + FROM + " ORDER BY lower(m.name), m.id", (rs, n) -> row(rs));
  }

  /** One map. */
  public Optional<StoredMap> find(UUID id) {
    return jdbc
        .query("SELECT " + COLUMNS + FROM + " WHERE m.id = ?", (rs, n) -> row(rs), id)
        .stream()
        .findFirst();
  }

  /** The number of maps. */
  public int count() {
    Integer n = jdbc.queryForObject("SELECT count(*) FROM argos.topology_maps", Integer.class);
    return n == null ? 0 : n;
  }

  /**
   * Inserts a map (version 1).
   *
   * @throws org.springframework.dao.DuplicateKeyException when the name is taken
   */
  public void insert(
      UUID id,
      String name,
      @Nullable String description,
      String scopeJson,
      String layoutJson,
      String annotationsJson,
      String layoutMode,
      @Nullable UUID userId,
      Instant now) {
    Timestamp at = Timestamp.from(now);
    jdbc.update(
        "INSERT INTO argos.topology_maps (id, name, description, scope, layout, annotations,"
            + " layout_mode, version, created_at, updated_at, updated_by) VALUES (?, ?, ?,"
            + " CAST(? AS jsonb), CAST(? AS jsonb), CAST(? AS jsonb), ?, 1, ?, ?, ?)",
        id,
        name,
        description,
        scopeJson,
        layoutJson,
        annotationsJson,
        layoutMode,
        at,
        at,
        userId);
  }

  /**
   * Replaces a map when its version is still {@code version}.
   *
   * @return whether a row changed (false: unknown map or another version)
   * @throws org.springframework.dao.DuplicateKeyException when the name is taken
   */
  public boolean update(
      UUID id,
      int version,
      String name,
      @Nullable String description,
      String scopeJson,
      String layoutJson,
      String annotationsJson,
      String layoutMode,
      @Nullable UUID userId,
      Instant now) {
    return jdbc.update(
            "UPDATE argos.topology_maps SET name = ?, description = ?, scope = CAST(? AS jsonb),"
                + " layout = CAST(? AS jsonb), annotations = CAST(? AS jsonb), layout_mode = ?,"
                + " version = version + 1, updated_at = ?, updated_by = ? WHERE id = ? AND"
                + " version = ?",
            name,
            description,
            scopeJson,
            layoutJson,
            annotationsJson,
            layoutMode,
            Timestamp.from(now),
            userId,
            id,
            version)
        == 1;
  }

  /**
   * Deletes a map when its version is still {@code version}.
   *
   * @return whether a row went
   */
  public boolean delete(UUID id, int version) {
    return jdbc.update("DELETE FROM argos.topology_maps WHERE id = ? AND version = ?", id, version)
        == 1;
  }

  private static StoredMap row(ResultSet rs) throws SQLException {
    return new StoredMap(
        rs.getObject("id", UUID.class),
        rs.getString("name"),
        rs.getString("description"),
        rs.getString("scope"),
        rs.getString("layout"),
        rs.getString("annotations"),
        rs.getString("layout_mode"),
        rs.getInt("version"),
        rs.getTimestamp("created_at").toInstant(),
        rs.getTimestamp("updated_at").toInstant(),
        rs.getString("updated_by"));
  }
}
