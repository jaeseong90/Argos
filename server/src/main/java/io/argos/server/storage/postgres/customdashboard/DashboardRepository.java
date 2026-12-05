/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.customdashboard;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * {@code dashboards} (PostgreSQL V015; 15 §9.14, ADR-0010 C-266): the user-defined dashboards of
 * {@code /api/v1/dashboards}. The reads join the owner's and last editor's names; who may read or
 * change a row is decided by the service ({@code CustomDashboardService}), not here.
 */
@Repository
public class DashboardRepository {

  /** Seconds a statement may take. */
  static final int QUERY_TIMEOUT_SECONDS = 10;

  /** Columns of a row with its definition, {@code d} the dashboard, {@code o} the owner. */
  private static final String COLUMNS =
      "d.id, d.owner_id, COALESCE(o.display_name, o.username), d.title, d.description,"
          + " d.visibility, d.definition::text, d.definition_version, d.revision, d.created_at,"
          + " d.updated_at, d.updated_by, COALESCE(e.display_name, e.username),"
          + " CASE WHEN jsonb_typeof(d.definition -> 'widgets') = 'array'"
          + " THEN jsonb_array_length(d.definition -> 'widgets') ELSE 0 END,"
          + " ARRAY(SELECT dt.team_id FROM argos.dashboard_teams dt WHERE dt.dashboard_id = d.id"
          + " ORDER BY dt.team_id)";

  private static final String FROM =
      " FROM argos.dashboards d JOIN argos.users o ON o.id = d.owner_id"
          + " LEFT JOIN argos.users e ON e.id = d.updated_by";

  private final JdbcTemplate jdbc;

  public DashboardRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /**
   * One dashboard.
   *
   * @param id the dashboard id
   * @param ownerId the owner
   * @param ownerName the owner's display name, else user name
   * @param title the title
   * @param description the description, or null
   * @param visibility {@code private}, {@code shared} or {@code team}
   * @param definitionJson the definition as JSON text, or null in a list (not read there)
   * @param definitionVersion the definition's format version
   * @param revision the revision (raised by every update)
   * @param createdAt creation time
   * @param updatedAt time of the last change
   * @param updatedBy the user of the last change, or null
   * @param updatedByName that user's display name, else user name, or null
   * @param widgetCount widgets of the definition
   * @param teamIds the teams a {@code team} dashboard is shared with (V023 {@code
   *     dashboard_teams}), sorted; empty otherwise
   */
  public record DashboardRow(
      UUID id,
      UUID ownerId,
      String ownerName,
      String title,
      @Nullable String description,
      String visibility,
      @Nullable String definitionJson,
      int definitionVersion,
      int revision,
      Instant createdAt,
      Instant updatedAt,
      @Nullable UUID updatedBy,
      @Nullable String updatedByName,
      int widgetCount,
      List<UUID> teamIds) {

    public DashboardRow {
      teamIds = teamIds == null ? List.of() : List.copyOf(teamIds);
    }
  }

  /**
   * The values of a new dashboard or of an update.
   *
   * @param title the title
   * @param description the description, or null
   * @param visibility {@code private}, {@code shared} or {@code team}
   * @param definitionJson the validated definition as JSON text
   * @param definitionVersion its format version
   * @param teamIds the teams of a {@code team} dashboard (empty otherwise)
   */
  public record DashboardValues(
      String title,
      @Nullable String description,
      String visibility,
      String definitionJson,
      int definitionVersion,
      List<UUID> teamIds) {

    public DashboardValues {
      teamIds = teamIds == null ? List.of() : List.copyOf(teamIds);
    }
  }

  /** Inserts a dashboard of {@code ownerId} (revision 1). */
  public void insert(UUID id, UUID ownerId, DashboardValues v) {
    jdbc.update(
        "INSERT INTO argos.dashboards (id, owner_id, title, description, visibility, definition,"
            + " definition_version, revision, created_at, updated_at, updated_by)"
            + " VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), ?, 1, now(), now(), ?)",
        id,
        ownerId,
        v.title(),
        v.description(),
        v.visibility(),
        v.definitionJson(),
        v.definitionVersion(),
        ownerId);
    replaceTeams(id, v.teamIds());
  }

  /** Replaces the teams a dashboard is shared with. */
  private void replaceTeams(UUID id, List<UUID> teamIds) {
    jdbc.update("DELETE FROM argos.dashboard_teams WHERE dashboard_id = ?", id);
    for (UUID team : teamIds) {
      jdbc.update(
          "INSERT INTO argos.dashboard_teams (dashboard_id, team_id) VALUES (?, ?)"
              + " ON CONFLICT DO NOTHING",
          id,
          team);
    }
  }

  /** The dashboard with its definition. */
  public Optional<DashboardRow> find(UUID id) {
    return jdbc
        .query("SELECT " + COLUMNS + FROM + " WHERE d.id = ?", DashboardRepository::row, id)
        .stream()
        .findFirst();
  }

  /**
   * The dashboards {@code userId} may read (own ones, shared ones, and team ones of its teams or,
   * for an administrator, every team one), newest change first, at most {@code limit}, without
   * their definitions.
   */
  public List<DashboardRow> listVisible(UUID userId, boolean admin, int limit) {
    return jdbc.query(
        "SELECT "
            + COLUMNS
            + FROM
            + " WHERE d.owner_id = ? OR d.visibility = 'shared'"
            + " OR (d.visibility = 'team' AND (? OR EXISTS (SELECT 1 FROM argos.dashboard_teams dt"
            + " JOIN argos.team_members m ON m.team_id = dt.team_id"
            + " WHERE dt.dashboard_id = d.id AND m.user_id = ?)))"
            + " ORDER BY d.updated_at DESC, d.id LIMIT ?",
        (rs, i) -> withoutDefinition(row(rs, i)),
        userId,
        admin,
        userId,
        limit);
  }

  /** Dashboards {@code ownerId} owns. */
  public int countOwned(UUID ownerId) {
    Integer n =
        jdbc.queryForObject(
            "SELECT count(*) FROM argos.dashboards WHERE owner_id = ?", Integer.class, ownerId);
    return n == null ? 0 : n;
  }

  /**
   * Replaces the values of a dashboard when its revision is still {@code expectedRevision}.
   *
   * @return the new revision, or empty when the dashboard is gone or another update came first
   */
  public Optional<Integer> update(
      UUID id, int expectedRevision, DashboardValues v, @Nullable UUID updatedBy) {
    List<Integer> revision =
        jdbc.query(
            "UPDATE argos.dashboards SET title = ?, description = ?, visibility = ?,"
                + " definition = CAST(? AS jsonb), definition_version = ?,"
                + " revision = revision + 1, updated_at = now(), updated_by = ?"
                + " WHERE id = ? AND revision = ? RETURNING revision",
            (rs, i) -> rs.getInt(1),
            v.title(),
            v.description(),
            v.visibility(),
            v.definitionJson(),
            v.definitionVersion(),
            updatedBy,
            id,
            expectedRevision);
    Optional<Integer> out = revision.stream().findFirst();
    if (out.isPresent()) {
      replaceTeams(id, v.teamIds());
    }
    return out;
  }

  /** Deletes a dashboard; false when it does not exist. */
  public boolean delete(UUID id) {
    return jdbc.update("DELETE FROM argos.dashboards WHERE id = ?", id) > 0;
  }

  private static DashboardRow withoutDefinition(DashboardRow r) {
    return new DashboardRow(
        r.id(),
        r.ownerId(),
        r.ownerName(),
        r.title(),
        r.description(),
        r.visibility(),
        null,
        r.definitionVersion(),
        r.revision(),
        r.createdAt(),
        r.updatedAt(),
        r.updatedBy(),
        r.updatedByName(),
        r.widgetCount(),
        r.teamIds());
  }

  private static DashboardRow row(ResultSet rs, int i) throws SQLException {
    return new DashboardRow(
        rs.getObject(1, UUID.class),
        rs.getObject(2, UUID.class),
        rs.getString(3),
        rs.getString(4),
        rs.getString(5),
        rs.getString(6),
        rs.getString(7),
        rs.getInt(8),
        rs.getInt(9),
        instant(rs.getTimestamp(10)),
        instant(rs.getTimestamp(11)),
        rs.getObject(12, UUID.class),
        rs.getString(13),
        rs.getInt(14),
        uuids(rs.getArray(15)));
  }

  private static List<UUID> uuids(@Nullable Array array) throws SQLException {
    List<UUID> out = new ArrayList<>();
    if (array != null && array.getArray() instanceof Object[] items) {
      for (Object item : items) {
        if (item instanceof UUID u) {
          out.add(u);
        } else if (item != null) {
          out.add(UUID.fromString(item.toString()));
        }
      }
    }
    return out;
  }

  private static Instant instant(Timestamp t) {
    return t.toInstant();
  }
}
