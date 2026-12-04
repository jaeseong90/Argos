/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.postgres.auth;

import java.sql.PreparedStatement;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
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
}
