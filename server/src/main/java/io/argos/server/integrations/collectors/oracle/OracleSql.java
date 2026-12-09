/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.oracle;

import io.argos.server.integrations.spi.FixedSql;

/**
 * Every statement the Oracle collectors run (docs/21 sections 3.1, 3.3 and 5.4), in one place so a
 * reviewer sees the whole load Argos puts on a monitored database and so the view allow list
 * ({@link OracleViews}, C-298) is checked over all of them. All are reads of dynamic performance
 * views and dictionary views; none writes, none locks.
 *
 * <ul>
 *   <li>Oracle 11g to 23ai: no {@code FETCH FIRST} (row limits by {@code ROWNUM} over an ordered
 *       inline view), no {@code LATERAL}, the container id only in the 12c variants.
 *   <li>Times: a {@code DATE} of the database is read as its age in seconds ({@code (SYSDATE - x) *
 *       86400}); the collector subtracts it from its own clock, so the database's time zone and
 *       clock offset do not matter.
 *   <li>Texts are cut in the statement ({@code SUBSTR} of the CLOB to {@link #TEXT_LIMIT} + 1).
 * </ul>
 */
final class OracleSql {
  private OracleSql() {}

  /** The longest statement text read (one more character marks a cut text). */
  static final int TEXT_LIMIT = 16_384;

  /** The longest statement text read for a session sample. */
  static final int SESSION_TEXT_LIMIT = 4_096;

  /** Schemas of Oracle itself on 11g (12c and later: {@code ORACLE_MAINTAINED = 'Y'}). */
  private static final String SYSTEM_SCHEMAS =
      "('SYS', 'SYSTEM', 'OUTLN', 'DBSNMP', 'APPQOSSYS', 'WMSYS', 'EXFSYS', 'CTXSYS', 'XDB',"
          + " 'ANONYMOUS', 'ORDSYS', 'ORDDATA', 'ORDPLUGINS', 'SI_INFORMTN_SCHEMA', 'MDSYS',"
          + " 'OLAPSYS', 'MDDATA', 'SPATIAL_WFS_ADMIN_USR', 'SPATIAL_CSW_ADMIN_USR', 'SYSMAN',"
          + " 'MGMT_VIEW', 'FLOWS_FILES', 'APEX_PUBLIC_USER', 'APEX_030200', 'APEX_040000',"
          + " 'APEX_040200', 'OWBSYS', 'OWBSYS_AUDIT', 'ORACLE_OCM', 'DIP', 'XS$NULL', 'TSMSYS',"
          + " 'AUDSYS', 'GSMADMIN_INTERNAL', 'LBACSYS', 'DVSYS', 'OJVMSYS', 'RDSADMIN')";

  // ---------------------------------------------------------------- probe

  /** The version, instance and database, RDS, the session's user and SID. */
  static final FixedSql PROBE =
      FixedSql.of(
          "SELECT i.version, i.instance_name, i.status,"
              + " ROUND((SYSDATE - i.startup_time) * 86400), d.name, d.database_role,"
              + " d.open_mode, d.log_mode,"
              + " (SELECT COUNT(*) FROM all_users u WHERE u.username = 'RDSADMIN'),"
              + " SYS_CONTEXT('USERENV', 'SESSION_USER'), SYS_CONTEXT('USERENV', 'SID')"
              + " FROM v$instance i CROSS JOIN v$database d");

  /** The full version (18c and later: {@code VERSION} is the release only). */
  static final FixedSql VERSION_FULL = FixedSql.of("SELECT i.version_full FROM v$instance i");

  /** 12c and later: a container database, and the container of the session. */
  static final FixedSql CONTAINER =
      FixedSql.of(
          "SELECT d.cdb, SYS_CONTEXT('USERENV', 'CON_NAME'), SYS_CONTEXT('USERENV', 'CON_ID')"
              + " FROM v$database d");

  /** 12c and later: the containers the session sees (all of them from the root). */
  static final FixedSql CONTAINERS =
      FixedSql.of("SELECT c.con_id, c.name FROM v$containers c ORDER BY c.con_id");

  /** Which of the allowed views of SYS the account may read (granted or through a role). */
  static final FixedSql READABLE_VIEWS =
      FixedSql.of(
          "SELECT v.view_name FROM all_views v WHERE v.owner = 'SYS' AND v.view_name IN ("
              + quotedGrantNames()
              + ")");

  /** Columns that exist from a release on (checked, not assumed). */
  static final FixedSql COLUMNS =
      FixedSql.of(
          "SELECT c.table_name, c.column_name FROM all_tab_columns c WHERE c.owner = 'SYS' AND ("
              + "(c.table_name = 'V_$PARAMETER' AND c.column_name = 'DEFAULT_VALUE')"
              + " OR (c.table_name = 'V_$SQLSTATS' AND c.column_name = 'CON_ID')"
              + " OR (c.table_name = 'V_$SESSION' AND c.column_name = 'CON_ID'))");

  /** The parameters the collectors depend on. */
  static final FixedSql PROBE_PARAMETERS =
      FixedSql.of(
          "SELECT p.name, p.value FROM v$parameter p WHERE p.name IN ('timed_statistics',"
              + " 'statistics_level', 'db_block_size', 'cpu_count', 'sessions', 'processes',"
              + " 'control_management_pack_access')");

  /** Roles of the session that give more than the collectors need. */
  static final FixedSql BROAD_ROLES =
      FixedSql.of(
          "SELECT r.role FROM session_roles r WHERE r.role IN ('DBA', 'SELECT_CATALOG_ROLE',"
              + " 'EXP_FULL_DATABASE', 'IMP_FULL_DATABASE', 'RESOURCE')");

  /** System privileges of the session that give more than the collectors need. */
  static final FixedSql BROAD_PRIVILEGES =
      FixedSql.of(
          "SELECT p.privilege FROM session_privs p WHERE p.privilege IN ('SELECT ANY DICTIONARY',"
              + " 'SELECT ANY TABLE', 'CREATE TABLE', 'CREATE ANY TABLE', 'ALTER SYSTEM',"
              + " 'ALTER SESSION', 'UNLIMITED TABLESPACE')");

  // ---------------------------------------------------------------- query metrics

  private static final String STATS_COLUMNS =
      "s.sql_id, s.plan_hash_value, s.executions, s.elapsed_time, s.rows_processed,"
          + " s.cpu_time, s.buffer_gets, s.disk_reads, s.fetches, s.parse_calls,"
          + " s.user_io_wait_time, s.application_wait_time, s.concurrency_wait_time,"
          + " s.cluster_wait_time, s.plsql_exec_time, s.physical_read_bytes,"
          + " s.physical_write_bytes, s.direct_writes, ";

  private static final String STATS_WHERE =
      " FROM v$sqlstats s WHERE s.last_active_time >= SYSDATE - (? / 86400) AND s.executions > 0"
          + " ORDER BY s.elapsed_time DESC) WHERE ROWNUM <= ?";

  /**
   * Cumulative statement statistics of the shared pool, recently active rows, the most elapsed time
   * first (11g: no container). The {@code DELTA_*} columns are not read: the core computes
   * increases. Parameters: lookback seconds, row limit.
   */
  static final FixedSql QUERY_STATS_11 =
      FixedSql.of("SELECT * FROM (SELECT " + STATS_COLUMNS + "NULL AS con_id" + STATS_WHERE);

  /** As {@link #QUERY_STATS_11} with the container id (12c and later). */
  static final FixedSql QUERY_STATS_12 =
      FixedSql.of("SELECT * FROM (SELECT " + STATS_COLUMNS + "s.con_id AS con_id" + STATS_WHERE);

  /** The full text of one statement. Parameter: {@code sql_id}. */
  static final FixedSql STATEMENT_TEXT =
      FixedSql.of(
          "SELECT SUBSTR(s.sql_fulltext, 1, "
              + (TEXT_LIMIT + 1)
              + ") FROM v$sqlstats s WHERE s.sql_id = ? AND ROWNUM = 1");

  /**
   * When the instance started, in UTC (a restart empties the shared pool): the start time is in the
   * database host's time zone, the zone of {@code SYSTIMESTAMP}. The same value on every poll of
   * one instance life.
   */
  static final FixedSql STARTED =
      FixedSql.of(
          "SELECT SYS_EXTRACT_UTC(FROM_TZ(CAST(i.startup_time AS TIMESTAMP),"
              + " TO_CHAR(SYSTIMESTAMP, 'TZR'))) FROM v$instance i");

  // ---------------------------------------------------------------- activity

  private static final String ACTIVITY_COLUMNS =
      "s.sid, s.serial#, s.type, s.status, s.username, s.program, s.module, s.machine,"
          + " s.event, s.wait_class, s.state, s.blocking_session, b.serial# AS blocker_serial,"
          + " ROUND((SYSDATE - s.sql_exec_start) * 86400) AS exec_age, s.last_call_et,"
          + " ROUND((SYSDATE - t.start_date) * 86400) AS tx_age,"
          + " CASE WHEN s.sql_id IS NOT NULL THEN s.sql_id ELSE s.prev_sql_id END AS sql_ref,"
          + " q.plan_hash_value, SUBSTR(q.sql_fulltext, 1, "
          + (SESSION_TEXT_LIMIT + 1)
          + ") AS text, s.taddr, s.schemaname, ";

  private static final String ACTIVITY_FROM =
      " FROM v$session s"
          + " LEFT JOIN v$session b ON b.sid = s.blocking_session"
          + " AND s.blocking_instance = SYS_CONTEXT('USERENV', 'INSTANCE')"
          + " LEFT JOIN v$transaction t ON t.addr = s.taddr"
          + " LEFT JOIN v$sql q ON q.sql_id = CASE WHEN s.sql_id IS NOT NULL THEN s.sql_id"
          + " ELSE s.prev_sql_id END"
          + " AND q.address = CASE WHEN s.sql_id IS NOT NULL THEN s.sql_address"
          + " ELSE s.prev_sql_addr END"
          + " AND q.child_number = CASE WHEN s.sql_id IS NOT NULL THEN s.sql_child_number"
          + " ELSE s.prev_child_number END"
          + " WHERE s.sid <> TO_NUMBER(SYS_CONTEXT('USERENV', 'SID')) AND ("
          + "(s.type = 'USER' AND (s.status = 'ACTIVE' OR s.taddr IS NOT NULL))"
          + " OR s.sid IN (SELECT w.blocking_session FROM v$session w"
          + " WHERE w.blocking_session IS NOT NULL))"
          + " ORDER BY CASE WHEN s.status = 'ACTIVE' THEN 0 ELSE 1 END, s.last_call_et DESC)"
          + " WHERE ROWNUM <= ?";

  /**
   * The sessions worth a sample (no Active Session History: a sample of {@code V$SESSION} now):
   * user sessions running a call, user sessions holding a transaction between calls, and every
   * session that blocks another (also a background one). Parameter: row limit.
   */
  static final FixedSql ACTIVITY_11 =
      FixedSql.of("SELECT * FROM (SELECT " + ACTIVITY_COLUMNS + "NULL AS con_id" + ACTIVITY_FROM);

  /** As {@link #ACTIVITY_11} with the container id (12c and later). */
  static final FixedSql ACTIVITY_12 =
      FixedSql.of(
          "SELECT * FROM (SELECT " + ACTIVITY_COLUMNS + "s.con_id AS con_id" + ACTIVITY_FROM);

  // ---------------------------------------------------------------- plans

  private static final String CANDIDATES_HEAD =
      "SELECT * FROM (SELECT s.sql_id, s.plan_hash_value, SUBSTR(s.sql_fulltext, 1, "
          + (TEXT_LIMIT + 1)
          + ") AS text, ";

  private static final String CANDIDATES_TAIL =
      " FROM v$sqlstats s WHERE s.last_active_time >= SYSDATE - (? / 86400)"
          + " AND s.plan_hash_value <> 0 ORDER BY s.elapsed_time DESC) WHERE ROWNUM <= ?";

  /**
   * Plan candidates: the recently active statements with the most elapsed time that have a plan
   * (11g). Parameters: lookback seconds, row limit.
   */
  static final FixedSql PLAN_CANDIDATES_11 =
      FixedSql.of(CANDIDATES_HEAD + "NULL AS con_id" + CANDIDATES_TAIL);

  /** As {@link #PLAN_CANDIDATES_11} with the container id (12c and later). */
  static final FixedSql PLAN_CANDIDATES_12 =
      FixedSql.of(CANDIDATES_HEAD + "s.con_id AS con_id" + CANDIDATES_TAIL);

  /**
   * The cached plan rows of one statement and plan (the first child cursor with that plan; no
   * EXPLAIN, nothing runs). Parameters: sql_id, plan_hash_value, sql_id, plan_hash_value.
   */
  static final FixedSql PLAN =
      FixedSql.of(
          "SELECT p.id, p.parent_id, p.depth, p.position, p.operation, p.options,"
              + " p.object_owner, p.object_name, p.object_alias, p.object_type, p.optimizer,"
              + " p.cost, p.cardinality, p.bytes, p.cpu_cost, p.io_cost, p.temp_space, p.time,"
              + " p.qblock_name, p.partition_start, p.partition_stop, p.access_predicates,"
              + " p.filter_predicates"
              + " FROM v$sql_plan p WHERE p.sql_id = ? AND p.plan_hash_value = ?"
              + " AND (p.address, p.child_number) IN (SELECT x.address, x.child_number FROM ("
              + "SELECT c.address, c.child_number FROM v$sql_plan c WHERE c.sql_id = ?"
              + " AND c.plan_hash_value = ? AND c.id = 0 ORDER BY c.child_number) x"
              + " WHERE ROWNUM = 1) ORDER BY p.id");

  // ---------------------------------------------------------------- metrics

  /** The system statistics the metrics item reads (cumulative since the instance started). */
  static final FixedSql SYSSTAT =
      FixedSql.of(
          "SELECT s.name, s.value FROM v$sysstat s WHERE s.name IN ('user commits',"
              + " 'user rollbacks', 'session logical reads', 'physical reads', 'physical writes',"
              + " 'physical reads cache', 'consistent gets from cache', 'db block gets from cache',"
              + " 'physical read total bytes', 'physical write total bytes', 'execute count',"
              + " 'parse count (total)', 'parse count (hard)', 'parse count (failures)',"
              + " 'user calls', 'redo size', 'redo log space requests', 'sorts (disk)',"
              + " 'sorts (memory)', 'table scans (long tables)', 'CPU used by this session',"
              + " 'DB time', 'enqueue deadlocks', 'enqueue waits', 'logons cumulative',"
              + " 'bytes sent via SQL*Net to client', 'bytes received via SQL*Net from client',"
              + " 'transaction rollbacks', 'leaf node splits')");

  /** Cumulative waits per wait class (centiseconds). */
  static final FixedSql WAIT_CLASSES =
      FixedSql.of("SELECT w.wait_class, w.total_waits, w.time_waited FROM v$system_wait_class w");

  /**
   * The sessions of the container and its {@code SESSIONS} parameter: a pluggable database shows no
   * rows in {@code V$RESOURCE_LIMIT} (seen on Oracle 23ai), so the limit comes from the parameter.
   */
  static final FixedSql SESSIONS_AND_PARAMETER =
      FixedSql.of(
          "SELECT (SELECT COUNT(*) FROM v$session s),"
              + " (SELECT p.value FROM v$parameter p WHERE p.name = 'sessions') FROM dual");

  /** Sessions, processes and transactions against their limits. */
  static final FixedSql RESOURCE_LIMITS =
      FixedSql.of(
          "SELECT r.resource_name, r.current_utilization, r.max_utilization,"
              + " TRIM(r.limit_value) FROM v$resource_limit r"
              + " WHERE r.resource_name IN ('sessions', 'processes', 'transactions')");

  /** User sessions by state. */
  static final FixedSql SESSION_COUNTS =
      FixedSql.of(
          "SELECT COUNT(*), COUNT(CASE WHEN s.status = 'ACTIVE' THEN 1 END),"
              + " COUNT(CASE WHEN s.blocking_session IS NOT NULL THEN 1 END),"
              + " COUNT(CASE WHEN s.status = 'INACTIVE' AND s.taddr IS NOT NULL THEN 1 END)"
              + " FROM v$session s WHERE s.type = 'USER'");

  /** The instance: uptime, state, role and open mode. */
  static final FixedSql INSTANCE =
      FixedSql.of(
          "SELECT ROUND((SYSDATE - i.startup_time) * 86400), i.status, d.database_role,"
              + " d.open_mode FROM v$instance i CROSS JOIN v$database d");

  /** SGA and PGA. */
  static final FixedSql MEMORY =
      FixedSql.of(
          "SELECT (SELECT SUM(g.value) FROM v$sga g),"
              + " (SELECT p.value FROM v$pgastat p WHERE p.name = 'total PGA allocated')"
              + " FROM dual");

  /** Tablespace use, the fullest first (at most 50). */
  static final FixedSql TABLESPACES =
      FixedSql.of(
          "SELECT * FROM (SELECT m.tablespace_name, m.used_space * t.block_size AS used_bytes,"
              + " m.tablespace_size * t.block_size AS size_bytes, m.used_percent, t.contents"
              + " FROM dba_tablespace_usage_metrics m"
              + " JOIN dba_tablespaces t ON t.tablespace_name = m.tablespace_name"
              + " ORDER BY m.used_percent DESC) WHERE ROWNUM <= 50");

  /** Data Guard lag on a standby (interval texts {@code +DD HH:MI:SS}). */
  static final FixedSql DATAGUARD =
      FixedSql.of(
          "SELECT g.name, g.value FROM v$dataguard_stats g"
              + " WHERE g.name IN ('transport lag', 'apply lag')");

  // ---------------------------------------------------------------- settings

  private static final String SETTINGS_HEAD =
      "SELECT p.name, p.display_value, p.isdefault, p.issys_modifiable, p.ismodified, ";

  private static final String SPFILE =
      "(SELECT MAX(sp.display_value) FROM v$spparameter sp WHERE sp.name = p.name"
          + " AND sp.isspecified = 'TRUE')";

  private static final String SETTINGS_TAIL = " FROM v$parameter p ORDER BY p.name";

  /** Parameters without their defaults and the server parameter file. */
  static final FixedSql SETTINGS = FixedSql.of(SETTINGS_HEAD + "NULL, NULL" + SETTINGS_TAIL);

  /** Parameters with the server parameter file. */
  static final FixedSql SETTINGS_SPFILE =
      FixedSql.of(SETTINGS_HEAD + "NULL, " + SPFILE + SETTINGS_TAIL);

  /** Parameters with their defaults (12.2 and later). */
  static final FixedSql SETTINGS_DEFAULTS =
      FixedSql.of(SETTINGS_HEAD + "p.default_value, NULL" + SETTINGS_TAIL);

  /** Parameters with their defaults and the server parameter file. */
  static final FixedSql SETTINGS_DEFAULTS_SPFILE =
      FixedSql.of(SETTINGS_HEAD + "p.default_value, " + SPFILE + SETTINGS_TAIL);

  // ---------------------------------------------------------------- indexes

  private static final String NOT_SYSTEM_11 = " NOT IN " + SYSTEM_SCHEMAS;

  private static final String NOT_SYSTEM_12 =
      " NOT IN (SELECT u.username FROM all_users u WHERE u.oracle_maintained = 'Y')"
          + " AND %s NOT IN ('RDSADMIN')";

  private static String indexes(String scope, String notSystem) {
    return "SELECT * FROM (SELECT i.owner, i.index_name, i.table_owner, i.table_name,"
        + " i.uniqueness, i.index_type, i.leaf_blocks,"
        + " (SELECT COUNT(*) FROM "
        + scope
        + "_constraints c WHERE c.owner = i.table_owner AND c.table_name = i.table_name"
        + " AND c.constraint_type = 'P' AND c.index_name = i.index_name) AS pk"
        + " FROM "
        + scope
        + "_indexes i WHERE i.owner"
        + notSystem.replace("%s", "i.owner")
        + " AND i.index_type NOT IN ('LOB', 'CLUSTER')"
        + " ORDER BY i.owner, i.table_name, i.index_name) WHERE ROWNUM <= ?";
  }

  private static String columns(String scope, String notSystem) {
    return "SELECT * FROM (SELECT c.index_owner, c.index_name, c.column_name FROM "
        + scope
        + "_ind_columns c WHERE c.index_owner"
        + notSystem.replace("%s", "c.index_owner")
        + " ORDER BY c.index_owner, c.index_name, c.column_position) WHERE ROWNUM <= ?";
  }

  /** Every index (DBA views), 11g. Parameter: row limit. */
  static final FixedSql INDEXES_DBA_11 = FixedSql.of(indexes("dba", NOT_SYSTEM_11));

  /** Every index (DBA views), 12c and later. Parameter: row limit. */
  static final FixedSql INDEXES_DBA_12 = FixedSql.of(indexes("dba", NOT_SYSTEM_12));

  /** The indexes of tables the account may access (ALL views), 11g. Parameter: row limit. */
  static final FixedSql INDEXES_ALL_11 = FixedSql.of(indexes("all", NOT_SYSTEM_11));

  /** The indexes of tables the account may access, 12c and later. Parameter: row limit. */
  static final FixedSql INDEXES_ALL_12 = FixedSql.of(indexes("all", NOT_SYSTEM_12));

  /** Index key columns (DBA views), 11g. Parameter: row limit. */
  static final FixedSql INDEX_COLUMNS_DBA_11 = FixedSql.of(columns("dba", NOT_SYSTEM_11));

  /** Index key columns (DBA views), 12c and later. Parameter: row limit. */
  static final FixedSql INDEX_COLUMNS_DBA_12 = FixedSql.of(columns("dba", NOT_SYSTEM_12));

  /** Index key columns (ALL views), 11g. Parameter: row limit. */
  static final FixedSql INDEX_COLUMNS_ALL_11 = FixedSql.of(columns("all", NOT_SYSTEM_11));

  /** Index key columns (ALL views), 12c and later. Parameter: row limit. */
  static final FixedSql INDEX_COLUMNS_ALL_12 = FixedSql.of(columns("all", NOT_SYSTEM_12));

  /**
   * The use counts of index usage tracking (12.2 and later; part of no management pack, docs/21
   * section 5.4): every index of an application schema that was used since tracking began, with how
   * often. Parameter: row limit.
   */
  static final FixedSql INDEX_USAGE =
      FixedSql.of(
          "SELECT * FROM (SELECT u.owner, u.name, u.total_access_count FROM dba_index_usage u"
              + " WHERE u.owner"
              + NOT_SYSTEM_12.replace("%s", "u.owner")
              + " ORDER BY u.owner, u.name) WHERE ROWNUM <= ?");

  /**
   * Whether index usage tracking is on (1) for every container row, whether it samples (1) or
   * counts every execution (0), and the instance's age in seconds.
   */
  static final FixedSql INDEX_USAGE_INFO =
      FixedSql.of(
          "SELECT MIN(u.index_stats_enabled), MAX(u.index_stats_collection_type),"
              + " MAX(ROUND((SYSDATE - i.startup_time) * 86400))"
              + " FROM v$index_usage_info u CROSS JOIN v$instance i");

  /** The instance's age in seconds. */
  static final FixedSql INSTANCE_AGE =
      FixedSql.of("SELECT ROUND((SYSDATE - i.startup_time) * 86400) FROM v$instance i");

  private static String quotedGrantNames() {
    StringBuilder sb = new StringBuilder();
    for (String v : OracleViews.PERFORMANCE_VIEWS.keySet()) {
      sb.append(sb.length() == 0 ? "" : ", ")
          .append('\'')
          .append(OracleViews.grantName(v))
          .append('\'');
    }
    for (String v : OracleViews.DICTIONARY_VIEWS.keySet()) {
      sb.append(", '").append(v).append('\'');
    }
    return sb.toString();
  }
}
