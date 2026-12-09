/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

import io.argos.server.integrations.spi.SqlSession;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * What an Oracle database offers the monitoring account (docs/21 section 5.2), read after each new
 * connection and every hour by the items' {@code check} and kept per target ({@link OracleShared}).
 * Only the views of the allow list are looked at ({@link OracleViews}); a view the account may not
 * read is recorded, and the items turn it into capabilities with the grant that fixes it.
 *
 * @param at when it was read
 * @param major the major release (11, 12, 18, 19, 21, 23)
 * @param minor the second number of the version (11.2: 2; 19c and later: the release update)
 * @param version the version as the database prints it
 * @param instanceName the instance
 * @param dbName the database name
 * @param role {@code PRIMARY}, {@code PHYSICAL STANDBY} ...
 * @param openMode {@code READ WRITE}, {@code READ ONLY WITH APPLY} ...
 * @param rds an Amazon RDS for Oracle instance (the {@code RDSADMIN} user exists)
 * @param user the monitoring account
 * @param cdb a container database (12c and later)
 * @param containerName the container of the session ({@code CDB$ROOT} or a PDB), or null
 * @param containers container ids to names the session sees (12c and later)
 * @param readable the allowed views the account may read ({@code V$SQLSTATS}, {@code DBA_INDEXES})
 * @param readableKnown whether {@link #readable} could be read at all (else assumed all)
 * @param parameterDefaults {@code V$PARAMETER.DEFAULT_VALUE} exists (12.2 and later)
 * @param containerColumns {@code CON_ID} exists in {@code V$SQLSTATS} and {@code V$SESSION}
 * @param timedStatistics {@code TIMED_STATISTICS} is on
 * @param blockSize {@code DB_BLOCK_SIZE}
 * @param packAccess {@code CONTROL_MANAGEMENT_PACK_ACCESS} (shown only; Argos uses no pack)
 * @param broad roles and privileges of the account beyond what the collectors need
 */
public record OracleProbe(
    Instant at,
    int major,
    int minor,
    String version,
    @Nullable String instanceName,
    @Nullable String dbName,
    @Nullable String role,
    @Nullable String openMode,
    boolean rds,
    @Nullable String user,
    boolean cdb,
    @Nullable String containerName,
    Map<Integer, String> containers,
    Set<String> readable,
    boolean readableKnown,
    boolean parameterDefaults,
    boolean containerColumns,
    boolean timedStatistics,
    long blockSize,
    @Nullable String packAccess,
    List<String> broad) {

  private static final Pattern DOTTED = Pattern.compile("(\\d+)\\.(\\d+)");

  /** Copies. */
  public OracleProbe {
    containers = Map.copyOf(containers);
    readable = Set.copyOf(readable);
    broad = List.copyOf(broad);
  }

  /**
   * Reads the probe (fails when the account cannot read {@code V$INSTANCE} and {@code V$DATABASE}).
   */
  public static OracleProbe read(SqlSession sql, Instant now) throws SQLException {
    List<Object[]> rows =
        sql.query(
            OracleSql.PROBE,
            1,
            r ->
                new Object[] {
                  r.getString(1),
                  r.getString(2),
                  r.getString(5),
                  r.getString(6),
                  r.getString(7),
                  r.getLong(9),
                  r.getString(10)
                });
    if (rows.isEmpty()) {
      throw new SQLException("the probe returned no row");
    }
    Object[] p = rows.get(0);
    String version = p[0] == null ? "" : (String) p[0];
    int major = number(version, 1);
    int minor = number(version, 2);
    if (major >= 18) {
      try {
        List<String> full = sql.query(OracleSql.VERSION_FULL, 1, r -> r.getString(1));
        if (!full.isEmpty() && full.get(0) != null) {
          version = full.get(0);
          minor = number(version, 2);
        }
      } catch (SQLException e) {
        // VERSION_FULL is an 18c column; the release number is enough.
      }
    }
    boolean cdb = false;
    String containerName = null;
    Map<Integer, String> containers = new HashMap<>();
    if (major >= 12) {
      List<String[]> c =
          sql.query(
              OracleSql.CONTAINER,
              1,
              r -> new String[] {r.getString(1), r.getString(2), r.getString(3)});
      if (!c.isEmpty()) {
        cdb = "YES".equalsIgnoreCase(c.get(0)[0]);
        containerName = c.get(0)[1];
      }
    }
    Set<String> readable = new HashSet<>();
    for (String v : sql.query(OracleSql.READABLE_VIEWS, 100, r -> r.getString(1))) {
      if (v != null) {
        readable.add(v.startsWith("V_$") ? "V$" + v.substring(3) : v);
      }
    }
    boolean known = readable.contains("V$INSTANCE");
    if (!known) {
      readable.addAll(OracleViews.PERFORMANCE_VIEWS.keySet());
      readable.addAll(OracleViews.DICTIONARY_VIEWS.keySet());
    }
    if (cdb && readable.contains("V$CONTAINERS")) {
      for (Object[] c :
          sql.query(OracleSql.CONTAINERS, 1_000, r -> new Object[] {r.getInt(1), r.getString(2)})) {
        if (c[1] != null) {
          containers.put((Integer) c[0], (String) c[1]);
        }
      }
    }
    boolean defaults = false;
    boolean containerColumns = false;
    for (String[] c :
        sql.query(OracleSql.COLUMNS, 20, r -> new String[] {r.getString(1), r.getString(2)})) {
      if ("V_$PARAMETER".equals(c[0])) {
        defaults = true;
      } else if ("V_$SQLSTATS".equals(c[0])) {
        containerColumns = true;
      }
    }
    if (!known) {
      // ALL_TAB_COLUMNS lists the columns of views the account was granted; without the list,
      // decide by the release.
      defaults = major > 12 || (major == 12 && minor >= 2);
      containerColumns = major >= 12;
    }
    Map<String, String> parameters = new HashMap<>();
    if (readable.contains("V$PARAMETER")) {
      for (String[] r :
          sql.query(
              OracleSql.PROBE_PARAMETERS, 20, x -> new String[] {x.getString(1), x.getString(2)})) {
        if (r[0] != null && r[1] != null) {
          parameters.put(r[0], r[1]);
        }
      }
    }
    List<String> broad = new ArrayList<>();
    broad.addAll(sql.query(OracleSql.BROAD_ROLES, 20, r -> r.getString(1)));
    broad.addAll(sql.query(OracleSql.BROAD_PRIVILEGES, 20, r -> r.getString(1)));
    broad.removeIf(b -> b == null);
    long blockSize = 8192;
    try {
      blockSize = Long.parseLong(parameters.getOrDefault("db_block_size", "8192").strip());
    } catch (NumberFormatException e) {
      blockSize = 8192;
    }
    String timed = parameters.get("timed_statistics");
    return new OracleProbe(
        now,
        major,
        minor,
        version,
        (String) p[1],
        (String) p[2],
        (String) p[3],
        (String) p[4],
        ((Long) p[5]) > 0,
        (String) p[6],
        cdb,
        containerName,
        containers,
        readable,
        known,
        defaults,
        containerColumns,
        timed == null || !"FALSE".equalsIgnoreCase(timed.strip()),
        blockSize,
        parameters.get("control_management_pack_access"),
        broad);
  }

  /** A number of a dotted version ({@code position} 1 or 2), 0 when missing. */
  static int number(@Nullable String version, int position) {
    if (version == null) {
      return 0;
    }
    Matcher m = DOTTED.matcher(version);
    return m.find() ? Integer.parseInt(m.group(position)) : 0;
  }

  /** The views of {@code needed} the account may not read, in order. */
  public List<String> missing(Collection<String> needed) {
    List<String> out = new ArrayList<>();
    for (String v : needed) {
      if (!readable.contains(v.toUpperCase(Locale.ROOT))) {
        out.add(v);
      }
    }
    return out;
  }

  /** Whether the account may read a view. */
  public boolean canRead(String view) {
    return readable.contains(view);
  }

  /** The name of a container id, or null (a non-CDB, the root, or unknown). */
  public @Nullable String container(@Nullable Integer conId) {
    if (conId == null || conId == 0) {
      return null;
    }
    String name = containers.get(conId);
    return name != null || conId != 1 ? name : "CDB$ROOT";
  }

  /** The 12c statements (container id) apply. */
  public boolean twelve() {
    return major >= 12;
  }

  /** The release as a DBA names it ({@code 11.2}, {@code 19c}, {@code 23ai}). */
  public String release() {
    if (major >= 23) {
      return major + "ai";
    }
    if (major >= 12) {
      return major + "c";
    }
    return major + "." + minor;
  }
}
