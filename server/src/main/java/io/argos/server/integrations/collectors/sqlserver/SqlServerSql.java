/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.integrations.collectors.sqlserver;

import io.argos.server.integrations.spi.FixedSql;

/**
 * Every statement the SQL Server collectors run (docs/21 sections 3.1 and 3.3), in one place so a
 * reviewer sees the whole load Argos puts on a monitored server. All are reads of catalog views and
 * dynamic management views; none writes, none takes a lock on user data (the session runs READ
 * UNCOMMITTED with a one-second lock timeout and DEADLOCK_PRIORITY LOW, set by the connector), and
 * the heavier ones carry {@code OPTION (MAXDOP 1)} so a monitoring query never takes a parallel
 * plan. Times of the server ({@code datetime} in the server's local time) are turned into UTC in
 * the statement ({@link #utc}). Texts are cut in the statement ({@link #TEXT_LIMIT} characters).
 *
 * <p>Version differences are resolved at run time by the probe ({@link SqlServerProbe}): a
 * statement that names a column of a newer release exists in a variant without it.
 */
final class SqlServerSql {
  private SqlServerSql() {}

  /** The longest statement text read (one more character marks a cut text). */
  static final int TEXT_LIMIT = 16_384;

  /** The longest statement text read for a session sample. */
  static final int SESSION_TEXT_LIMIT = 4_096;

  /** The largest plan document read, in bytes of its UTF-16 text. */
  static final int PLAN_LIMIT_BYTES = 4 * 1024 * 1024;

  /** A server-local {@code datetime} expression as UTC. */
  static String utc(String expression) {
    return "DATEADD(MINUTE, DATEDIFF(MINUTE, GETDATE(), GETUTCDATE()), " + expression + ")";
  }

  /** The statement of a batch between two byte offsets, cut at {@code limit} + 1 characters. */
  static String statementOf(String text, String start, String end, int limit) {
    return "LEFT(SUBSTRING("
        + text
        + ", ("
        + start
        + " / 2) + 1, CASE WHEN "
        + end
        + " < 0 THEN 2147483647 ELSE (("
        + end
        + " - "
        + start
        + ") / 2) + 1 END), "
        + (limit + 1)
        + ")";
  }

  // ---------------------------------------------------------------- probe

  /**
   * The version, the edition and the server-level permissions of the account. {@code
   * fn_my_permissions} lists the effective permissions (also those of roles such as {@code
   * ##MS_ServerPerformanceStateReader##}, and everything for sysadmin); it exists on every release
   * and needs no permission. Column checks: {@code total_grant_kb} (2016, 2014 SP2, 2012 SP3),
   * {@code total_spills} (2017, 2016 SP2) and {@code secondary_lag_seconds} (2016).
   */
  static final FixedSql PROBE =
      FixedSql.of(
          "SELECT CAST(SERVERPROPERTY('ProductVersion') AS NVARCHAR(128)),"
              + " CAST(SERVERPROPERTY('EngineEdition') AS INT),"
              + " CAST(SERVERPROPERTY('Edition') AS NVARCHAR(128)),"
              + " CAST(ISNULL(SERVERPROPERTY('IsHadrEnabled'), 0) AS INT),"
              + " DB_NAME(), SUSER_SNAME(),"
              + " (SELECT COUNT(*) FROM sys.all_columns c"
              + " WHERE c.object_id = OBJECT_ID(N'sys.dm_exec_query_stats')"
              + " AND c.name = N'total_grant_kb'),"
              + " (SELECT COUNT(*) FROM sys.all_columns c"
              + " WHERE c.object_id = OBJECT_ID(N'sys.dm_exec_query_stats')"
              + " AND c.name = N'total_spills'),"
              + " (SELECT COUNT(*) FROM sys.all_columns c"
              + " WHERE c.object_id = OBJECT_ID(N'sys.dm_hadr_database_replica_states')"
              + " AND c.name = N'secondary_lag_seconds'),"
              + " ISNULL(HAS_PERMS_BY_NAME(N'msdb.dbo.backupset', N'OBJECT', N'SELECT'), 0),"
              + " ISNULL(IS_SRVROLEMEMBER(N'sysadmin'), 0),"
              + " (SELECT COUNT(*) FROM sys.databases WHERE name = N'rdsadmin')");

  /** The server permissions that matter to the collectors. */
  static final FixedSql PERMISSIONS =
      FixedSql.of(
          "SELECT p.permission_name FROM sys.fn_my_permissions(NULL, N'SERVER') AS p"
              + " WHERE p.permission_name IN (N'VIEW SERVER STATE',"
              + " N'VIEW SERVER PERFORMANCE STATE', N'VIEW ANY DEFINITION',"
              + " N'CONNECT ANY DATABASE', N'VIEW ANY DATABASE', N'CONTROL SERVER')");

  /**
   * The extended event sessions that can carry deadlock reports (needs the server state
   * permission): Argos's own {@code argos_deadlocks} (setup SQL, optional) and {@code
   * system_health}.
   */
  static final FixedSql XE_SESSIONS =
      FixedSql.of(
          "SELECT s.name, t.target_name FROM sys.dm_xe_sessions AS s"
              + " JOIN sys.dm_xe_session_targets AS t ON t.event_session_address = s.address"
              + " WHERE s.name IN (N'argos_deadlocks', N'system_health')");

  // ---------------------------------------------------------------- query metrics

  private static final String QUERY_STATS_HEAD =
      "SELECT TOP (?) qs.query_hash, qs.plan_handle, qs.statement_start_offset,"
          + " qs.statement_end_offset, qs.sql_handle, qs.query_plan_hash, "
          + utc("qs.creation_time")
          + ", qs.plan_generation_num, qs.execution_count, qs.total_elapsed_time,"
          + " qs.total_rows, qs.total_worker_time, qs.total_logical_reads,"
          + " qs.total_physical_reads, qs.total_logical_writes, ";

  private static final String QUERY_STATS_TAIL =
      ", DB_NAME(CONVERT(INT, pa.value))"
          + " FROM sys.dm_exec_query_stats AS qs"
          + " OUTER APPLY (SELECT TOP (1) a.value FROM sys.dm_exec_plan_attributes(qs.plan_handle)"
          + " AS a WHERE a.attribute = N'dbid') AS pa"
          + " WHERE qs.last_execution_time >= DATEADD(SECOND, -?, GETDATE())"
          + " ORDER BY qs.total_elapsed_time DESC OPTION (MAXDOP 1)";

  /**
   * Cumulative statement statistics of the plan cache, recently executed rows only (2012 to 2014
   * without SP2: no memory grant, no spills). Parameters: row limit, lookback seconds.
   */
  static final FixedSql QUERY_STATS_2012 =
      FixedSql.of(QUERY_STATS_HEAD + "NULL, NULL" + QUERY_STATS_TAIL);

  /** As {@link #QUERY_STATS_2012} with the memory grant (2016, 2014 SP2, 2012 SP3). */
  static final FixedSql QUERY_STATS_GRANT =
      FixedSql.of(QUERY_STATS_HEAD + "qs.total_grant_kb, NULL" + QUERY_STATS_TAIL);

  /** As {@link #QUERY_STATS_GRANT} with spills (2017, 2016 SP2). */
  static final FixedSql QUERY_STATS_SPILLS =
      FixedSql.of(QUERY_STATS_HEAD + "qs.total_grant_kb, qs.total_spills" + QUERY_STATS_TAIL);

  /**
   * The text of one statement of a cached batch and the module it belongs to. Parameters: start
   * offset, end offset, end offset, start offset, {@code sql_handle}. Encrypted modules give no
   * text.
   */
  static final FixedSql STATEMENT_TEXT =
      FixedSql.of(
          "SELECT CASE WHEN st.encrypted = 1 THEN NULL ELSE LEFT(SUBSTRING(st.text, (? / 2) + 1,"
              + " CASE WHEN ? < 0 THEN 2147483647 ELSE ((? - ?) / 2) + 1 END), "
              + (TEXT_LIMIT + 1)
              + ") END, st.encrypted,"
              + " OBJECT_SCHEMA_NAME(st.objectid, st.dbid), OBJECT_NAME(st.objectid, st.dbid)"
              + " FROM sys.dm_exec_sql_text(?) AS st");

  /**
   * Cumulative statistics of stored procedures, triggers and functions with cached plans (the
   * "stored procedure" view of the top queries). Parameters: row limit, lookback seconds.
   */
  static final FixedSql PROCEDURE_STATS =
      FixedSql.of(
          "SELECT TOP (?) ps.database_id, ps.object_id, ps.type,"
              + " OBJECT_SCHEMA_NAME(ps.object_id, ps.database_id),"
              + " OBJECT_NAME(ps.object_id, ps.database_id), DB_NAME(ps.database_id), "
              + utc("ps.cached_time")
              + ", ps.execution_count, ps.total_elapsed_time, ps.total_worker_time,"
              + " ps.total_logical_reads, ps.total_physical_reads, ps.total_logical_writes"
              + " FROM sys.dm_exec_procedure_stats AS ps"
              + " WHERE ps.last_execution_time >= DATEADD(SECOND, -?, GETDATE())"
              + " ORDER BY ps.last_execution_time DESC OPTION (MAXDOP 1)");

  // ---------------------------------------------------------------- activity

  /**
   * The sessions worth a sample: user sessions with a request, user sessions holding an open
   * transaction between requests, and any session that blocks another one (also a system one). One
   * request per session (the first of a MARS session). Blockers come from the request and from
   * {@code sys.dm_os_waiting_tasks} (a parallel request can wait for several). Parameter: row
   * limit.
   */
  static final FixedSql ACTIVITY =
      FixedSql.of(
          "SELECT TOP (?) s.session_id, s.is_user_process, s.status, r.status,"
              + " DB_NAME(COALESCE(r.database_id, s.database_id)), s.login_name, s.program_name,"
              + " c.client_net_address, r.wait_type, r.wait_time, r.blocking_session_id, "
              + utc("r.start_time")
              + ", "
              + utc("s.last_request_start_time")
              + ", "
              + utc("s.last_request_end_time")
              + ", s.open_transaction_count,"
              + " (SELECT "
              + utc("MIN(a.transaction_begin_time)")
              + " FROM sys.dm_tran_session_transactions AS t"
              + " JOIN sys.dm_tran_active_transactions AS a ON a.transaction_id = t.transaction_id"
              + " WHERE t.session_id = s.session_id),"
              + " r.query_hash, r.plan_handle, r.statement_start_offset,"
              + " STUFF((SELECT N',' + CAST(w.blocking_session_id AS NVARCHAR(11))"
              + " FROM sys.dm_os_waiting_tasks AS w WHERE w.session_id = s.session_id"
              + " AND w.blocking_session_id > 0 AND w.blocking_session_id <> s.session_id"
              + " GROUP BY w.blocking_session_id FOR XML PATH('')), 1, 1, N''),"
              + " CASE WHEN st.encrypted = 1 THEN NULL WHEN r.sql_handle IS NOT NULL THEN "
              + statementOf(
                  "st.text",
                  "r.statement_start_offset",
                  "r.statement_end_offset",
                  SESSION_TEXT_LIMIT)
              + " ELSE LEFT(st.text, "
              + (SESSION_TEXT_LIMIT + 1)
              + ") END, r.command"
              + " FROM sys.dm_exec_sessions AS s"
              + " OUTER APPLY (SELECT TOP (1) q.* FROM sys.dm_exec_requests AS q"
              + " WHERE q.session_id = s.session_id ORDER BY q.request_id) AS r"
              + " LEFT JOIN sys.dm_exec_connections AS c ON c.session_id = s.session_id"
              + " AND c.parent_connection_id IS NULL"
              + " OUTER APPLY sys.dm_exec_sql_text(COALESCE(r.sql_handle, c.most_recent_sql_handle))"
              + " AS st"
              + " WHERE s.session_id <> @@SPID AND ("
              + "(s.is_user_process = 1 AND (r.session_id IS NOT NULL"
              + " OR s.open_transaction_count > 0))"
              + " OR EXISTS (SELECT 1 FROM sys.dm_exec_requests AS b"
              + " WHERE b.blocking_session_id = s.session_id)"
              + " OR EXISTS (SELECT 1 FROM sys.dm_os_waiting_tasks AS bw"
              + " WHERE bw.blocking_session_id = s.session_id AND bw.session_id <> s.session_id))"
              + " ORDER BY CASE WHEN r.session_id IS NULL THEN 1 ELSE 0 END, r.start_time"
              + " OPTION (MAXDOP 1)");

  // ---------------------------------------------------------------- plans

  /**
   * Plan candidates among recently executed statements: the most expensive by CPU. Parameters: row
   * limit, lookback seconds.
   */
  static final FixedSql PLAN_CANDIDATES =
      FixedSql.of(
          "SELECT TOP (?) qs.query_hash, qs.plan_handle, qs.statement_start_offset,"
              + " qs.statement_end_offset, qs.query_plan_hash, CASE WHEN st.encrypted = 1 THEN NULL"
              + " ELSE "
              + statementOf(
                  "st.text", "qs.statement_start_offset", "qs.statement_end_offset", TEXT_LIMIT)
              + " END FROM sys.dm_exec_query_stats AS qs"
              + " CROSS APPLY sys.dm_exec_sql_text(qs.sql_handle) AS st"
              + " WHERE qs.last_execution_time >= DATEADD(SECOND, -?, GETDATE())"
              + " ORDER BY qs.total_worker_time DESC OPTION (MAXDOP 1)");

  /** Plan candidates among the statements running now. Parameter: row limit. */
  static final FixedSql PLAN_CANDIDATES_RUNNING =
      FixedSql.of(
          "SELECT TOP (?) r.query_hash, r.plan_handle, r.statement_start_offset,"
              + " r.statement_end_offset, r.query_plan_hash, CASE WHEN st.encrypted = 1 THEN NULL"
              + " ELSE "
              + statementOf(
                  "st.text", "r.statement_start_offset", "r.statement_end_offset", TEXT_LIMIT)
              + " END FROM sys.dm_exec_requests AS r"
              + " CROSS APPLY sys.dm_exec_sql_text(r.sql_handle) AS st"
              + " WHERE r.session_id <> @@SPID AND r.plan_handle IS NOT NULL"
              + " ORDER BY r.start_time OPTION (MAXDOP 1)");

  /**
   * The cached plan of one statement (no execution, no compilation). Parameters: largest plan in
   * bytes, {@code plan_handle}, start offset, end offset.
   */
  static final FixedSql PLAN =
      FixedSql.of(
          "SELECT CASE WHEN DATALENGTH(p.query_plan) <= ? THEN p.query_plan END,"
              + " DATALENGTH(p.query_plan), p.encrypted"
              + " FROM sys.dm_exec_text_query_plan(?, ?, ?) AS p");

  // ---------------------------------------------------------------- deadlocks

  private static final String DEADLOCK_PROCESS_COLUMNS =
      " SELECT ev.ts, ev.dl.value('(deadlock/victim-list/victimProcess/@id)[1]', 'nvarchar(256)'),"
          + " ev.dl.value('(deadlock/victim-list/victimProcess/@id)[2]', 'nvarchar(256)'),"
          + " CAST(ev.dl AS NVARCHAR(MAX)),"
          + " p.p.value('@id', 'nvarchar(256)'), p.p.value('@spid', 'int'),"
          + " COALESCE(p.p.value('@currentdbname', 'nvarchar(128)'),"
          + " DB_NAME(p.p.value('@currentdb', 'int'))),"
          + " p.p.value('@loginname', 'nvarchar(128)'), p.p.value('@clientapp', 'nvarchar(256)'),"
          + " p.p.value('@waitresource', 'nvarchar(256)'), p.p.value('@lockMode', 'nvarchar(32)'),"
          + " LEFT(p.p.value('(inputbuf/text())[1]', 'nvarchar(max)'), "
          + (TEXT_LIMIT + 1)
          + ")"
          + " FROM ev OUTER APPLY ev.dl.nodes('deadlock/process-list/process') AS p(p)"
          + " ORDER BY ev.ts, p.p.value('@id', 'nvarchar(256)') OPTION (MAXDOP 1)";

  /**
   * Deadlock reports from the ring buffer of an extended event session ({@code argos_deadlocks} or
   * {@code system_health}), one row per process, newer than a time. The XML is taken apart by the
   * server's XQuery: the collector parses no XML. Parameters: session name, report limit, after
   * (UTC, ISO 8601 text).
   */
  static final FixedSql DEADLOCKS_RING_BUFFER =
      FixedSql.of(
          "WITH src AS (SELECT CAST(t.target_data AS XML) AS d"
              + " FROM sys.dm_xe_session_targets AS t"
              + " JOIN sys.dm_xe_sessions AS s ON s.address = t.event_session_address"
              + " WHERE s.name = ? AND t.target_name = N'ring_buffer'),"
              + " ev AS (SELECT TOP (?) x.e.value('@timestamp', 'datetime2') AS ts,"
              + " x.e.query('data[@name=\"xml_report\"]/value/deadlock') AS dl"
              + " FROM src CROSS APPLY src.d.nodes('RingBufferTarget/event[@name=\"xml_deadlock_report\"]')"
              + " AS x(e) WHERE x.e.value('@timestamp', 'datetime2') > CONVERT(DATETIME2, ?, 126)"
              + " ORDER BY x.e.value('@timestamp', 'datetime2'))"
              + DEADLOCK_PROCESS_COLUMNS);

  /**
   * Deadlock reports from the {@code system_health} event files (when its ring buffer is not
   * there), one row per process. Reads every file of the session: used only as the fallback.
   * Parameters: report limit, after (UTC, ISO 8601 text).
   */
  static final FixedSql DEADLOCKS_EVENT_FILE =
      FixedSql.of(
          "WITH src AS (SELECT CAST(f.event_data AS XML) AS e"
              + " FROM sys.fn_xe_file_target_read_file(N'system_health*.xel', NULL, NULL, NULL) AS f"
              + " WHERE f.object_name = N'xml_deadlock_report'),"
              + " ev AS (SELECT TOP (?) src.e.value('(event/@timestamp)[1]', 'datetime2') AS ts,"
              + " src.e.query('event/data[@name=\"xml_report\"]/value/deadlock') AS dl"
              + " FROM src WHERE src.e.value('(event/@timestamp)[1]', 'datetime2')"
              + " > CONVERT(DATETIME2, ?, 126)"
              + " ORDER BY src.e.value('(event/@timestamp)[1]', 'datetime2'))"
              + DEADLOCK_PROCESS_COLUMNS);

  // ---------------------------------------------------------------- metrics

  /**
   * The performance counters the metrics item reads ({@code object_name} is padded and carries the
   * instance prefix, so the objects match with a pattern).
   */
  static final FixedSql PERFORMANCE_COUNTERS =
      FixedSql.of(
          "SELECT RTRIM(SUBSTRING(pc.object_name, CHARINDEX(N':', pc.object_name) + 1, 128)),"
              + " RTRIM(pc.counter_name), RTRIM(pc.instance_name), pc.cntr_value"
              + " FROM sys.dm_os_performance_counters AS pc WHERE"
              + " (pc.object_name LIKE N'%:SQL Statistics%' AND pc.counter_name IN"
              + " (N'Batch Requests/sec', N'SQL Compilations/sec', N'SQL Re-Compilations/sec',"
              + " N'Failed Auto-Params/sec'))"
              + " OR (pc.object_name LIKE N'%:General Statistics%' AND pc.counter_name IN"
              + " (N'User Connections', N'Processes blocked', N'Logins/sec'))"
              + " OR (pc.object_name LIKE N'%:Buffer Manager%' AND pc.counter_name IN"
              + " (N'Buffer cache hit ratio', N'Buffer cache hit ratio base',"
              + " N'Page life expectancy', N'Page reads/sec', N'Page writes/sec',"
              + " N'Checkpoint pages/sec', N'Lazy writes/sec'))"
              + " OR (pc.object_name LIKE N'%:Locks%' AND pc.instance_name = N'_Total'"
              + " AND pc.counter_name IN (N'Lock Waits/sec', N'Lock Timeouts/sec',"
              + " N'Number of Deadlocks/sec', N'Lock Wait Time (ms)', N'Lock Requests/sec'))"
              + " OR (pc.object_name LIKE N'%:Memory Manager%' AND pc.counter_name IN"
              + " (N'Memory Grants Pending', N'Total Server Memory (KB)',"
              + " N'Target Server Memory (KB)'))"
              + " OR (pc.object_name LIKE N'%:Access Methods%' AND pc.counter_name IN"
              + " (N'Full Scans/sec', N'Page Splits/sec', N'Index Searches/sec'))"
              + " OR (pc.object_name LIKE N'%:Databases%' AND pc.counter_name IN"
              + " (N'Transactions/sec', N'Write Transactions/sec', N'Log Flushes/sec',"
              + " N'Log Bytes Flushed/sec', N'Log Flush Wait Time', N'Percent Log Used',"
              + " N'Log File(s) Used Size (KB)', N'Log File(s) Size (KB)',"
              + " N'Data File(s) Size (KB)', N'Active Transactions'))"
              + " OR (pc.object_name LIKE N'%:Transactions%' AND pc.counter_name IN"
              + " (N'Longest Transaction Running Time', N'Version Store Size (KB)',"
              + " N'Free Space in tempdb (KB)'))"
              + " OPTION (MAXDOP 1)");

  /** When the instance started, UTC (a restart empties the plan cache: new statistics baseline). */
  static final FixedSql START_TIME =
      FixedSql.of("SELECT " + utc("i.sqlserver_start_time") + " FROM sys.dm_os_sys_info AS i");

  /** The instance: connection limit, uptime, CPUs and memory (server state). */
  static final FixedSql INSTANCE =
      FixedSql.of(
          "SELECT @@MAX_CONNECTIONS, DATEDIFF(SECOND, i.sqlserver_start_time, GETDATE()),"
              + " i.cpu_count, i.physical_memory_kb FROM sys.dm_os_sys_info AS i");

  /** The state of every database (catalog; visible to every login). */
  static final FixedSql DATABASE_STATES =
      FixedSql.of(
          "SELECT TOP (1000) d.name, d.state, d.is_read_only, d.user_access, d.recovery_model"
              + " FROM sys.databases AS d ORDER BY d.database_id");

  /**
   * The age of the newest full, differential and log backup of each database from {@code
   * msdb.dbo.backupset} (the last 35 days, so the history table is read by its date index).
   */
  static final FixedSql BACKUP_AGE =
      FixedSql.of(
          "SELECT TOP (1000) d.name,"
              + " DATEDIFF(SECOND, MAX(CASE WHEN b.type = 'D' THEN b.backup_finish_date END),"
              + " GETDATE()),"
              + " DATEDIFF(SECOND, MAX(CASE WHEN b.type = 'I' THEN b.backup_finish_date END),"
              + " GETDATE()),"
              + " DATEDIFF(SECOND, MAX(CASE WHEN b.type = 'L' THEN b.backup_finish_date END),"
              + " GETDATE()), d.recovery_model"
              + " FROM sys.databases AS d LEFT JOIN msdb.dbo.backupset AS b"
              + " ON b.database_name = d.name"
              + " AND b.backup_finish_date >= DATEADD(DAY, -35, GETDATE())"
              + " WHERE d.database_id <> 2 GROUP BY d.name, d.recovery_model");

  private static final String AVAILABILITY_HEAD =
      "SELECT TOP (500) ag.name, ar.replica_server_name, DB_NAME(drs.database_id), drs.is_local,"
          + " ars.role, ars.connected_state, drs.synchronization_state,"
          + " drs.synchronization_health, drs.log_send_queue_size, drs.log_send_rate,"
          + " drs.redo_queue_size, drs.redo_rate, ";

  private static final String AVAILABILITY_TAIL =
      " FROM sys.dm_hadr_database_replica_states AS drs"
          + " JOIN sys.availability_replicas AS ar ON ar.replica_id = drs.replica_id"
          + " JOIN sys.availability_groups AS ag ON ag.group_id = drs.group_id"
          + " LEFT JOIN sys.dm_hadr_availability_replica_states AS ars"
          + " ON ars.replica_id = drs.replica_id";

  /** Always On availability databases (2012 to 2014: no secondary lag). */
  static final FixedSql AVAILABILITY_2012 =
      FixedSql.of(AVAILABILITY_HEAD + "NULL" + AVAILABILITY_TAIL);

  /** Always On availability databases with the secondary lag (2016 and later). */
  static final FixedSql AVAILABILITY_LAG =
      FixedSql.of(AVAILABILITY_HEAD + "drs.secondary_lag_seconds" + AVAILABILITY_TAIL);

  /**
   * The synchronization health of each availability group as the local replica sees it (0 not
   * healthy, 1 partially healthy, 2 healthy; a rollup of its replicas): every group with a replica
   * on this instance.
   */
  static final FixedSql AVAILABILITY_GROUPS =
      FixedSql.of(
          "SELECT TOP (100) ag.name, ags.synchronization_health"
              + " FROM sys.dm_hadr_availability_group_states AS ags"
              + " JOIN sys.availability_groups AS ag ON ag.group_id = ags.group_id");

  /**
   * The role of each availability replica this instance knows (the primary knows every replica, a
   * secondary only itself): 0 resolving, 1 primary, 2 secondary, and whether it is the local one.
   */
  static final FixedSql AVAILABILITY_REPLICAS =
      FixedSql.of(
          "SELECT TOP (500) ag.name, ar.replica_server_name, ars.role, ars.is_local"
              + " FROM sys.dm_hadr_availability_replica_states AS ars"
              + " JOIN sys.availability_replicas AS ar ON ar.replica_id = ars.replica_id"
              + " JOIN sys.availability_groups AS ag ON ag.group_id = ars.group_id");

  /**
   * Whether each replicated database (published, merge published, or the distribution database) is
   * marked to keep its log until it is backed up ({@code is_sync_with_backup}); databases without
   * replication are not listed (catalog; visible to every login).
   */
  static final FixedSql SYNC_WITH_BACKUP =
      FixedSql.of(
          "SELECT TOP (100) d.name, CAST(d.is_sync_with_backup AS INT) FROM sys.databases AS d"
              + " WHERE d.is_published = 1 OR d.is_merge_published = 1 OR d.is_distributor = 1"
              + " ORDER BY d.database_id");

  /** The cumulative waits (more than zero) since the start or the last clear. */
  static final FixedSql WAIT_STATS =
      FixedSql.of(
          "SELECT w.wait_type, w.waiting_tasks_count, w.wait_time_ms, w.signal_wait_time_ms"
              + " FROM sys.dm_os_wait_stats AS w WHERE w.wait_time_ms > 0");

  /** The cumulative file IO per database and file type (0 data, 1 log). */
  static final FixedSql FILE_IO =
      FixedSql.of(
          "SELECT DB_NAME(v.database_id), f.type, SUM(v.num_of_reads), SUM(v.num_of_bytes_read),"
              + " SUM(v.io_stall_read_ms), SUM(v.num_of_writes), SUM(v.num_of_bytes_written),"
              + " SUM(v.io_stall_write_ms)"
              + " FROM sys.dm_io_virtual_file_stats(NULL, NULL) AS v"
              + " JOIN sys.master_files AS f ON f.database_id = v.database_id"
              + " AND f.file_id = v.file_id WHERE f.type IN (0, 1)"
              + " GROUP BY v.database_id, f.type OPTION (MAXDOP 1)");

  // ---------------------------------------------------------------- settings

  /** The server configuration options (visible to every login). */
  static final FixedSql CONFIGURATIONS =
      FixedSql.of(
          "SELECT c.name, CAST(c.value AS NVARCHAR(64)), CAST(c.value_in_use AS NVARCHAR(64)),"
              + " c.is_dynamic, c.is_advanced FROM sys.configurations AS c ORDER BY c.name");

  private static final String DATABASE_OPTIONS_HEAD =
      "SELECT TOP (200) d.name, CAST(d.compatibility_level AS NVARCHAR(16)),"
          + " d.recovery_model_desc, CAST(d.is_read_committed_snapshot_on AS NVARCHAR(4)),"
          + " d.snapshot_isolation_state_desc, CAST(d.is_auto_close_on AS NVARCHAR(4)),"
          + " CAST(d.is_auto_shrink_on AS NVARCHAR(4)), d.page_verify_option_desc,"
          + " CAST(d.is_auto_create_stats_on AS NVARCHAR(4)),"
          + " CAST(d.is_auto_update_stats_on AS NVARCHAR(4)),"
          + " CAST(d.is_auto_update_stats_async_on AS NVARCHAR(4)),"
          + " CAST(d.target_recovery_time_in_seconds AS NVARCHAR(16)), ";

  /**
   * Database options of 2012 and 2014 (no delayed durability column before 2014, no Query Store).
   */
  static final FixedSql DATABASE_OPTIONS_2012 =
      FixedSql.of(
          DATABASE_OPTIONS_HEAD
              + "NULL, NULL FROM sys.databases AS d WHERE d.database_id <> 2 ORDER BY d.name");

  /** Database options of 2016 and later. */
  static final FixedSql DATABASE_OPTIONS_2016 =
      FixedSql.of(
          DATABASE_OPTIONS_HEAD
              + "d.delayed_durability_desc, CAST(d.is_query_store_on AS NVARCHAR(4))"
              + " FROM sys.databases AS d WHERE d.database_id <> 2 ORDER BY d.name");

  // ---------------------------------------------------------------- indexes

  private static final String INDEXES_HEAD =
      "SELECT TOP (?) DB_NAME(), s.name, o.name, i.name, i.index_id, i.is_unique,"
          + " i.is_primary_key, ";

  // The size comes from the catalog (pages of the index's allocation units), which needs no server
  // state permission, unlike sys.dm_db_partition_stats.
  private static final String INDEXES_TAIL =
      ", (SELECT SUM(au.used_pages) FROM sys.partitions AS p"
          + " JOIN sys.allocation_units AS au ON au.container_id = p.partition_id"
          + " WHERE p.object_id = i.object_id AND p.index_id = i.index_id), o.object_id"
          + " FROM sys.indexes AS i JOIN sys.objects AS o ON o.object_id = i.object_id"
          + " JOIN sys.schemas AS s ON s.schema_id = o.schema_id";

  private static final String INDEXES_WHERE =
      " WHERE o.is_ms_shipped = 0 AND o.type IN ('U', 'V') AND i.index_id > 0"
          + " AND i.is_hypothetical = 0 AND i.name IS NOT NULL"
          + " ORDER BY s.name, o.name, i.index_id OPTION (MAXDOP 1)";

  /**
   * The indexes of user tables and views of the connection's database with their use since the last
   * start (seeks, scans and lookups) and their size. Parameter: row limit.
   */
  static final FixedSql INDEXES =
      FixedSql.of(
          INDEXES_HEAD
              + "us.user_seeks + us.user_scans + us.user_lookups"
              + INDEXES_TAIL
              + " LEFT JOIN sys.dm_db_index_usage_stats AS us ON us.database_id = DB_ID()"
              + " AND us.object_id = i.object_id AND us.index_id = i.index_id"
              + INDEXES_WHERE);

  /**
   * As {@link #INDEXES} without the use (a login without the server state permission gets an error
   * from {@code sys.dm_db_index_usage_stats}). Parameter: row limit.
   */
  static final FixedSql INDEXES_NO_USE =
      FixedSql.of(INDEXES_HEAD + "CAST(NULL AS BIGINT)" + INDEXES_TAIL + INDEXES_WHERE);

  /**
   * Whether the login sees the metadata of every object of the connection's database (VIEW
   * DEFINITION on the database, VIEW ANY DEFINITION, or owner): without it the catalog views show
   * only the objects it has a permission on, without an error.
   */
  static final FixedSql DEFINITION_PERMISSION =
      FixedSql.of(
          "SELECT ISNULL(HAS_PERMS_BY_NAME(DB_NAME(), N'DATABASE', N'VIEW DEFINITION'), 0)");

  /** The key columns of those indexes in key order. Parameter: row limit. */
  static final FixedSql INDEX_COLUMNS =
      FixedSql.of(
          "SELECT TOP (?) ic.object_id, ic.index_id, c.name"
              + " FROM sys.index_columns AS ic JOIN sys.columns AS c ON c.object_id = ic.object_id"
              + " AND c.column_id = ic.column_id JOIN sys.objects AS o ON o.object_id = ic.object_id"
              + " WHERE o.is_ms_shipped = 0 AND o.type IN ('U', 'V') AND ic.is_included_column = 0"
              + " AND ic.key_ordinal > 0 ORDER BY ic.object_id, ic.index_id, ic.key_ordinal"
              + " OPTION (MAXDOP 1)");

  /**
   * The missing index suggestions of the optimizer for every database since the last start, the
   * most valuable first (facts for the missing index recommendation).
   */
  static final FixedSql MISSING_INDEXES =
      FixedSql.of(
          "SELECT TOP (100) DB_NAME(d.database_id), d.statement, d.equality_columns,"
              + " d.inequality_columns, d.included_columns, gs.user_seeks, gs.user_scans,"
              + " gs.avg_total_user_cost, gs.avg_user_impact"
              + " FROM sys.dm_db_missing_index_details AS d"
              + " JOIN sys.dm_db_missing_index_groups AS g ON g.index_handle = d.index_handle"
              + " JOIN sys.dm_db_missing_index_group_stats AS gs"
              + " ON gs.group_handle = g.index_group_handle"
              + " ORDER BY gs.avg_total_user_cost * gs.avg_user_impact"
              + " * (gs.user_seeks + gs.user_scans) DESC OPTION (MAXDOP 1)");
}
