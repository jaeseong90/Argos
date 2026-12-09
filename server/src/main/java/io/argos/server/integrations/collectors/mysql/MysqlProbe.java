/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.mysql;

import io.argos.server.integrations.spi.FixedSql;
import io.argos.server.integrations.spi.RowReader;
import io.argos.server.integrations.spi.SqlSession;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jspecify.annotations.Nullable;

/**
 * What a MySQL target offers the collectors (docs/21 section 5.2), read in one pass after each new
 * connection and every hour (the items' {@code check}) and cached per target by {@link
 * MysqlTargets}: version and flavor, the Performance Schema and its consumers, the privileges that
 * fail silently otherwise (PROCESS: other sessions' transactions and locks; REPLICATION CLIENT),
 * the digest table's limits, the EXPLAIN procedures and whether table metadata is visible.
 *
 * <p>Every probe is a fixed statement; a refused one ({@code 1142} table access, {@code 1227}
 * privilege, {@code 1044} database access, {@code 1370} routine access) or a missing object makes
 * its answer false, never an error. A broken connection ({@code 08xxx}) is thrown.
 *
 * @param at when it was read
 * @param version the server's version
 * @param account the monitoring account as {@code CURRENT_USER()} gives it ({@code argos@%}), or
 *     null
 * @param aws the server is Amazon RDS or Aurora ({@code @@basedir} under {@code /rdsdbbin}, or an
 *     {@code aurora_version}): fixes go to the parameter group, not my.cnf
 * @param performanceSchema {@code @@performance_schema} is on
 * @param performanceSchemaReadable the account may read {@code performance_schema}
 * @param consumers the enabled {@code setup_consumers}
 * @param instruments the enabled instruments among {@link #INSTRUMENT_NAMES}
 * @param process the account has PROCESS ({@code INNODB_TRX} answered)
 * @param replicationClient the account may read the replica status (REPLICATION CLIENT)
 * @param replica the server is a replica (the status had rows)
 * @param maxDigestLength {@code performance_schema_max_digest_length} (bytes of a digest), 0 when
 *     not known
 * @param maxSqlTextLength {@code performance_schema_max_sql_text_length} (1024 on 5.6, where the
 *     variable does not exist)
 * @param digestsSize {@code performance_schema_digests_size} (rows of the digest table; -1 is
 *     autosized), 0 when not known
 * @param digestColumns the columns of {@code events_statements_summary_by_digest} (upper case)
 * @param explainSchemas the schemas whose {@code explain_statement} procedure the account may run,
 *     besides {@code argos}
 * @param explainRouter the account may run {@code argos.explain_statement}
 * @param metadataVisible table metadata of user schemas is visible in {@code information_schema}
 * @param userIndexUsage the Performance Schema has index usage rows of user schemas
 */
public record MysqlProbe(
    Instant at,
    MysqlVersion version,
    @Nullable String account,
    boolean aws,
    boolean performanceSchema,
    boolean performanceSchemaReadable,
    Set<String> consumers,
    Set<String> instruments,
    boolean process,
    boolean replicationClient,
    boolean replica,
    long maxDigestLength,
    long maxSqlTextLength,
    long digestsSize,
    Set<String> digestColumns,
    Set<String> explainSchemas,
    boolean explainRouter,
    boolean metadataVisible,
    boolean userIndexUsage) {

  /** The consumer of the digest table. */
  public static final String STATEMENTS_DIGEST = "statements_digest";

  /** The consumer of the running statements (and the activity texts). */
  public static final String STATEMENTS_CURRENT = "events_statements_current";

  /** The consumer of the recent statements per thread (sample texts on 5.6 and 5.7). */
  public static final String STATEMENTS_HISTORY = "events_statements_history";

  /** The consumer of the current waits (wait groups of the activity). */
  public static final String WAITS_CURRENT = "events_waits_current";

  /** The consumer every other one depends on. */
  public static final String GLOBAL_INSTRUMENTATION = "global_instrumentation";

  /** The consumer of per-thread instrumentation (current and history tables). */
  public static final String THREAD_INSTRUMENTATION = "thread_instrumentation";

  /** The metadata lock instrument (off by default on 5.7, on from 8.0). */
  public static final String MDL_INSTRUMENT = "wait/lock/metadata/sql/mdl";

  /** The table I/O instrument (index usage counts). */
  public static final String TABLE_IO_INSTRUMENT = "wait/io/table/sql/handler";

  /** The instruments the probe reads. */
  public static final List<String> INSTRUMENT_NAMES =
      List.of(MDL_INSTRUMENT, TABLE_IO_INSTRUMENT, "statement/sql/select");

  /** The schemas the server keeps for itself. */
  public static final List<String> SYSTEM_SCHEMAS =
      List.of("mysql", "performance_schema", "information_schema", "sys", "argos");

  private static final FixedSql VERSION =
      FixedSql.of("SELECT VERSION(), @@version_comment, CURRENT_USER()");

  private static final FixedSql VARIABLES =
      FixedSql.of(
          "SHOW GLOBAL VARIABLES WHERE Variable_name IN ('performance_schema',"
              + " 'performance_schema_max_digest_length', 'performance_schema_max_sql_text_length',"
              + " 'performance_schema_digests_size', 'aurora_version', 'basedir')");

  private static final FixedSql CONSUMERS =
      FixedSql.of("SELECT NAME, ENABLED FROM performance_schema.setup_consumers");

  private static final FixedSql INSTRUMENTS =
      FixedSql.of(
          "SELECT NAME, ENABLED FROM performance_schema.setup_instruments WHERE NAME IN"
              + " ('wait/lock/metadata/sql/mdl', 'wait/io/table/sql/handler',"
              + " 'statement/sql/select')");

  private static final FixedSql PROCESS =
      FixedSql.of("SELECT COUNT(*) FROM information_schema.INNODB_TRX");

  static final FixedSql REPLICA_STATUS = FixedSql.of("SHOW REPLICA STATUS");

  static final FixedSql SLAVE_STATUS = FixedSql.of("SHOW SLAVE STATUS");

  private static final FixedSql DIGEST_COLUMNS =
      FixedSql.of(
          "SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA ="
              + " 'performance_schema' AND TABLE_NAME = 'events_statements_summary_by_digest'");

  private static final FixedSql EXPLAIN_ROUTINES =
      FixedSql.of(
          "SELECT ROUTINE_SCHEMA FROM information_schema.ROUTINES WHERE ROUTINE_NAME ="
              + " 'explain_statement' AND ROUTINE_TYPE = 'PROCEDURE'");

  // TABLE_SCHEMA and TABLE_NAME only: information_schema need not open the tables (5.6, 5.7).
  private static final FixedSql USER_TABLES =
      FixedSql.of(
          "SELECT 1 FROM information_schema.TABLES WHERE TABLE_SCHEMA NOT IN ('mysql',"
              + " 'performance_schema', 'information_schema', 'sys', 'argos') LIMIT 1");

  private static final FixedSql USER_INDEX_USAGE =
      FixedSql.of(
          "SELECT 1 FROM performance_schema.table_io_waits_summary_by_index_usage WHERE"
              + " OBJECT_SCHEMA NOT IN ('mysql', 'performance_schema', 'information_schema', 'sys',"
              + " 'argos') AND INDEX_NAME IS NOT NULL LIMIT 1");

  /** Checks and copies. */
  public MysqlProbe {
    consumers = Set.copyOf(consumers);
    instruments = Set.copyOf(instruments);
    digestColumns = Set.copyOf(digestColumns);
    explainSchemas = Set.copyOf(explainSchemas);
  }

  /** Reads the probe on a session. */
  public static MysqlProbe read(SqlSession sql, Instant now) throws SQLException {
    String[] v =
        optionalOne(
            sql, VERSION, r -> new String[] {r.getString(1), r.getString(2), r.getString(3)});
    Map<String, String> vars = new HashMap<>();
    for (String[] row :
        optional(sql, VARIABLES, 16, r -> new String[] {r.getString(1), r.getString(2)})) {
      if (row[0] != null) {
        vars.put(row[0].toLowerCase(Locale.ROOT), row[1]);
      }
    }
    MysqlVersion version =
        MysqlVersion.parse(
            v == null ? sql.productVersion() : v[0],
            v == null ? null : v[1],
            vars.get("aurora_version"));
    boolean psOn = on(vars.get("performance_schema"));
    Set<String> consumers = new TreeSet<>();
    boolean readable = true;
    try {
      for (String[] row :
          sql.query(CONSUMERS, 64, r -> new String[] {r.getString(1), r.getString(2)})) {
        if (row[0] != null && "YES".equalsIgnoreCase(row[1])) {
          consumers.add(row[0].toLowerCase(Locale.ROOT));
        }
      }
    } catch (SQLException e) {
      rethrowBroken(e);
      readable = false;
    }
    Set<String> instruments = new TreeSet<>();
    if (readable) {
      for (String[] row :
          optional(sql, INSTRUMENTS, 16, r -> new String[] {r.getString(1), r.getString(2)})) {
        if (row[0] != null && "YES".equalsIgnoreCase(row[1])) {
          instruments.add(row[0]);
        }
      }
    }
    boolean process = optionalOne(sql, PROCESS, r -> r.getLong(1)) != null;
    boolean replicationClient = true;
    boolean replica = false;
    try {
      replica =
          !sql.query(version.replicaStatus() ? REPLICA_STATUS : SLAVE_STATUS, 16, r -> 1).isEmpty();
    } catch (SQLException e) {
      rethrowBroken(e);
      replicationClient = false;
    }
    Set<String> digestColumns = new HashSet<>();
    if (readable) {
      for (String c : optional(sql, DIGEST_COLUMNS, 128, r -> r.getString(1))) {
        if (c != null) {
          digestColumns.add(c.toUpperCase(Locale.ROOT));
        }
      }
    }
    Set<String> explainSchemas = new TreeSet<>();
    boolean router = false;
    for (String schema : optional(sql, EXPLAIN_ROUTINES, 1_000, r -> r.getString(1))) {
      if (schema == null) {
        continue;
      }
      if (schema.equals("argos")) {
        router = true;
      } else {
        explainSchemas.add(schema);
      }
    }
    boolean metadataVisible = !optional(sql, USER_TABLES, 1, r -> 1).isEmpty();
    boolean userIndexUsage = readable && !optional(sql, USER_INDEX_USAGE, 1, r -> 1).isEmpty();
    long sqlTextLength = number(vars.get("performance_schema_max_sql_text_length"), 0);
    if (sqlTextLength == 0 && !version.mariadb() && !version.atLeast(5, 7, 6)) {
      sqlTextLength = 1024; // fixed on 5.6
    }
    return new MysqlProbe(
        now,
        version,
        v == null ? null : v[2],
        version.isAurora() || String.valueOf(vars.get("basedir")).startsWith("/rdsdbbin"),
        psOn,
        readable,
        consumers,
        instruments,
        process,
        replicationClient,
        replica,
        number(vars.get("performance_schema_max_digest_length"), 0),
        sqlTextLength,
        number(vars.get("performance_schema_digests_size"), 0),
        digestColumns,
        explainSchemas,
        router,
        metadataVisible,
        userIndexUsage);
  }

  /** Whether a consumer is enabled, with the consumers it depends on. */
  public boolean consumer(String name) {
    if (!consumers.contains(GLOBAL_INSTRUMENTATION)) {
      return false;
    }
    if (name.startsWith("events_") && !consumers.contains(THREAD_INSTRUMENTATION)) {
      return false;
    }
    return consumers.contains(name);
  }

  /**
   * Whether table metadata is hidden from the account: {@code information_schema} shows no user
   * table while the Performance Schema has index usage rows of user schemas (no privilege on the
   * application schemas: {@code GRANT REFERENCES} shows their definitions without their data).
   */
  public boolean metadataHidden() {
    return !metadataVisible && userIndexUsage;
  }

  /**
   * Whether statement texts are kept shorter than 4096 bytes ({@code
   * performance_schema_max_sql_text_length}, default 1024): longer sample statements are cut and
   * get no plan.
   */
  public boolean textLengthShort() {
    return maxSqlTextLength > 0 && maxSqlTextLength < 4096;
  }

  /** Whether the Performance Schema can be read at all. */
  public boolean performanceSchemaUsable() {
    return performanceSchema && performanceSchemaReadable;
  }

  /** Whether the digest table has a column (upper case). */
  public boolean digestColumn(String column) {
    return digestColumns.contains(column);
  }

  /**
   * Whether the digest table carries a sample statement per digest ({@code QUERY_SAMPLE_TEXT},
   * MySQL 8.0.3+).
   */
  public boolean sampleTexts() {
    return digestColumn("QUERY_SAMPLE_TEXT");
  }

  /** Whether EXPLAIN can run through the installed procedures in a schema. */
  public boolean explainIn(@Nullable String schema) {
    return explainRouter && schema != null && explainSchemas.contains(schema);
  }

  /** Whether a statement text of the given length may be cut by the server. */
  public boolean sqlTextCut(int length) {
    return maxSqlTextLength > 0 && length >= maxSqlTextLength;
  }

  /** Whether the error is a refused privilege or a missing object (an answer, not a failure). */
  static boolean refusedOrMissing(SQLException e) {
    return switch (e.getErrorCode()) {
      // table, privilege, database, routine access; unknown table, column, function, variable
      case 1142, 1143, 1227, 1044, 1370, 1146, 1109, 1054, 1305, 1193 -> true;
      default -> false;
    };
  }

  /** Throws a connection failure on (the runner then reconnects). */
  static void rethrowBroken(SQLException e) throws SQLException {
    String state = e.getSQLState();
    if (state != null && state.startsWith("08")) {
      throw e;
    }
  }

  private static <T> List<T> optional(
      SqlSession sql, FixedSql statement, int maxRows, RowReader<T> reader) throws SQLException {
    try {
      return sql.query(statement, maxRows, reader);
    } catch (SQLException e) {
      rethrowBroken(e);
      return List.of();
    }
  }

  private static <T> @Nullable T optionalOne(
      SqlSession sql, FixedSql statement, RowReader<T> reader) throws SQLException {
    List<T> rows = optional(sql, statement, 1, reader);
    return rows.isEmpty() ? null : rows.get(0);
  }

  private static boolean on(@Nullable String value) {
    return value != null && ("ON".equalsIgnoreCase(value) || "1".equals(value));
  }

  private static long number(@Nullable String value, long fallback) {
    if (value == null) {
      return fallback;
    }
    try {
      return Long.parseLong(value.strip());
    } catch (NumberFormatException e) {
      return fallback;
    }
  }
}
