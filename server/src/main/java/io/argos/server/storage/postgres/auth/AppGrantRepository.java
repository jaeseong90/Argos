/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.auth;

import java.sql.PreparedStatement;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * What the per-application permission needs to know about applications (ADR-0010 C-276, V019): the
 * group of every application that has one (a group grant covers them, now and later) and which of
 * the ids an administrator grants exist. The grants themselves are read with the user ({@link
 * UserRepository#APP_ACCESS_COLUMNS}) and written by {@link UserRepository#replaceAppAccess}.
 */
@Repository
public class AppGrantRepository {

  /** Most applications the group map holds (far above any installation; bounded on purpose). */
  public static final int MAX_GROUPED_APPS = 100_000;

  private final JdbcTemplate jdbc;

  public AppGrantRepository(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(UserRepository.QUERY_TIMEOUT_SECONDS);
    this.jdbc = t;
  }

  /**
   * The group of every application that has one, deleted applications included (their data stays
   * until the retention ends).
   */
  public Map<Integer, String> appGroups() {
    Map<Integer, String> out = new HashMap<>();
    jdbc.query(
        "SELECT id, app_group FROM argos.apps WHERE app_group IS NOT NULL ORDER BY id LIMIT "
            + MAX_GROUPED_APPS,
        rs -> {
          out.put(rs.getInt(1), rs.getString(2));
        });
    return out;
  }

  /** The ids of {@code ids} that are applications that are not deleted. */
  public Set<Integer> existingApps(Collection<Integer> ids) {
    Set<Integer> out = new TreeSet<>();
    if (ids.isEmpty()) {
      return out;
    }
    jdbc.query(
        "SELECT id FROM argos.apps WHERE id = ANY (?) AND deleted_at IS NULL",
        (PreparedStatement ps) ->
            ps.setArray(1, ps.getConnection().createArrayOf("integer", ids.toArray())),
        rs -> {
          out.add(rs.getInt(1));
        });
    return out;
  }

  /**
   * Whether the user {@code userId} may see the application {@code appId} by the current database
   * state (ADR-0010 C-276, C-284 (2)): an enabled user that is not deleted, and an administrator,
   * an {@code all} scope, or a {@code listed} scope whose personal grants or whose teams' services
   * name the application or its group (groups resolved now). One statement, no cache.
   */
  public boolean userCanSeeApp(UUID userId, int appId) {
    Boolean visible =
        jdbc.query(
            "SELECT u.role = 'ADMIN' OR u.app_scope = 'all'"
                + " OR EXISTS (SELECT 1 FROM argos.user_app_grants g WHERE g.user_id = u.id"
                + " AND ((g.kind = 'app' AND g.app_id = ?)"
                + " OR (g.kind = 'group' AND g.app_group = (SELECT a.app_group FROM argos.apps a"
                + " WHERE a.id = ?))))"
                + " OR EXISTS (SELECT 1 FROM argos.team_members m"
                + " JOIN argos.team_apps t ON t.team_id = m.team_id WHERE m.user_id = u.id"
                + " AND ((t.kind = 'app' AND t.app_id = ?)"
                + " OR (t.kind = 'group' AND t.app_group = (SELECT a.app_group FROM argos.apps a"
                + " WHERE a.id = ?))))"
                + " FROM argos.users u WHERE u.id = ? AND u.enabled AND u.deleted_at IS NULL",
            rs -> rs.next() && rs.getBoolean(1),
            appId,
            appId,
            appId,
            appId,
            userId);
    return Boolean.TRUE.equals(visible);
  }
}
