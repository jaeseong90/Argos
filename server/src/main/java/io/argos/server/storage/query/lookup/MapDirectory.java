/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.query.lookup;

import io.argos.server.api.error.ApiException;
import io.argos.server.api.error.ErrorCode;
import java.sql.Array;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The instance endpoints the application map resolves outgoing call hosts with (14 §4.8 map,
 * F-U11): name ({@code host:port} once the agent knows its connector port, 12 §4.3) and host name
 * of every instance of the given applications that is not archived. Reads only, as the runtime
 * account; statements time out after 5 s and a failure is 503 {@code storage_unavailable}.
 */
@Component
public class MapDirectory {

  private static final Logger LOG = LoggerFactory.getLogger(MapDirectory.class);

  /** Most instances read for one map. */
  public static final int MAX_ENDPOINTS = 20_000;

  private static final String ENDPOINTS =
      "SELECT app_id, name, host FROM argos.instances WHERE app_id = ANY(?)"
          + " AND archived_at IS NULL ORDER BY id LIMIT "
          + MAX_ENDPOINTS;

  /**
   * An instance as the host resolution sees it.
   *
   * @param appId its application
   * @param name stored name ({@code host:port}, {@code host:pid} or the configured name)
   * @param host host name reported in the Hello, or null
   */
  public record Endpoint(int appId, String name, String host) {}

  private final JdbcTemplate jdbc;

  public MapDirectory(DataSource dataSource) {
    JdbcTemplate t = new JdbcTemplate(dataSource);
    t.setQueryTimeout(5);
    this.jdbc = t;
  }

  /** The instances (not archived) of {@code appIds}, at most {@value #MAX_ENDPOINTS}. */
  public List<Endpoint> endpoints(Collection<Integer> appIds) {
    List<Integer> ids = new ArrayList<>(new LinkedHashSet<>(appIds));
    ids.removeIf(id -> id == null);
    List<Endpoint> out = new ArrayList<>();
    if (ids.isEmpty()) {
      return out;
    }
    try {
      jdbc.query(
          ENDPOINTS,
          ps -> {
            Array array = ps.getConnection().createArrayOf("integer", ids.toArray());
            ps.setArray(1, array);
          },
          rs -> {
            out.add(new Endpoint(rs.getInt(1), rs.getString(2), rs.getString(3)));
          });
    } catch (DataAccessException e) {
      LOG.warn("Cannot read instances from PostgreSQL: {}", e.getClass().getName());
      throw new ApiException(ErrorCode.STORAGE_UNAVAILABLE);
    }
    return out;
  }
}
