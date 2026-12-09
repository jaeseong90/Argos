-- SPDX-License-Identifier: Apache-2.0
--
-- Argos ClickHouse schema V007: Database Monitoring (docs/21 section 2, ADR-0011 C-296, C-306). V001
-- to V006 stay unchanged; this script is rendered and checked like V001 (13 section 13.2, ADR-0007
-- C-56): placeholders {db}, {p}, {retention.*} and {rollup:<table>} only, every statement
-- idempotent (IF NOT EXISTS). Written by the DBM core's own writer (io.argos.server.dbm, like the
-- metric store: no WAL, C-295 (2)); the engine collectors of the integrations runner never write.
--
-- Retention (docs/21 section 2): the raw tables keep fixed literal TTLs (dbm_query_stat,
-- dbm_procedure_stat and dbm_activity 15 days, dbm_plan, dbm_plan_sample and dbm_deadlock 30 days) that the operator
-- retention step leaves alone (RetentionPlanner governs only the named APM tables); the two rollups
-- follow the operator's rollup retention like every rollup (rollup-1m-days 90, rollup-1h-days 365 by
-- default; the 400 days of docs/21 section 2 become the 1h rollup retention of the installation,
-- ADR-0011 C-306). The emergency retention drops dbm_activity, dbm_plan_sample and dbm_deadlock with
-- logs and profile_step, dbm_query_stat and dbm_procedure_stat with the statistics
-- (EmergencyOrder).
--
-- dbm_query_stat: one row per query signature, database and user of one statistics poll window
-- (PostgreSQL and MySQL every 10 s, SQL Server and Oracle every 60 s): the increase of the
-- database's cumulative statement counters since the previous poll (docs/21 section 3.2). ts is the
-- poll time (end of the window) truncated to the second. query_signature = xxh3_64 of the
-- signature-normalized masked text (docs/21 section 2, C-297); 0 is the "other queries" row of the
-- window: every signature outside the top 200 by total time is summed into it, with empty database
-- and user. present: bit i set when the engine reports column i (QueryStatColumn ordinal, constants
-- only appended), bit 63 = errors; a column whose bit is clear is NULL for the API (docs/21 section
-- 2 "엔진별 열"). Times in milliseconds, memory_grant_kb in kilobytes, wal_bytes in bytes.

CREATE TABLE IF NOT EXISTS {db}.{p}dbm_query_stat
(
    entity_id          UInt64,
    query_signature    UInt64,
    ts                 DateTime('UTC') CODEC(DoubleDelta, ZSTD(1)),
    database           LowCardinality(String),
    user               LowCardinality(String),
    calls              UInt64,
    total_time_ms      Float64,
    rows               UInt64,
    errors             UInt64,
    present            UInt64,
    shared_blks_hit    Float64,
    shared_blks_read   Float64,
    temp_blks_read     Float64,
    temp_blks_written  Float64,
    blk_read_time_ms   Float64,
    blk_write_time_ms  Float64,
    lock_time_ms       Float64,
    no_index_used      Float64,
    tmp_disk_tables    Float64,
    sort_rows          Float64,
    worker_time_ms     Float64,
    logical_reads      Float64,
    physical_reads     Float64,
    logical_writes     Float64,
    memory_grant_kb    Float64,
    spills             Float64,
    buffer_gets        Float64,
    disk_reads         Float64,
    cpu_time_ms        Float64,
    elapsed_time_ms    Float64,
    fetches            Float64,
    shared_blks_dirtied Float64,
    shared_blks_written Float64,
    local_blks_hit     Float64,
    local_blks_read    Float64,
    wal_records        Float64,
    wal_fpi            Float64,
    wal_bytes          Float64,
    plans              Float64,
    plan_time_ms       Float64,
    rows_examined      Float64,
    rows_sent          Float64,
    rows_affected      Float64,
    warnings           Float64,
    select_scan        Float64,
    select_full_join   Float64,
    no_good_index_used Float64,
    tmp_tables         Float64,
    sort_merge_passes  Float64,
    user_io_wait_time_ms Float64,
    application_wait_time_ms Float64,
    concurrency_wait_time_ms Float64,
    cluster_wait_time_ms Float64,
    plsql_exec_time_ms Float64,
    parse_calls        Float64,
    physical_read_bytes Float64,
    physical_write_bytes Float64,
    direct_writes      Float64
)
ENGINE = MergeTree
PARTITION BY toDate(ts)
ORDER BY (entity_id, query_signature, ts, database, user)
TTL ts + INTERVAL 15 DAY
SETTINGS ttl_only_drop_parts = 1,
         non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS {db}.{p}dbm_query_stat_1m
(
    entity_id          UInt64,
    query_signature    UInt64,
    database           LowCardinality(String),
    user               LowCardinality(String),
    minute             DateTime('UTC'),
    windows            SimpleAggregateFunction(sum, UInt64),
    calls              SimpleAggregateFunction(sum, UInt64),
    total_time_ms      SimpleAggregateFunction(sum, Float64),
    rows               SimpleAggregateFunction(sum, UInt64),
    errors             SimpleAggregateFunction(sum, UInt64),
    present            SimpleAggregateFunction(groupBitOr, UInt64),
    shared_blks_hit    SimpleAggregateFunction(sum, Float64),
    shared_blks_read   SimpleAggregateFunction(sum, Float64),
    temp_blks_read     SimpleAggregateFunction(sum, Float64),
    temp_blks_written  SimpleAggregateFunction(sum, Float64),
    blk_read_time_ms   SimpleAggregateFunction(sum, Float64),
    blk_write_time_ms  SimpleAggregateFunction(sum, Float64),
    lock_time_ms       SimpleAggregateFunction(sum, Float64),
    no_index_used      SimpleAggregateFunction(sum, Float64),
    tmp_disk_tables    SimpleAggregateFunction(sum, Float64),
    sort_rows          SimpleAggregateFunction(sum, Float64),
    worker_time_ms     SimpleAggregateFunction(sum, Float64),
    logical_reads      SimpleAggregateFunction(sum, Float64),
    physical_reads     SimpleAggregateFunction(sum, Float64),
    logical_writes     SimpleAggregateFunction(sum, Float64),
    memory_grant_kb    SimpleAggregateFunction(sum, Float64),
    spills             SimpleAggregateFunction(sum, Float64),
    buffer_gets        SimpleAggregateFunction(sum, Float64),
    disk_reads         SimpleAggregateFunction(sum, Float64),
    cpu_time_ms        SimpleAggregateFunction(sum, Float64),
    elapsed_time_ms    SimpleAggregateFunction(sum, Float64),
    fetches            SimpleAggregateFunction(sum, Float64),
    shared_blks_dirtied SimpleAggregateFunction(sum, Float64),
    shared_blks_written SimpleAggregateFunction(sum, Float64),
    local_blks_hit     SimpleAggregateFunction(sum, Float64),
    local_blks_read    SimpleAggregateFunction(sum, Float64),
    wal_records        SimpleAggregateFunction(sum, Float64),
    wal_fpi            SimpleAggregateFunction(sum, Float64),
    wal_bytes          SimpleAggregateFunction(sum, Float64),
    plans              SimpleAggregateFunction(sum, Float64),
    plan_time_ms       SimpleAggregateFunction(sum, Float64),
    rows_examined      SimpleAggregateFunction(sum, Float64),
    rows_sent          SimpleAggregateFunction(sum, Float64),
    rows_affected      SimpleAggregateFunction(sum, Float64),
    warnings           SimpleAggregateFunction(sum, Float64),
    select_scan        SimpleAggregateFunction(sum, Float64),
    select_full_join   SimpleAggregateFunction(sum, Float64),
    no_good_index_used SimpleAggregateFunction(sum, Float64),
    tmp_tables         SimpleAggregateFunction(sum, Float64),
    sort_merge_passes  SimpleAggregateFunction(sum, Float64),
    user_io_wait_time_ms SimpleAggregateFunction(sum, Float64),
    application_wait_time_ms SimpleAggregateFunction(sum, Float64),
    concurrency_wait_time_ms SimpleAggregateFunction(sum, Float64),
    cluster_wait_time_ms SimpleAggregateFunction(sum, Float64),
    plsql_exec_time_ms SimpleAggregateFunction(sum, Float64),
    parse_calls        SimpleAggregateFunction(sum, Float64),
    physical_read_bytes SimpleAggregateFunction(sum, Float64),
    physical_write_bytes SimpleAggregateFunction(sum, Float64),
    direct_writes      SimpleAggregateFunction(sum, Float64)
)
ENGINE = AggregatingMergeTree
PARTITION BY toDate(minute)
ORDER BY (entity_id, query_signature, database, user, minute)
TTL minute + INTERVAL {retention.rollup-1m-days} DAY
SETTINGS ttl_only_drop_parts = 1,
         non_replicated_deduplication_window = 1000;

CREATE TABLE IF NOT EXISTS {db}.{p}dbm_query_stat_1h
(
    entity_id          UInt64,
    query_signature    UInt64,
    database           LowCardinality(String),
    user               LowCardinality(String),
    hour               DateTime('UTC'),
    windows            SimpleAggregateFunction(sum, UInt64),
    calls              SimpleAggregateFunction(sum, UInt64),
    total_time_ms      SimpleAggregateFunction(sum, Float64),
    rows               SimpleAggregateFunction(sum, UInt64),
    errors             SimpleAggregateFunction(sum, UInt64),
    present            SimpleAggregateFunction(groupBitOr, UInt64),
    shared_blks_hit    SimpleAggregateFunction(sum, Float64),
    shared_blks_read   SimpleAggregateFunction(sum, Float64),
    temp_blks_read     SimpleAggregateFunction(sum, Float64),
    temp_blks_written  SimpleAggregateFunction(sum, Float64),
    blk_read_time_ms   SimpleAggregateFunction(sum, Float64),
    blk_write_time_ms  SimpleAggregateFunction(sum, Float64),
    lock_time_ms       SimpleAggregateFunction(sum, Float64),
    no_index_used      SimpleAggregateFunction(sum, Float64),
    tmp_disk_tables    SimpleAggregateFunction(sum, Float64),
    sort_rows          SimpleAggregateFunction(sum, Float64),
    worker_time_ms     SimpleAggregateFunction(sum, Float64),
    logical_reads      SimpleAggregateFunction(sum, Float64),
    physical_reads     SimpleAggregateFunction(sum, Float64),
    logical_writes     SimpleAggregateFunction(sum, Float64),
    memory_grant_kb    SimpleAggregateFunction(sum, Float64),
    spills             SimpleAggregateFunction(sum, Float64),
    buffer_gets        SimpleAggregateFunction(sum, Float64),
    disk_reads         SimpleAggregateFunction(sum, Float64),
    cpu_time_ms        SimpleAggregateFunction(sum, Float64),
    elapsed_time_ms    SimpleAggregateFunction(sum, Float64),
    fetches            SimpleAggregateFunction(sum, Float64),
    shared_blks_dirtied SimpleAggregateFunction(sum, Float64),
    shared_blks_written SimpleAggregateFunction(sum, Float64),
    local_blks_hit     SimpleAggregateFunction(sum, Float64),
    local_blks_read    SimpleAggregateFunction(sum, Float64),
    wal_records        SimpleAggregateFunction(sum, Float64),
    wal_fpi            SimpleAggregateFunction(sum, Float64),
    wal_bytes          SimpleAggregateFunction(sum, Float64),
    plans              SimpleAggregateFunction(sum, Float64),
    plan_time_ms       SimpleAggregateFunction(sum, Float64),
    rows_examined      SimpleAggregateFunction(sum, Float64),
    rows_sent          SimpleAggregateFunction(sum, Float64),
    rows_affected      SimpleAggregateFunction(sum, Float64),
    warnings           SimpleAggregateFunction(sum, Float64),
    select_scan        SimpleAggregateFunction(sum, Float64),
    select_full_join   SimpleAggregateFunction(sum, Float64),
    no_good_index_used SimpleAggregateFunction(sum, Float64),
    tmp_tables         SimpleAggregateFunction(sum, Float64),
    sort_merge_passes  SimpleAggregateFunction(sum, Float64),
    user_io_wait_time_ms SimpleAggregateFunction(sum, Float64),
    application_wait_time_ms SimpleAggregateFunction(sum, Float64),
    concurrency_wait_time_ms SimpleAggregateFunction(sum, Float64),
    cluster_wait_time_ms SimpleAggregateFunction(sum, Float64),
    plsql_exec_time_ms SimpleAggregateFunction(sum, Float64),
    parse_calls        SimpleAggregateFunction(sum, Float64),
    physical_read_bytes SimpleAggregateFunction(sum, Float64),
    physical_write_bytes SimpleAggregateFunction(sum, Float64),
    direct_writes      SimpleAggregateFunction(sum, Float64)
)
ENGINE = AggregatingMergeTree
PARTITION BY toYYYYMM(hour)
ORDER BY (entity_id, query_signature, database, user, hour)
TTL hour + INTERVAL {retention.rollup-1h-days} DAY
SETTINGS ttl_only_drop_parts = 1,
         non_replicated_deduplication_window = 1000;

-- The 1h view first (it reads the 1m table), then the 1m view (raw table), as in V001.
CREATE MATERIALIZED VIEW IF NOT EXISTS {db}.{p}dbm_query_stat_1h_mv TO {db}.{p}dbm_query_stat_1h
SQL SECURITY DEFINER AS {rollup:dbm_query_stat_1h};

CREATE MATERIALIZED VIEW IF NOT EXISTS {db}.{p}dbm_query_stat_1m_mv TO {db}.{p}dbm_query_stat_1m
SQL SECURITY DEFINER AS {rollup:dbm_query_stat_1m};

-- dbm_procedure_stat: the increase of the cumulative statistics of stored procedures, functions and
-- triggers as whole modules per poll window (SQL Server sys.dm_exec_procedure_stats, docs/21
-- section 1 "저장 프로시저 묶음"), kept apart from dbm_query_stat because a module's time includes the
-- time of its statements. The module is named by database, schema and name (object names, not
-- texts); module_type is the engine's type code (P, PC, X, FN, TR). present as in dbm_query_stat.

CREATE TABLE IF NOT EXISTS {db}.{p}dbm_procedure_stat
(
    entity_id          UInt64,
    ts                 DateTime('UTC') CODEC(DoubleDelta, ZSTD(1)),
    database           LowCardinality(String),
    schema_name        LowCardinality(String),
    name               String,
    module_type        LowCardinality(String),
    calls              UInt64,
    total_time_ms      Float64,
    present            UInt64,
    worker_time_ms     Float64,
    logical_reads      Float64,
    physical_reads     Float64,
    logical_writes     Float64,
    spills             Float64
)
ENGINE = MergeTree
PARTITION BY toDate(ts)
ORDER BY (entity_id, ts, database, schema_name, name)
TTL ts + INTERVAL 15 DAY
SETTINGS ttl_only_drop_parts = 1,
         non_replicated_deduplication_window = 1000;

-- dbm_activity: the session samples of the activity snapshots (docs/21 sections 3.1 and 3.4, every
-- 10 s). kind 'snapshot' is one marker row per snapshot (session_id '') whose counters hold the
-- snapshot totals (sessions, active, blocked, idle in transaction), so that an empty snapshot (no
-- active session) still counts in the load (average active sessions = active samples / snapshots)
-- and the snapshot list of the activity tab; kind 'session' is one sampled session. user,
-- application and client_addr are operational identifiers (02 data classification); client_addr
-- follows the IP collection mode of the server (off: empty, masked: last octet or last 80 bits
-- zero, full). query_signature: the masked statement's signature (dbm_query_text in PostgreSQL),
-- 0 when the session ran nothing known. Elapsed times are relative to the snapshot time in
-- milliseconds, -1 when unknown. blocked_by: the sessions this one waits for; blocking_count: the
-- sessions waiting for this one directly; root_blocker: blocks others and waits for nobody (or is
-- the smallest id of a wait cycle).

CREATE TABLE IF NOT EXISTS {db}.{p}dbm_activity
(
    entity_id               UInt64,
    ts                      DateTime('UTC') CODEC(DoubleDelta, ZSTD(1)),
    kind                    Enum8('session' = 1, 'snapshot' = 2),
    session_id              String,
    database                LowCardinality(String),
    user                    LowCardinality(String),
    application             LowCardinality(String),
    client_addr             String,
    state                   Enum8('active' = 1, 'idle_in_transaction' = 2, 'idle' = 3, 'other' = 4),
    background              UInt8,
    wait_group              Enum8('none' = 0, 'cpu' = 1, 'io' = 2, 'lock' = 3, 'commit_log' = 4,
                                  'network' = 5, 'other' = 6),
    wait_event              LowCardinality(String),
    query_signature         UInt64,
    source_id               String,
    text_truncated          UInt8,
    statement_elapsed_ms    Int64,
    transaction_elapsed_ms  Int64,
    state_elapsed_ms        Int64,
    blocked_by              Array(String),
    blocking_count          UInt32,
    root_blocker            UInt8,
    sessions                UInt32,
    active                  UInt32,
    blocked                 UInt32,
    idle_in_transaction     UInt32,
    truncated               UInt8
)
ENGINE = MergeTree
PARTITION BY toDate(ts)
ORDER BY (entity_id, ts, kind, session_id)
TTL ts + INTERVAL 15 DAY
SETTINGS ttl_only_drop_parts = 1,
         non_replicated_deduplication_window = 1000;

-- dbm_plan: one execution plan per query signature and plan signature (docs/21 sections 2 and 3.1):
-- the masked plan document (literals of conditions replaced by ?, docs/21 section 6) and its root
-- cost and row estimate as last seen. ReplacingMergeTree on last_seen: the latest observation wins;
-- queries read argMax(..., last_seen) since a plan seen in two months has a row in each partition.
-- plan_signature = xxh3_64 of the engine's plan hash when it has one (SQL Server query_plan_hash,
-- Oracle plan_hash_value), else of the plan's structure (node kinds, objects and index names; no
-- costs or row counts). total_cost and estimated_rows NaN when the plan does not say.

CREATE TABLE IF NOT EXISTS {db}.{p}dbm_plan
(
    entity_id         UInt64,
    query_signature   UInt64,
    plan_signature    UInt64,
    last_seen         DateTime('UTC'),
    format            LowCardinality(String),
    plan              String CODEC(ZSTD(3)),
    vendor_plan_hash  String,
    total_cost        Float64,
    estimated_rows    Float64
)
ENGINE = ReplacingMergeTree(last_seen)
PARTITION BY toYYYYMM(last_seen)
ORDER BY (entity_id, query_signature, plan_signature)
TTL last_seen + INTERVAL 30 DAY;

-- dbm_plan_sample: one row per plan observation the core accepted (at most 60 per query and 15 per
-- plan an hour, docs/21 section 2): first and last seen, sample counts and the cost over time of
-- each plan, and the relative cost of the plans of a query.

CREATE TABLE IF NOT EXISTS {db}.{p}dbm_plan_sample
(
    entity_id         UInt64,
    query_signature   UInt64,
    plan_signature    UInt64,
    ts                DateTime('UTC') CODEC(DoubleDelta, ZSTD(1)),
    total_cost        Float64,
    estimated_rows    Float64
)
ENGINE = MergeTree
PARTITION BY toDate(ts)
ORDER BY (entity_id, query_signature, plan_signature, ts)
TTL ts + INTERVAL 30 DAY
SETTINGS ttl_only_drop_parts = 1,
         non_replicated_deduplication_window = 1000;

-- dbm_deadlock: one row per deadlock report (docs/21 sections 1 and 2; SQL Server system_health
-- extended events, read again every 600 s, so the same report arrives several times): keyed by the
-- engine's report id, ReplacingMergeTree drops the repeats (the core also remembers the ids it
-- wrote). The processes are parallel arrays; p_signature is the signature of each masked statement
-- (dbm_query_text). report: the engine's report with every statement text and literal masked, at
-- most 64 KiB (report_truncated when cut).

CREATE TABLE IF NOT EXISTS {db}.{p}dbm_deadlock
(
    entity_id         UInt64,
    ts                DateTime64(3, 'UTC'),
    deadlock_id       String,
    victim_session    String,
    p_session         Array(String),
    p_victim          Array(UInt8),
    p_database        Array(String),
    p_user            Array(String),
    p_application     Array(String),
    p_wait_resource   Array(String),
    p_lock_mode       Array(String),
    p_signature       Array(UInt64),
    report            String CODEC(ZSTD(3)),
    report_truncated  UInt8
)
ENGINE = ReplacingMergeTree
PARTITION BY toDate(ts)
ORDER BY (entity_id, ts, deadlock_id)
TTL toDateTime(ts) + INTERVAL 30 DAY
SETTINGS ttl_only_drop_parts = 1;
