/* SPDX-License-Identifier: Apache-2.0 */
package io.argos.server.storage.api;

import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The raw ClickHouse tables the batch writer inserts into (13 §3, 12 §3.8, ADR-0007 C-60; logs of
 * V004, C-280; gc_events of V005, C-282 (1); metric_point of V006, ADR-0011 C-290) with their
 * column catalogue: name and type of every column in table order, as created by {@code
 * deploy/clickhouse/schema/V001__init.sql} (names C-17, C-67) and extended by {@code
 * V002__ingest_columns.sql} (ADR-0010 C-144: {@code xlog.url_path}, {@code xlog.headers}, {@code
 * profile_step.truncated}, {@code profile_step.total_steps}, appended at the end) and {@code
 * V008__jdbc_issues.sql} (ADR-0011 C-310: {@code xlog.jdbc_issues} appended, {@code
 * profile_step.type} value {@code 'JDBC_ISSUE' = 12}); the network device monitoring tables
 * (ADR-0011 C-307): {@code ndm_trap} of V009 and {@code ndm_event} of V010.
 *
 * <p>Every insert names its columns explicitly (13 §7.4, DS-27) in this order and writes
 * RowBinaryWithNamesAndTypes with these types. {@code TableCatalogueTest} parses the schema scripts
 * and fails when the catalogue and the DDL differ in any name, type or position.
 *
 * <p>Writer rules per column are in proto/README.md "Mapping to the ClickHouse V001 columns" and
 * ADR-0010 C-143; the C-144 columns: {@code url_path} = {@code TransactionRecord.url_path}, {@code
 * headers} = {@code TransactionRecord.headers} (key → value, order kept), {@code truncated} and
 * {@code total_steps} = the {@code TransactionProfile} values repeated on each of its rows.
 */
public enum Table {
  /** 13 §3.1, one row per transaction. */
  XLOG(
      1,
      "xlog",
      List.of(
          c("app_id", "UInt32"),
          c("env", Types.LOW_CARDINALITY_STRING),
          c("instance_id", "UInt32"),
          c("ts", Types.DATETIME64_MS),
          c("tx_id", "UInt64"),
          c("kind", Types.KIND),
          c("trace_id", "FixedString(16)"),
          c("span_id", "UInt64"),
          c("parent_span_id", "UInt64"),
          c("incoming_trace", "UInt8"),
          c("caller_app_id", "UInt32"),
          c("service_id", "UInt64"),
          c("app_version_id", "UInt64"),
          c("http_method", Types.LOW_CARDINALITY_STRING),
          c("http_status", "UInt16"),
          c("elapsed_ms", "UInt32"),
          c("error", "UInt8"),
          c("error_class_id", "UInt64"),
          c("error_group_id", "UInt64"),
          c("apdex_t_ms", "UInt16"),
          c("remote_ip", "IPv6"),
          c("ip_mode", "Enum8('off' = 0, 'masked' = 1, 'full' = 2)"),
          c("user_id", "String"),
          c("user_id_mode", "Enum8('off' = 0, 'plain' = 1, 'hashed' = 2)"),
          c("request_id", "String"),
          c("sql_count", "UInt16"),
          c("sql_time_ms", "UInt32"),
          c("dbc_wait_ms", "UInt32"),
          c("ext_count", "UInt16"),
          c("ext_time_ms", "UInt32"),
          c("cpu_time_ms", "Int32"),
          c("alloc_bytes", "Int64"),
          c("thread_name_id", "UInt64"),
          c("profile_captured", "UInt8"),
          c("streaming", "UInt8"),
          c("timed_out", "UInt8"),
          c("dispatch_count", "UInt16"),
          c("late", "UInt8"),
          c("flags", "UInt16"),
          c("sql_ids", "Array(UInt64)"),
          // V002 (ADR-0010 C-144)
          c("url_path", "String"),
          c("headers", "Map(LowCardinality(String), String)"),
          // V008 (ADR-0011 C-310): TransactionRecord.jdbc_issue_flags, JdbcIssueKind bits
          c("jdbc_issues", "UInt8"))),

  /** 13 §3.2, one row per profile step. */
  PROFILE_STEP(
      2,
      "profile_step",
      List.of(
          c("app_id", "UInt32"),
          c("env", Types.LOW_CARDINALITY_STRING),
          c("instance_id", "UInt32"),
          c("tx_id", "UInt64"),
          c("ts", Types.DATETIME64_MS),
          c("kind", Types.KIND),
          c("seq", "UInt16"),
          c("parent_seq", "UInt16"),
          c(
              "type",
              "Enum8('SQL' = 1, 'DBC' = 2, 'COMMIT' = 3, 'ROLLBACK' = 4, 'HTTP' = 5, 'METHOD' = 6,"
                  + " 'ASYNC' = 7, 'ERROR' = 8, 'STACK' = 9, 'MESSAGE' = 10, 'SUMMARY' = 11,"
                  + " 'JDBC_ISSUE' = 12)"),
          c("start_offset_ms", "UInt32"),
          c("elapsed_ms", "UInt32"),
          c("exec_ms", "UInt32"),
          c("fetch_ms", "UInt32"),
          c("name_id", "UInt64"),
          c("target_id", "UInt64"),
          c("rows", "UInt32"),
          c("status", "UInt16"),
          c("error", "UInt8"),
          c("repeat_count", "UInt16"),
          c("batch_size", "UInt32"),
          c("detail", "String"),
          c("detail_enc", "String"),
          c("stack", "Array(UInt64)"),
          // V002 (ADR-0010 C-144)
          c("truncated", "UInt8"),
          c("total_steps", "UInt32"))),

  /** 13 §3.3, one row per metric sample on the 5 s grid. */
  METRIC(
      3,
      "metric",
      List.of(
          c("app_id", "UInt32"),
          c("env", Types.LOW_CARDINALITY_STRING),
          c("instance_id", "UInt32"),
          c("name", Types.LOW_CARDINALITY_STRING),
          c("kind", "Enum8('gauge' = 1, 'counter' = 2)"),
          c("ts", Types.DATETIME_S),
          c("value", "Float64"),
          c("delta", "Float64"))),

  /** 13 §3.4, one row per SQL statistic of a 10 s window. */
  SQL_STAT_RAW(
      4,
      "sql_stat_raw",
      List.of(
          c("app_id", "UInt32"),
          c("env", Types.LOW_CARDINALITY_STRING),
          c("instance_id", "UInt32"),
          c("ts", Types.DATETIME_S),
          c("kind", Types.KIND),
          c("sql_id", "UInt64"),
          c("db_id", "UInt64"),
          c("count", "UInt32"),
          c("error_count", "UInt32"),
          c("sum_ms", "UInt64"),
          c("sum_exec_ms", "UInt64"),
          c("sum_fetch_ms", "UInt64"),
          c("max_ms", "UInt32"),
          c("fetch_rows", "UInt64"),
          c("buckets", "Array(UInt32)"))),

  /** 13 §3.5, one row per outgoing-call statistic of a 10 s window. */
  EXT_STAT_RAW(
      5,
      "ext_stat_raw",
      List.of(
          c("app_id", "UInt32"),
          c("env", Types.LOW_CARDINALITY_STRING),
          c("instance_id", "UInt32"),
          c("ts", Types.DATETIME_S),
          c("kind", Types.KIND),
          c("host_id", "UInt64"),
          c("count", "UInt32"),
          c("error_count", "UInt32"),
          c("timeout_count", "UInt32"),
          c("connect_fail_count", "UInt32"),
          c("sum_ms", "UInt64"),
          c("max_ms", "UInt32"),
          c("buckets", "Array(UInt32)"))),

  /**
   * 13 §3.6 ({@code V004__logs.sql}, ADR-0010 C-280), one row per collected log line; {@code
   * V011__logs_sources.sql} (ADR-0011 C-340) adds the host agent's entity, source, file and
   * attributes.
   */
  LOGS(
      6,
      "logs",
      List.of(
          c("app_id", "UInt32"),
          c("env", Types.LOW_CARDINALITY_STRING),
          c("instance_id", "UInt32"),
          c("ts", Types.DATETIME64_MS),
          c("level", "Enum8('ERROR' = 1, 'WARN' = 2, 'INFO' = 3)"),
          c("logger", Types.LOW_CARDINALITY_STRING),
          c("thread", Types.LOW_CARDINALITY_STRING),
          c("message", "String"),
          c("tx_id", "UInt64"),
          c("trace_id", "FixedString(16)"),
          c("span_id", "UInt64"),
          c("exception_class", Types.LOW_CARDINALITY_STRING),
          c("stack", "String"),
          c("truncated", "UInt8"),
          c("mdc", "Map(LowCardinality(String), String)"),
          c("late", "UInt8"),
          c("entity_id", "UInt64"),
          c("source", Types.LOW_CARDINALITY_STRING),
          c("file", Types.LOW_CARDINALITY_STRING),
          c("attributes", "Map(LowCardinality(String), String)"))),

  /**
   * 13 §3.7 ({@code V005__gc_events.sql}, ADR-0010 C-282 (1)), one row per {@code GcEvent} of a
   * {@code MetricBatch} (fed by the metric records of the WAL).
   */
  GC_EVENTS(
      7,
      "gc_events",
      List.of(
          c("app_id", "UInt32"),
          c("env", Types.LOW_CARDINALITY_STRING),
          c("instance_id", "UInt32"),
          c("ts", Types.DATETIME64_MS),
          c("duration_ms", "UInt32"),
          c("collector", Types.LOW_CARDINALITY_STRING),
          c("gc", Types.LOW_CARDINALITY_STRING),
          c("gc_type", Types.LOW_CARDINALITY_STRING),
          c("pause", "UInt8"),
          c("major", "UInt8"),
          c("action", Types.LOW_CARDINALITY_STRING),
          c("cause", Types.LOW_CARDINALITY_STRING),
          c("heap_before_bytes", "UInt64"),
          c("heap_after_bytes", "UInt64"),
          c("pool_names", "Array(LowCardinality(String))"),
          c("pool_before_bytes", "Array(UInt64)"),
          c("pool_after_bytes", "Array(UInt64)"),
          c("gc_id", "UInt64"),
          c("late", "UInt8"))),

  /**
   * 13 §3.8 ({@code V006__metric_point.sql}, ADR-0011 C-290), one row per point of the generic
   * metric store; written by the metric store's own writer ({@code
   * io.argos.server.metricstore.MetricWriter}), not the WAL.
   */
  METRIC_POINT(
      8,
      "metric_point",
      List.of(
          c("entity_id", "UInt64"),
          c("name", Types.LOW_CARDINALITY_STRING),
          c("series_id", "UInt64"),
          c("ts", Types.DATETIME_S),
          c("value", "Float64"))),

  /**
   * DBM ({@code V007__dbm.sql}, ADR-0011 C-306): the increase of the statement statistics of one
   * poll window per query signature, database and user (docs/21 sections 2 and 3.2). This and the
   * other {@code DBM_*} tables are written by the DBM core's own writer ({@code
   * io.argos.server.dbm.DbmWriter}), not the WAL.
   */
  DBM_QUERY_STAT(
      9,
      "dbm_query_stat",
      List.of(
          c("entity_id", "UInt64"),
          c("query_signature", "UInt64"),
          c("ts", Types.DATETIME_S),
          c("database", Types.LOW_CARDINALITY_STRING),
          c("user", Types.LOW_CARDINALITY_STRING),
          c("calls", "UInt64"),
          c("total_time_ms", "Float64"),
          c("rows", "UInt64"),
          c("errors", "UInt64"),
          c("present", "UInt64"),
          c("shared_blks_hit", "Float64"),
          c("shared_blks_read", "Float64"),
          c("temp_blks_read", "Float64"),
          c("temp_blks_written", "Float64"),
          c("blk_read_time_ms", "Float64"),
          c("blk_write_time_ms", "Float64"),
          c("lock_time_ms", "Float64"),
          c("no_index_used", "Float64"),
          c("tmp_disk_tables", "Float64"),
          c("sort_rows", "Float64"),
          c("worker_time_ms", "Float64"),
          c("logical_reads", "Float64"),
          c("physical_reads", "Float64"),
          c("logical_writes", "Float64"),
          c("memory_grant_kb", "Float64"),
          c("spills", "Float64"),
          c("buffer_gets", "Float64"),
          c("disk_reads", "Float64"),
          c("cpu_time_ms", "Float64"),
          c("elapsed_time_ms", "Float64"),
          c("fetches", "Float64"),
          c("shared_blks_dirtied", "Float64"),
          c("shared_blks_written", "Float64"),
          c("local_blks_hit", "Float64"),
          c("local_blks_read", "Float64"),
          c("wal_records", "Float64"),
          c("wal_fpi", "Float64"),
          c("wal_bytes", "Float64"),
          c("plans", "Float64"),
          c("plan_time_ms", "Float64"),
          c("rows_examined", "Float64"),
          c("rows_sent", "Float64"),
          c("rows_affected", "Float64"),
          c("warnings", "Float64"),
          c("select_scan", "Float64"),
          c("select_full_join", "Float64"),
          c("no_good_index_used", "Float64"),
          c("tmp_tables", "Float64"),
          c("sort_merge_passes", "Float64"),
          c("user_io_wait_time_ms", "Float64"),
          c("application_wait_time_ms", "Float64"),
          c("concurrency_wait_time_ms", "Float64"),
          c("cluster_wait_time_ms", "Float64"),
          c("plsql_exec_time_ms", "Float64"),
          c("parse_calls", "Float64"),
          c("physical_read_bytes", "Float64"),
          c("physical_write_bytes", "Float64"),
          c("direct_writes", "Float64"))),

  /** DBM: the increase of the statistics of stored procedures as whole modules (SQL Server). */
  DBM_PROCEDURE_STAT(
      10,
      "dbm_procedure_stat",
      List.of(
          c("entity_id", "UInt64"),
          c("ts", Types.DATETIME_S),
          c("database", Types.LOW_CARDINALITY_STRING),
          c("schema_name", Types.LOW_CARDINALITY_STRING),
          c("name", "String"),
          c("module_type", Types.LOW_CARDINALITY_STRING),
          c("calls", "UInt64"),
          c("total_time_ms", "Float64"),
          c("present", "UInt64"),
          c("worker_time_ms", "Float64"),
          c("logical_reads", "Float64"),
          c("physical_reads", "Float64"),
          c("logical_writes", "Float64"),
          c("spills", "Float64"))),

  /** DBM: session samples and one marker row per activity snapshot (docs/21 section 3.4). */
  DBM_ACTIVITY(
      11,
      "dbm_activity",
      List.of(
          c("entity_id", "UInt64"),
          c("ts", Types.DATETIME_S),
          c("kind", "Enum8('session' = 1, 'snapshot' = 2)"),
          c("session_id", "String"),
          c("database", Types.LOW_CARDINALITY_STRING),
          c("user", Types.LOW_CARDINALITY_STRING),
          c("application", Types.LOW_CARDINALITY_STRING),
          c("client_addr", "String"),
          c("state", "Enum8('active' = 1, 'idle_in_transaction' = 2, 'idle' = 3, 'other' = 4)"),
          c("background", "UInt8"),
          c(
              "wait_group",
              "Enum8('none' = 0, 'cpu' = 1, 'io' = 2, 'lock' = 3, 'commit_log' = 4, 'network' = 5, 'other' = 6)"),
          c("wait_event", Types.LOW_CARDINALITY_STRING),
          c("query_signature", "UInt64"),
          c("source_id", "String"),
          c("text_truncated", "UInt8"),
          c("statement_elapsed_ms", "Int64"),
          c("transaction_elapsed_ms", "Int64"),
          c("state_elapsed_ms", "Int64"),
          c("blocked_by", "Array(String)"),
          c("blocking_count", "UInt32"),
          c("root_blocker", "UInt8"),
          c("sessions", "UInt32"),
          c("active", "UInt32"),
          c("blocked", "UInt32"),
          c("idle_in_transaction", "UInt32"),
          c("truncated", "UInt8"))),

  /** DBM: one masked execution plan per query and plan signature (ReplacingMergeTree). */
  DBM_PLAN(
      12,
      "dbm_plan",
      List.of(
          c("entity_id", "UInt64"),
          c("query_signature", "UInt64"),
          c("plan_signature", "UInt64"),
          c("last_seen", Types.DATETIME_S),
          c("format", Types.LOW_CARDINALITY_STRING),
          c("plan", "String"),
          c("vendor_plan_hash", "String"),
          c("total_cost", "Float64"),
          c("estimated_rows", "Float64"))),

  /** DBM: one row per accepted plan observation (costs over time, sample counts). */
  DBM_PLAN_SAMPLE(
      13,
      "dbm_plan_sample",
      List.of(
          c("entity_id", "UInt64"),
          c("query_signature", "UInt64"),
          c("plan_signature", "UInt64"),
          c("ts", Types.DATETIME_S),
          c("total_cost", "Float64"),
          c("estimated_rows", "Float64"))),

  /** DBM: one masked deadlock report (SQL Server), de-duplicated by its id. */
  DBM_DEADLOCK(
      14,
      "dbm_deadlock",
      List.of(
          c("entity_id", "UInt64"),
          c("ts", Types.DATETIME64_MS),
          c("deadlock_id", "String"),
          c("victim_session", "String"),
          c("p_session", "Array(String)"),
          c("p_victim", "Array(UInt8)"),
          c("p_database", "Array(String)"),
          c("p_user", "Array(String)"),
          c("p_application", "Array(String)"),
          c("p_wait_resource", "Array(String)"),
          c("p_lock_mode", "Array(String)"),
          c("p_signature", "Array(UInt64)"),
          c("report", "String"),
          c("report_truncated", "UInt8"))),

  /**
   * NDM: one stored SNMP trap or inform, or the summary row of a 60 second repeat window (docs/24
   * section 8.6, V009). Written by the trap listener's own writer (PD-8, no WAL).
   */
  NDM_TRAP(
      15,
      "ndm_trap",
      List.of(
          c("id", "UUID"),
          c("ts", Types.DATETIME64_MS),
          c("device_entity_id", "UInt64"),
          c("namespace", Types.LOW_CARDINALITY_STRING),
          c("source_ip", "IPv6"),
          c("version", "Enum8('v1' = 1, 'v2c' = 2, 'v3' = 3)"),
          c("credential_id", "UUID"),
          c("trap_oid", "String"),
          c("trap_name", Types.LOW_CARDINALITY_STRING),
          c("trap_mib", Types.LOW_CARDINALITY_STRING),
          c("severity", "Enum8('info' = 1, 'warning' = 2, 'critical' = 3)"),
          c("v1_enterprise", "Nullable(String)"),
          c("v1_generic", "Nullable(UInt8)"),
          c("v1_specific", "Nullable(UInt32)"),
          c("v1_agent_addr", "Nullable(IPv6)"),
          c("engine_id", "String"),
          c(
              "match_method",
              "Enum8('engine_id' = 1, 'agent_addr' = 2, 'trap_address' = 3, 'source' = 4, 'unmatched' = 5)"),
          c("flags", "Array(LowCardinality(String))"),
          c("repeat_count", "UInt32"),
          c("uptime_ticks", "Nullable(UInt32)"),
          c("vb_oid", "Array(String)"),
          c("vb_name", "Array(String)"),
          c("vb_type", "Array(LowCardinality(String))"),
          c("vb_value", "Array(String)"))),

  /**
   * NDM: one device or interface state change (docs/24 section 9.3, V010), 90 days. Written by the
   * network event writer ({@code io.argos.server.ndm.NdmEventWriter}, no WAL).
   */
  NDM_EVENT(
      16,
      "ndm_event",
      List.of(
          c("ts", Types.DATETIME64_MS),
          c("device_entity_id", "UInt64"),
          c("interface_entity_id", "UInt64"),
          c("type", Types.LOW_CARDINALITY_STRING),
          c("from_state", Types.LOW_CARDINALITY_STRING),
          c("to_state", Types.LOW_CARDINALITY_STRING),
          c("detail", "String"))),

  /**
   * The host agent's top processes (docs/27 section 3.3.12, V012, ADR-0011 C-343 (1)): one process
   * name of one scrape of one host, 8 days. Written by the host process writer ({@code
   * io.argos.server.hostagent.HostProcessWriter}, no WAL).
   */
  HOST_PROCESSES(
      17,
      "host_processes",
      List.of(
          c("ts", Types.DATETIME_S),
          c("entity_id", "UInt64"),
          c("name", Types.LOW_CARDINALITY_STRING),
          c("processes", "UInt32"),
          c("cpu_percent", "Float32"),
          c("rss_bytes", "UInt64")));

  private final int code;
  private final String tableName;

  // List.of: unmodifiable (the checker cannot see that through the List interface).
  @SuppressWarnings("ImmutableEnumChecker")
  private final List<Column> columns;

  Table(int code, String tableName, List<Column> columns) {
    this.code = code;
    this.tableName = tableName;
    this.columns = columns;
  }

  /**
   * Whether the WAL batch writer feeds the table: every table but {@link #LOGS}, which the log
   * component writes on its own (ADR-0010 C-280 (10)), {@link #METRIC_POINT}, which the metric
   * store writes on its own (ADR-0011 C-295 (2)), the {@code DBM_*} tables of the DBM core
   * (ADR-0011 C-306), the {@code NDM_*} tables of network device monitoring (ADR-0011 C-307, PD-8:
   * no WAL) and {@link #HOST_PROCESSES}, which the host agent intake writes on its own (ADR-0011
   * C-343 (1)).
   */
  public boolean walFed() {
    return this != LOGS && this != METRIC_POINT && this != HOST_PROCESSES && !isDbm() && !isNdm();
  }

  /** Whether network device monitoring writes the table on its own (ADR-0011 C-307). */
  public boolean isNdm() {
    return tableName.startsWith("ndm_");
  }

  /** Whether the DBM core writes the table (ADR-0011 C-306). */
  public boolean isDbm() {
    return tableName.startsWith("dbm_");
  }

  /** Stable number of the table in WAL block records ({@link BlockIntent}). */
  public int code() {
    return code;
  }

  /**
   * The table name without database and prefix; the writer inserts into {@code
   * <database>.<prefix><tableName>} ({@code argos.clickhouse.database}, {@code table-prefix},
   * DSN-13-11).
   */
  public String tableName() {
    return tableName;
  }

  /** Every column in table order. */
  public List<Column> columns() {
    return columns;
  }

  /** Column names in table order. */
  public List<String> columnNames() {
    return columns.stream().map(Column::name).toList();
  }

  /** {@code app_id, env, ...}: the explicit column list of an insert (13 §7.4). */
  public String columnList() {
    return columns.stream().map(Column::name).collect(Collectors.joining(", "));
  }

  /** The column called {@code name}. */
  public Optional<Column> column(String name) {
    return columns.stream().filter(col -> col.name().equals(name)).findFirst();
  }

  /** The table of a {@link #code()}; empty for an unknown code. */
  public static Optional<Table> fromCode(int code) {
    for (Table table : values()) {
      if (table.code == code) {
        return Optional.of(table);
      }
    }
    return Optional.empty();
  }

  private static Column c(String name, String type) {
    return new Column(name, type);
  }

  /** Types used by several columns. */
  private static final class Types {
    static final String LOW_CARDINALITY_STRING = "LowCardinality(String)";
    static final String DATETIME64_MS = "DateTime64(3, 'UTC')";
    static final String DATETIME_S = "DateTime('UTC')";
    static final String KIND = "Enum8('HTTP' = 1, 'BATCH' = 2, 'MESSAGE' = 3)";

    private Types() {}
  }
}
