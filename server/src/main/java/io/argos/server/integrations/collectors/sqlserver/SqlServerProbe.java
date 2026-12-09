/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

import io.argos.server.integrations.spi.SqlSession;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * What a SQL Server target offers the monitoring login (docs/21 section 5.2), read after each new
 * connection and every hour by the items' {@code check} and kept per target ({@link
 * SqlServerShared}). Nothing here fails for a missing permission: it is recorded, and the items
 * turn it into capabilities with the statement that fixes it.
 *
 * <p>SQL Server shows a login without {@code VIEW SERVER STATE} (2022 and later: {@code VIEW SERVER
 * PERFORMANCE STATE}) only its own session and no statement statistics, without an error (docs/21
 * section 5.2): {@link #serverState} is the explicit check.
 *
 * @param at when it was read
 * @param major the major version (11 = 2012, 12 = 2014, 13 = 2016, 14 = 2017, 15 = 2019, 16 = 2022,
 *     17 = 2025)
 * @param version the product version as the server prints it
 * @param engineEdition {@code SERVERPROPERTY('EngineEdition')} (2 standard, 3 enterprise, 4
 *     express, 5 Azure SQL Database, 8 managed instance)
 * @param edition the edition text
 * @param hadr Always On availability groups are enabled
 * @param database the database of the connection
 * @param login the monitoring login
 * @param grantColumn {@code sys.dm_exec_query_stats.total_grant_kb} exists
 * @param spillsColumn {@code sys.dm_exec_query_stats.total_spills} exists
 * @param lagColumn {@code sys.dm_hadr_database_replica_states.secondary_lag_seconds} exists
 * @param msdbBackups the login may read {@code msdb.dbo.backupset}
 * @param sysadmin the login is a sysadmin (works, but more than needed)
 * @param rds an Amazon RDS for SQL Server instance (its RDS administration database exists)
 * @param serverState the login sees server state (VIEW SERVER STATE, VIEW SERVER PERFORMANCE STATE
 *     or CONTROL SERVER)
 * @param anyDefinition the login sees metadata of every database (VIEW ANY DEFINITION or CONTROL
 *     SERVER)
 * @param connectAnyDatabase the login may connect to every database (2014 and later)
 * @param deadlockSource where deadlock reports can be read, or {@link DeadlockSource#NONE}
 */
public record SqlServerProbe(
    Instant at,
    int major,
    String version,
    int engineEdition,
    @Nullable String edition,
    boolean hadr,
    @Nullable String database,
    @Nullable String login,
    boolean grantColumn,
    boolean spillsColumn,
    boolean lagColumn,
    boolean msdbBackups,
    boolean sysadmin,
    boolean rds,
    boolean serverState,
    boolean anyDefinition,
    boolean connectAnyDatabase,
    DeadlockSource deadlockSource) {

  /** Where the deadlock reports come from, best first. */
  public enum DeadlockSource {
    /** The ring buffer of Argos's own {@code argos_deadlocks} session (setup SQL, optional). */
    ARGOS_RING_BUFFER("argos_deadlocks"),
    /** The ring buffer of the built-in {@code system_health} session. */
    SYSTEM_HEALTH_RING_BUFFER("system_health"),
    /** The event files of {@code system_health} (reads every file each run). */
    SYSTEM_HEALTH_FILE("system_health"),
    /** None: no session with a target, or no server state permission. */
    NONE("");

    private final String session;

    DeadlockSource(String session) {
      this.session = session;
    }

    /** The extended event session's name. */
    public String session() {
      return session;
    }
  }

  private static final Pattern DOTTED = Pattern.compile("(\\d+)\\.(\\d+)");

  /** SQL Server 2016 (13). */
  public static final int V2016 = 13;

  /** SQL Server 2022 (16): the split server state permissions. */
  public static final int V2022 = 16;

  /** Reads the probe. */
  public static SqlServerProbe read(SqlSession sql, Instant now) throws SQLException {
    List<Object[]> rows =
        sql.query(
            SqlServerSql.PROBE,
            1,
            r ->
                new Object[] {
                  r.getString(1),
                  r.getInt(2),
                  r.getString(3),
                  r.getInt(4),
                  r.getString(5),
                  r.getString(6),
                  r.getInt(7),
                  r.getInt(8),
                  r.getInt(9),
                  r.getInt(10),
                  r.getInt(11),
                  r.getInt(12)
                });
    if (rows.isEmpty()) {
      throw new SQLException("the probe returned no row");
    }
    Object[] p = rows.get(0);
    String version = p[0] == null ? "" : (String) p[0];
    Set<String> permissions = new HashSet<>();
    for (String name : sql.query(SqlServerSql.PERMISSIONS, 50, r -> r.getString(1))) {
      if (name != null) {
        permissions.add(name.strip().toUpperCase(Locale.ROOT));
      }
    }
    boolean control = permissions.contains("CONTROL SERVER");
    boolean serverState =
        control
            || permissions.contains("VIEW SERVER STATE")
            || permissions.contains("VIEW SERVER PERFORMANCE STATE");
    DeadlockSource source = DeadlockSource.NONE;
    if (serverState) {
      source = deadlockSource(sql);
    }
    return new SqlServerProbe(
        now,
        major(version),
        version,
        (Integer) p[1],
        (String) p[2],
        (Integer) p[3] == 1,
        (String) p[4],
        (String) p[5],
        (Integer) p[6] > 0,
        (Integer) p[7] > 0,
        (Integer) p[8] > 0,
        (Integer) p[9] == 1,
        (Integer) p[10] == 1,
        (Integer) p[11] > 0,
        serverState,
        control || permissions.contains("VIEW ANY DEFINITION"),
        control || permissions.contains("CONNECT ANY DATABASE"),
        source);
  }

  private static DeadlockSource deadlockSource(SqlSession sql) {
    Set<String> found = new HashSet<>();
    try {
      for (String[] r :
          sql.query(
              SqlServerSql.XE_SESSIONS,
              20,
              row -> new String[] {row.getString(1), row.getString(2)})) {
        found.add(r[0] + "/" + r[1]);
      }
    } catch (SQLException e) {
      return DeadlockSource.NONE;
    }
    if (found.contains("argos_deadlocks/ring_buffer")) {
      return DeadlockSource.ARGOS_RING_BUFFER;
    }
    if (found.contains("system_health/ring_buffer")) {
      return DeadlockSource.SYSTEM_HEALTH_RING_BUFFER;
    }
    if (found.contains("system_health/event_file")) {
      return DeadlockSource.SYSTEM_HEALTH_FILE;
    }
    return DeadlockSource.NONE;
  }

  /** The major version of a product version text ({@code 16.0.4135.4} is 16), 0 when unknown. */
  public static int major(@Nullable String version) {
    if (version == null) {
      return 0;
    }
    Matcher m = DOTTED.matcher(version);
    return m.find() ? Integer.parseInt(m.group(1)) : 0;
  }

  /** The release year of the major version ("2022"), or the major version itself. */
  public String release() {
    return switch (major) {
      case 11 -> "2012";
      case 12 -> "2014";
      case 13 -> "2016";
      case 14 -> "2017";
      case 15 -> "2019";
      case 16 -> "2022";
      case 17 -> "2025";
      default -> Integer.toString(major);
    };
  }

  /**
   * The statement that grants the server state permission to the login: {@code VIEW SERVER STATE}
   * before 2022, the narrower {@code VIEW SERVER PERFORMANCE STATE} from 2022 (statement
   * statistics, sessions, waits, extended events; the probe accepts either).
   */
  public String serverStateGrant() {
    String who = quoted(login);
    return major >= V2022
        ? "GRANT VIEW SERVER PERFORMANCE STATE TO " + who + ";"
        : "GRANT VIEW SERVER STATE TO " + who + ";";
  }

  /** The login as a bracket-quoted identifier (a placeholder when unknown). */
  static String quoted(@Nullable String name) {
    if (name == null || name.isBlank()) {
      return "[argos_monitor]";
    }
    return "[" + name.replace("]", "]]") + "]";
  }
}
