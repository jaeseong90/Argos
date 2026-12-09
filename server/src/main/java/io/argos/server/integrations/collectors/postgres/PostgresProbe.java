/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.postgres;

import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.SqlSession;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/**
 * What a PostgreSQL target offers the monitoring account (docs/21 section 5.2), read in one probe
 * of a few catalog queries after each new connection and every hour (the items' {@code check}), and
 * kept per target ({@link PostgresShared}). Every query works on 9.6 to 18 and as a non-superuser;
 * nothing here fails for a missing privilege or feature, it is recorded.
 *
 * @param at when it was read
 * @param versionNum {@code server_version_num} (90624, 170002 ...)
 * @param user the monitoring account
 * @param superuser whether it is a superuser
 * @param readAllStats superuser or member of {@code pg_read_all_stats} (10+): sees every session
 *     and statement
 * @param readAllSettings superuser or member of {@code pg_read_all_settings} (10+)
 * @param monitor member of {@code pg_monitor} (10+)
 * @param rds an AWS RDS or Aurora server (the {@code rds_superuser} role exists)
 * @param aurora an Aurora server ({@code aurora_version()} exists)
 * @param auroraStatus whether {@code aurora_replica_status()} may be called (Aurora only)
 * @param trackActivityQuerySize {@code track_activity_query_size} in bytes
 * @param database the database of the connection
 * @param inRecovery a standby
 * @param statements the {@code pg_stat_statements} extension of the connection's database
 * @param helpers the functions of the {@code argos} schema by name ({@code explain_statement}; 9.6:
 *     {@code pg_stat_activity}, {@code pg_stat_statements})
 */
public record PostgresProbe(
    Instant at,
    int versionNum,
    String user,
    boolean superuser,
    boolean readAllStats,
    boolean readAllSettings,
    boolean monitor,
    boolean rds,
    boolean aurora,
    boolean auroraStatus,
    int trackActivityQuerySize,
    String database,
    boolean inRecovery,
    Statements statements,
    Map<String, Helper> helpers) {

  /** Copies. */
  public PostgresProbe {
    helpers = Map.copyOf(helpers);
  }

  /** The size below which running statements are cut too short (docs/21 section 6). */
  public static final int RECOMMENDED_QUERY_SIZE = 4096;

  /** The EXPLAIN function's name in schema {@code argos}. */
  public static final String EXPLAIN = "explain_statement";

  /** The 9.6 session wrapper's name in schema {@code argos}. */
  public static final String ACTIVITY_96 = "pg_stat_activity";

  /** The 9.6 statement wrapper's name in schema {@code argos}. */
  public static final String STATEMENTS_96 = "pg_stat_statements";

  private static final FixedSql IDENTITY =
      FixedSql.of(
          "SELECT current_setting('server_version_num')::int, current_user::text, r.rolsuper,"
              + " COALESCE((SELECT bool_or(pg_has_role(r.oid, g.oid, 'USAGE')) FROM pg_roles g"
              + " WHERE g.rolname = 'pg_read_all_stats'), false),"
              + " COALESCE((SELECT bool_or(pg_has_role(r.oid, g.oid, 'USAGE')) FROM pg_roles g"
              + " WHERE g.rolname = 'pg_read_all_settings'), false),"
              + " COALESCE((SELECT bool_or(pg_has_role(r.oid, g.oid, 'USAGE')) FROM pg_roles g"
              + " WHERE g.rolname = 'pg_monitor'), false),"
              + " EXISTS (SELECT 1 FROM pg_roles g WHERE g.rolname = 'rds_superuser'),"
              + " to_regproc('pg_catalog.aurora_version') IS NOT NULL,"
              + " (SELECT s.setting FROM pg_settings s WHERE s.name = 'track_activity_query_size'),"
              + " current_database()::text, pg_is_in_recovery()"
              + " FROM pg_roles r WHERE r.rolname = current_user");

  // The function the account resolves by its search_path must be the extension's own: another
  // schema on the path could define an impostor that runs with the account's privileges.
  private static final FixedSql STATEMENTS =
      FixedSql.of(
          "SELECT e.extversion, n.nspname::text, f.oid IS NOT NULL,"
              + " EXISTS (SELECT 1 FROM pg_depend d WHERE d.classid = 'pg_proc'::regclass"
              + " AND d.objid = f.oid AND d.refclassid = 'pg_extension'::regclass"
              + " AND d.refobjid = e.oid AND d.deptype = 'e'),"
              + " array_to_string(f.proargnames, ','),"
              + " to_regclass('pg_stat_statements_info') IS NOT NULL"
              + " FROM pg_extension e JOIN pg_namespace n ON n.oid = e.extnamespace"
              + " LEFT JOIN pg_proc f ON f.oid = to_regprocedure('pg_stat_statements(boolean)')::oid"
              + " WHERE e.extname = 'pg_stat_statements'");

  private static final FixedSql HELPERS =
      FixedSql.of(
          "SELECT p.proname::text, p.prosecdef, o.rolsuper, array_to_string(p.proconfig, ','),"
              + " has_function_privilege(p.oid, 'EXECUTE')"
              + " AND has_schema_privilege(p.pronamespace, 'USAGE'),"
              + " has_function_privilege('public', p.oid, 'EXECUTE'),"
              + " pg_get_function_identity_arguments(p.oid)"
              + " FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace"
              + " JOIN pg_roles o ON o.oid = p.proowner"
              + " WHERE n.nspname = 'argos'"
              + " AND p.proname IN ('explain_statement', 'pg_stat_activity', 'pg_stat_statements')");

  private static final FixedSql AURORA_STATUS =
      FixedSql.of("SELECT has_function_privilege('pg_catalog.aurora_replica_status()', 'EXECUTE')");

  private static final FixedSql CALL_STATEMENTS =
      FixedSql.of("SELECT count(*) FROM pg_stat_statements(false)");

  private static final FixedSql CALL_STATEMENTS_96 =
      FixedSql.of("SELECT count(*) FROM argos.pg_stat_statements(false)");

  /** Whether the server is 9.6 (no {@code pg_monitor}, older function names). */
  public boolean v96() {
    return versionNum < 100_000;
  }

  /** The major version (9.6 is 9). */
  public int major() {
    return versionNum / 10_000;
  }

  /** The major version as people write it ({@code 9.6}, {@code 17}). */
  public String majorText() {
    return v96() ? "9." + (versionNum / 100 % 100) : Integer.toString(major());
  }

  /**
   * A usable 9.6 wrapper ({@code argos.pg_stat_activity()} or {@code argos.pg_stat_statements}).
   */
  public boolean wrapper(String name) {
    Helper h = helpers.get(name);
    return v96() && h != null && h.executable() && h.securityDefiner();
  }

  /**
   * Whether the account sees every session (9.6: through a wrapper owned by a superuser, or on AWS
   * by the master user).
   */
  public boolean seesAllSessions() {
    return readAllStats || (wrapper(ACTIVITY_96) && privilegedOwner(ACTIVITY_96));
  }

  /** Whether the account sees every statement row (9.6: through the wrapper). */
  public boolean seesAllStatements() {
    return readAllStats || (wrapper(STATEMENTS_96) && privilegedOwner(STATEMENTS_96));
  }

  private boolean privilegedOwner(String name) {
    Helper h = helpers.get(name);
    return h != null && (h.ownerSuper() || rds);
  }

  /** The EXPLAIN function, or null. */
  public @Nullable Helper explain() {
    return helpers.get(EXPLAIN);
  }

  /** Reads the probe. */
  public static PostgresProbe read(SqlSession sql, Instant now) throws SQLException {
    List<Object[]> id =
        sql.query(
            IDENTITY,
            1,
            r ->
                new Object[] {
                  r.getInt(1),
                  r.getString(2),
                  r.getBoolean(3),
                  r.getBoolean(4),
                  r.getBoolean(5),
                  r.getBoolean(6),
                  r.getBoolean(7),
                  r.getBoolean(8),
                  r.getString(9),
                  r.getString(10),
                  r.getBoolean(11)
                });
    if (id.isEmpty()) {
      throw new SQLException("the monitoring account is not in pg_roles", "42704");
    }
    Object[] i = id.get(0);
    int versionNum = (Integer) i[0];
    boolean superuser = (Boolean) i[2];
    boolean aurora = (Boolean) i[7];

    Map<String, Helper> helpers = new HashMap<>();
    for (Helper h :
        sql.query(
            HELPERS,
            20,
            r ->
                new Helper(
                    r.getString(1),
                    r.getBoolean(2),
                    r.getBoolean(3),
                    r.getString(4),
                    r.getBoolean(5),
                    r.getBoolean(6),
                    r.getString(7)))) {
      // overloads: keep the signature the collectors call
      boolean wanted =
          switch (h.name()) {
            case EXPLAIN -> "query_text text".equals(h.arguments());
            case ACTIVITY_96 -> h.arguments().isEmpty();
            case STATEMENTS_96 -> "showtext boolean".equals(h.arguments());
            default -> false;
          };
      if (wanted) {
        helpers.put(h.name(), h);
      }
    }

    boolean auroraStatus = false;
    if (aurora) {
      try {
        auroraStatus =
            Boolean.TRUE.equals(
                first(sql.query(AURORA_STATUS, 1, r -> r.getBoolean(1)), Boolean.FALSE));
      } catch (SQLException e) {
        if (broken(e)) {
          throw e;
        }
      }
    }

    Statements statements = readStatements(sql, versionNum, helpers);
    return new PostgresProbe(
        now,
        versionNum,
        (String) i[1],
        superuser,
        superuser || (Boolean) i[3],
        superuser || (Boolean) i[4],
        (Boolean) i[5],
        (Boolean) i[6],
        aurora,
        auroraStatus,
        parseInt((String) i[8], 1024),
        (String) i[9],
        (Boolean) i[10],
        statements,
        helpers);
  }

  private static Statements readStatements(
      SqlSession sql, int versionNum, Map<String, Helper> helpers) throws SQLException {
    List<Object[]> rows =
        sql.query(
            STATEMENTS,
            1,
            r ->
                new Object[] {
                  r.getString(1),
                  r.getString(2),
                  r.getBoolean(3),
                  r.getBoolean(4),
                  r.getString(5),
                  r.getBoolean(6)
                });
    if (rows.isEmpty()) {
      return Statements.missing();
    }
    Object[] s = rows.get(0);
    String version = (String) s[0];
    String schema = (String) s[1];
    boolean resolvable = (Boolean) s[2];
    boolean trusted = (Boolean) s[3];
    String args = (String) s[4];
    boolean info = (Boolean) s[5];
    boolean wrapper96 = false;
    if (versionNum < 100_000) {
      Helper w = helpers.get(STATEMENTS_96);
      wrapper96 = w != null && w.executable() && w.securityDefiner();
    }
    Set<String> columns = new HashSet<>();
    if (args != null) {
      for (String c : args.toLowerCase(Locale.ROOT).split(",", -1)) {
        if (!c.isBlank()) {
          columns.add(c.strip());
        }
      }
    }
    Call call = Call.NOT_TRIED;
    long count = -1;
    if (wrapper96 || (resolvable && trusted)) {
      try {
        Long n =
            first(
                sql.query(wrapper96 ? CALL_STATEMENTS_96 : CALL_STATEMENTS, 1, r -> r.getLong(1)),
                null);
        count = n == null ? -1 : n;
        call = Call.OK;
      } catch (SQLException e) {
        if (broken(e)) {
          throw e;
        }
        String state = e.getSQLState() == null ? "" : e.getSQLState();
        call =
            switch (state) {
              case "55000" -> Call.NOT_LOADED;
              case "42501" -> Call.DENIED;
              default -> Call.FAILED;
            };
      }
    }
    return new Statements(
        true, version, schema, resolvable, trusted, columns, info, wrapper96, call, count);
  }

  /** Whether an error means the connection is gone (the runner reconnects). */
  static boolean broken(SQLException e) {
    String state = e.getSQLState();
    return state != null
        && (state.startsWith("08")
            || "57P01".equals(state)
            || "57P02".equals(state)
            || "57P03".equals(state));
  }

  private static <T> @Nullable T first(List<T> rows, @Nullable T fallback) {
    return rows.isEmpty() ? fallback : rows.get(0);
  }

  private static int parseInt(@Nullable String s, int fallback) {
    if (s == null) {
      return fallback;
    }
    try {
      return Integer.parseInt(s.strip());
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  /** How calling {@code pg_stat_statements(false)} went. */
  public enum Call {
    /** Not tried (the extension is missing or its function untrusted). */
    NOT_TRIED,
    /** It answered. */
    OK,
    /** {@code pg_stat_statements} is not in {@code shared_preload_libraries} (55000). */
    NOT_LOADED,
    /** No EXECUTE (42501). */
    DENIED,
    /** Another error. */
    FAILED
  }

  /**
   * The {@code pg_stat_statements} extension in the connection's database.
   *
   * @param installed whether the extension exists there
   * @param version its version ({@code 1.4} ... {@code 1.12}), or null
   * @param schema its schema, or null
   * @param resolvable whether {@code pg_stat_statements(boolean)} resolves on the search path
   * @param trusted whether what resolves is the extension's own function
   * @param columns the function's output columns
   * @param info whether {@code pg_stat_statements_info} exists (1.9+, PostgreSQL 14+)
   * @param wrapper96 9.6: the statements are read through {@code argos.pg_stat_statements}
   * @param call how calling it went
   * @param count rows it holds (all users), or -1
   */
  public record Statements(
      boolean installed,
      @Nullable String version,
      @Nullable String schema,
      boolean resolvable,
      boolean trusted,
      Set<String> columns,
      boolean info,
      boolean wrapper96,
      Call call,
      long count) {

    /** Copies. */
    public Statements {
      columns = Set.copyOf(columns);
    }

    static Statements missing() {
      return new Statements(
          false, null, null, false, false, Set.of(), false, false, Call.NOT_TRIED, -1);
    }

    /** Whether statements can be read. */
    public boolean usable() {
      return call == Call.OK;
    }

    /** The column layout of the installed API version. */
    public PostgresStatementsSql.Layout layout() {
      if (wrapper96 || !columns.contains("total_exec_time")) {
        return PostgresStatementsSql.Layout.V1_4;
      }
      if (columns.contains("stats_since") && columns.contains("shared_blk_read_time")) {
        return PostgresStatementsSql.Layout.V1_11;
      }
      if (columns.contains("toplevel")) {
        return PostgresStatementsSql.Layout.V1_9;
      }
      return PostgresStatementsSql.Layout.V1_8;
    }
  }

  /**
   * A function of the {@code argos} schema.
   *
   * @param name its name
   * @param securityDefiner whether it runs as its owner
   * @param ownerSuper whether its owner is a superuser
   * @param config its {@code SET} clauses ({@code search_path=...}), or null
   * @param executable whether the account may call it (EXECUTE and schema USAGE)
   * @param publicExecute whether everyone may call it
   * @param arguments its identity arguments ({@code statement text})
   */
  public record Helper(
      String name,
      boolean securityDefiner,
      boolean ownerSuper,
      @Nullable String config,
      boolean executable,
      boolean publicExecute,
      String arguments) {

    /** Whether its search_path is fixed by a SET clause. */
    public boolean fixedSearchPath() {
      return config != null && config.toLowerCase(Locale.ROOT).contains("search_path=");
    }
  }
}
