# PostgreSQL collector (DBM)

The database monitoring collector for PostgreSQL 9.6 to 18 (ADR-0011 C-306, docs/21). It runs in
the server's integration runner over the target's single read-only monitoring connection, with
fixed SQL only, and hands its results to the DBM core (`DbmSink`) and the metric store
(`MetricSink`). Self-hosted servers, Amazon RDS for PostgreSQL and Amazon Aurora PostgreSQL.

## Items

| Item | Interval (minimum) | What it reads | What it produces |
|---|---|---|---|
| `pg_query_metrics` | 10 s (10 s) | `pg_stat_statements` (top 10,000 by execution time, top-level statements on 14+), `pg_stat_statements_info` (14+), `pg_stat_statements.max` | one row per statement, user and database (`sourceId` = `userid:dbid:queryid`): calls, time, rows, block, temp, I/O time, WAL and planning counters; normalized texts (at most 1,000 per poll, the rest on later polls, cut at 16,384 characters, password literals redacted); gauges `postgresql_pg_stat_statements_count`/`_max`, counter `_dealloc` |
| `pg_activity` | 10 s (5 s) | `pg_stat_activity` with `pg_blocking_pids()` (9.6: `argos.pg_stat_activity()`) | sessions that are not idle and idle blockers (at most 2,000, lock waiters first): state, wait event and group, blockers, times (moved by the measured clock skew when it is 1 s or more), statement text (cut as the server cut it), `sourceId` on 14+; activity gauges; without `pg_monitor` other users' sessions are only counted (`hidden_sessions`) |
| `pg_plans` | 30 s (10 s) | running statements of the connected database; on 16+ also the normalized texts of its top 20 statements | JSON plans from `argos.explain_statement(text)` (at most 1 per second, bursts of 5, plans over 256 KiB skipped, `GENERIC_PLAN` on 16+), total cost and estimated rows |
| `pg_metrics` | 15 s (10 s) | `pg_stat_database` (top 40 databases by transactions), sizes (every 5 min), connections, `pg_stat_bgwriter`/`pg_stat_checkpointer` (17+), `pg_stat_wal` (14+), `pg_ls_waldir()` (10+, every minute), replication (standbys, receiver, slots, Aurora replicas), `pg_locks`, `pg_stat_archiver`, `pg_stat_user_tables` (top 20 by dead rows, every minute) | `postgresql_*` metrics (below) and the common `db_*` metrics |
| `pg_settings` | 10 min (1 min) | `pg_settings` (the server value for settings the session changed) | every setting with unit, default, source and pending restart; secret values masked |
| `pg_indexes` | 1 h (10 min) | `pg_index`, `pg_stat_user_indexes`, `pg_class` of the connected database | at most 5,000 indexes: key columns, unique, primary, scans, size (`relpages` × block size) |

## Version capability table

| Capability | 9.6 | 10 | 11 | 12 | 13 | 14 | 15 | 16 | 17 | 18 |
|---|---|---|---|---|---|---|---|---|---|---|
| Account sees every session and statement | SECURITY DEFINER functions of the setup SQL | `pg_monitor` | = | = | = | = | = | = | = | = |
| Statement counters | `total_time`, blocks, I/O time | = | = | = | `total_exec_time`, WAL, planning | + top-level only, `pg_stat_statements_info` (reset time, evictions) | = | = | + `stats_since` (entry since), I/O time = shared + local | = |
| Eviction detection | view ≥ 95% of `pg_stat_statements.max` for 6 polls | = | = | = | = | `dealloc` grew for 6 polls | = | = | = | = |
| Session ↔ statement link (`sourceId`) | no | no | no | no | no | `query_id` | = | = | = | = |
| Background processes in activity | autovacuum only (from the text) | `backend_type` | = | = | = | = | = | = | = | = |
| Plans | running statements (with their literals) | = | = | = | = | = | = | + normalized texts (`EXPLAIN (GENERIC_PLAN)`) | = | = |
| EXPLAIN role reads tables | per-schema `GRANT SELECT` | = | = | = | = | `pg_read_all_data` | = | = | = | = |
| Checkpoint counters | `pg_stat_bgwriter` | = | = | = | = | = | = | = | `pg_stat_checkpointer` | = |
| WAL counters | LSN position only (`pg_xlog_*`) | LSN position (`pg_wal_*`), WAL files | = | = | = | `pg_stat_wal` | = | = | = | = |
| Session statistics (`sessions_*`) | no | no | no | no | no | yes | = | = | = | = |
| Checksum failures | no | no | no | yes | = | = | = | = | = | = |
| Per-standby lag | superuser only | `pg_monitor`, `write/flush/replay_lag` | = | = | = | = | = | = | = | = |
| INCLUDE columns kept out of index keys | (no INCLUDE) | (no INCLUDE) | `indnkeyatts` | = | = | = | = | = | = | = |
| Superuser-only settings visible | no | `pg_read_all_settings` | = | = | = | = | = | = | = | = |
| `primary_conninfo` as a setting (masked) | no | no | no | yes | = | = | = | = | = | = |
| PUBLIC may create in schema `public` | yes (documented limit) | = | = | = | = | = | no | = | = | = |

`=` means as in the previous column. Tested on 9.6, 12, 14, 16, 17 and 18 (official images); 10, 11,
13 and 15 follow from the release notes of the features above.

## Privileges, reasons and fixes

The setup SQL (`PostgresInstallSql`, `GET /api/v1/admin/integrations/install-sql?vendor=postgresql`)
is written for the server version and the variant (self-hosted, RDS, Aurora). Each item's `check`
reports what it can do and, when it cannot, the reason code and the exact SQL to run:

| Reason | When | Fix (in the hint) |
|---|---|---|
| `pg_stat_statements_missing` | the extension is not created in the connected database | `CREATE EXTENSION IF NOT EXISTS pg_stat_statements;` (and the preload) |
| `pg_stat_statements_not_loaded` | created but not in `shared_preload_libraries` | add it to `shared_preload_libraries` (parameter group on AWS), restart |
| `pg_stat_statements_not_in_path` / `pg_stat_statements_untrusted` | its functions are not where the account resolves them, or are owned by a non-superuser | install it in schema `public` as a superuser (or the master user) |
| `pg_stat_statements_evicting` | the view is full and discards statements | raise `pg_stat_statements.max` to 10000, restart |
| `pg_monitor_missing` | the account sees only its own sessions, statements and settings | `GRANT pg_monitor TO <account>;` (9.6: the setup's functions) |
| `pg_query_size_small` | `track_activity_query_size` < 4096: longer statements are cut and get no plan | `ALTER SYSTEM SET track_activity_query_size = 4096;` and restart (parameter group on AWS) |
| `pg_explain_function_missing` | no `argos.explain_statement(text)` | the EXPLAIN function step of the setup SQL |
| `pg_explain_function_unsafe` | it is owned by a superuser, not SECURITY DEFINER, has no fixed `search_path`, or PUBLIC may call it | the step again; the collector never calls such a function |
| `privilege_missing` | EXECUTE or SELECT was revoked | the GRANT named in the hint |
| `query_stats_truncated`, `metrics_partial`, `collection_throttled` | more than 10,000 statements; a metric group could not be read (the others are kept); the 1% cost budget made the interval longer | as the hint says |

A missing privilege never makes an item fail: it reports `warning` with the reason and keeps what
it can read; the runner reads the capabilities again after each connection and every hour.

## Protecting the target

- One connection per target (the runner's), read-only, `statement_timeout` 5 s, `lock_timeout`
  100 ms, no transactions; the account's role defaults repeat these limits so they hold for any
  client.
- Fixed statements only (`FixedSql` constants), row caps on every statement (10,000 statements,
  2,000 sessions, 5,000 indexes, 40 databases, 20 tables, 1,000 texts per poll), text caps (16,384
  characters, plans 256 KiB).
- At most 1% of the target's time: the statements of a target are timed and, over 3 s in any
  5 minutes, the items stretch their interval (up to 8 times) and report `collection_throttled`.
- A large `pg_stat_statements` (10,000 rows) is read in one statement within the item budget; texts
  are read only for the statements the core does not have yet, and wait for the next poll (fact
  `texts_late`) when less than 1 s of the run's budget is left or their read times out.
- The EXPLAIN function (owned by `argos_explain`, a role without login that can only read tables)
  plans and never runs. It reads the statement like the PostgreSQL lexer and refuses: more than one
  statement, anything but a plain `SELECT`/`WITH`/`VALUES`, `INSERT`/`UPDATE`/`DELETE`/`MERGE`/
  `INTO` (`SELECT ... FOR UPDATE` passes the check), any non-extension function or operator outside
  `pg_catalog` named in it, views over such functions, tables with row security, user casts, and
  sessions without `standard_conforming_strings`. Refusals are `SQLSTATE P0001` with
  `argos: refused (<reason>)`, never the statement.
- No logger, no raw statement in results or errors: results carry SQLSTATE codes and counts only.

## Aurora and RDS

- Detected from the server (`aurora_version()`, the `rds_superuser` role). The setup SQL is
  written for the master user (member of `rds_superuser`); preload and
  `track_activity_query_size` are set in the (cluster) parameter group.
- Aurora: register each instance endpoint. Replica lag and the writer/reader role come from
  `aurora_replica_status()` (fact `db_role`, `postgresql_aurora_replica_lag{server_id}`,
  `db_replication_lag_seconds` on a reader); `pg_stat_replication`, `pg_ls_waldir()` and the
  archiver are not used. Aurora wait events (`IO:XactSync` and others) are in the wait group table.
- RDS: as self-hosted except that there is no superuser and no `ALTER SYSTEM`.
- Real servers are tested only by people: `PostgresManagedIT` with `ARGOS_TEST_AURORA_PG_*` or
  `ARGOS_TEST_RDS_PG_*` (`_HOST`, `_PORT`, `_DATABASE`, `_USER`, `_PASSWORD`, `_TLS`).

## Metrics

Names follow the Datadog PostgreSQL integration with `.` written as `_` (C-290): Datadog
`postgresql.bgwriter.checkpoints_timed` is `postgresql_bgwriter_checkpoints_timed`. Counters are
written as increases since the previous poll (a database whose `stats_reset` moved, or a counter
that went down after a restart, starts a new baseline). Units: `1`, `s`, `ms`, `bytes`.

| Argos metric | Datadog metric | Kind | Unit | Labels | Source |
|---|---|---|---|---|---|
| `postgresql_connections` | `postgresql.connections` | gauge | 1 | `database` | `pg_stat_database.numbackends` |
| `postgresql_commits`, `postgresql_rollbacks` | `postgresql.commits`, `postgresql.rollbacks` | counter | 1 | `database` | `xact_commit`, `xact_rollback` |
| `postgresql_disk_read`, `postgresql_buffer_hit` | `postgresql.disk_read`, `postgresql.buffer_hit` | counter | 1 | `database` | `blks_read`, `blks_hit` |
| `postgresql_rows_returned`, `_fetched`, `_inserted`, `_updated`, `_deleted` | `postgresql.rows_*` | counter | 1 | `database` | `tup_*` |
| `postgresql_conflicts`, `postgresql_deadlocks` | `postgresql.conflicts`, `postgresql.deadlocks` | counter | 1 | `database` | `conflicts`, `deadlocks` |
| `postgresql_temp_files`, `postgresql_temp_bytes` | `postgresql.temp_files`, `postgresql.temp_bytes` | counter | 1, bytes | `database` | `temp_files`, `temp_bytes` |
| `postgresql_blk_read_time`, `postgresql_blk_write_time` | `postgresql.blk_read_time`, `postgresql.blk_write_time` | counter | ms | `database` | `blk_*_time` (with `track_io_timing`) |
| `postgresql_checksums_failures` | `postgresql.checksums.checksum_failures` | counter | 1 | `database` | `checksum_failures` (12+) |
| `postgresql_sessions_session_time`, `_active_time`, `_idle_in_transaction_time` | `postgresql.sessions.*` | counter | ms | `database` | 14+ |
| `postgresql_sessions_count`, `_abandoned`, `_fatal`, `_killed` | `postgresql.sessions.*` | counter | 1 | `database` | 14+ |
| `postgresql_before_xid_wraparound`, `postgresql_before_multixact_wraparound` | `postgresql.before_xid_wraparound` | gauge | 1 | `database` | `2^31 - age(datfrozenxid)`, `mxid_age(datminmxid)` |
| `postgresql_database_size` | `postgresql.database_size` | gauge | bytes | `database` | `pg_database_size()` (every 5 min) |
| `postgresql_databases` | (none) | gauge | 1 | | databases that allow connections |
| `postgresql_max_connections`, `postgresql_superuser_reserved_connections` | `postgresql.max_connections` | gauge | 1 | | settings |
| `postgresql_connections_total`, `postgresql_percent_usage_connections` | `postgresql.percent_usage_connections` | gauge | 1 | | client backends / `max_connections` |
| `postgresql_uptime` | (none) | gauge | s | | `pg_postmaster_start_time()` |
| `postgresql_bgwriter_checkpoints_timed`, `_checkpoints_requested`, `_buffers_checkpoint`, `_buffers_clean`, `_maxwritten_clean`, `_buffers_backend`, `_buffers_backend_fsync`, `_buffers_alloc` | `postgresql.bgwriter.*` | counter | 1 | | `pg_stat_bgwriter` (17+: `pg_stat_checkpointer`) |
| `postgresql_bgwriter_write_time`, `_sync_time` | `postgresql.bgwriter.write_time`, `.sync_time` | counter | ms | | as above |
| `postgresql_wal_records`, `_full_page_images`, `_bytes`, `_buffers_full` | `postgresql.wal.*` | counter | 1, bytes | | `pg_stat_wal` (14+; before: `_bytes` from the LSN on a primary) |
| `postgresql_wal_count`, `postgresql_wal_size` | `postgresql.wal_count`, `postgresql.wal_size` | gauge | 1, bytes | | `pg_ls_waldir()` (10+, `pg_monitor`, not Aurora) |
| `postgresql_replication_delay`, `_delay_bytes` | `postgresql.replication_delay`, `postgresql.replication_delay_bytes` | gauge | s, bytes | | standby: last replay time, receive − replay LSN |
| `postgresql_wal_receiver_connected`, `_last_msg_receipt_age` | `postgresql.wal_receiver.*` | gauge | 1, s | | `pg_stat_wal_receiver` |
| `postgresql_replication_standbys` | (none) | gauge | 1 | | `pg_stat_replication` rows |
| `postgresql_replication_replay_delay_bytes`, `_wal_write_lag`, `_wal_flush_lag`, `_wal_replay_lag` | `postgresql.replication.*` | gauge | bytes, s | `application_name` | primary: `pg_stat_replication` |
| `postgresql_replication_slot_active`, `_restart_delay_bytes`, `_xmin_age`, `_catalog_xmin_age` | `postgresql.replication_slot.*` | gauge | 1, bytes | `slot_name`, `slot_type` | `pg_replication_slots` |
| `postgresql_aurora_replicas`, `postgresql_aurora_replica_lag` | (none) | gauge | 1, s | `server_id` | `aurora_replica_status()` |
| `postgresql_locks` | `postgresql.locks` | gauge | 1 | `lock_mode`, `granted` | `pg_locks` |
| `postgresql_archiver_archived_count`, `_failed_count` | `postgresql.archiver.*` | counter | 1 | | `pg_stat_archiver` (not Aurora) |
| `postgresql_live_rows`, `postgresql_dead_rows` | `postgresql.live_rows`, `postgresql.dead_rows` | gauge | 1 | `database`, `schema`, `table` | `pg_stat_user_tables` (top 20 by dead rows, every minute) |
| `postgresql_last_vacuum_age`, `_last_autovacuum_age`, `_last_analyze_age`, `_last_autoanalyze_age` | `postgresql.last_*_age` | gauge | s | `database`, `schema`, `table` | as above |
| `postgresql_total_size` | `postgresql.total_size` | gauge | bytes | `database`, `schema`, `table` | `pg_total_relation_size()` |
| `postgresql_active_queries`, `postgresql_waiting_queries`, `postgresql_idle_in_transaction_sessions` | `postgresql.active_queries`, `postgresql.waiting_queries` | gauge | 1 | | `pg_activity` |
| `postgresql_activity_xact_start_age`, `postgresql_activity_backend_xmin_age` | `postgresql.activity.xact_start_age`, `.backend_xmin_age` | gauge | s, 1 | | `pg_activity` (oldest) |
| `postgresql_pg_stat_statements_count`, `_max`, `_dealloc` | `postgresql.pg_stat_statements.*` | gauge, counter | 1 | | `pg_query_metrics` |
| `db_connections_used`, `db_connections_max`, `db_connection_usage` | (Argos common) | gauge | 1 | | client backends, `max_connections`, used / max |
| `db_deadlocks` | (Argos common) | counter | 1 | | deadlocks of all databases |
| `db_replication_lag_seconds` | (Argos common) | gauge | s | | standby replay lag, Aurora reader lag |

Not collected (cost or meaning): table bloat estimates, per-index I/O, `pg_stat_io` (16+), per-function
statistics.

## Tests

- Unit (`:server:test`): `CollectorHelpersTest` (T-SV-190), `PostgresCollectorUnitTest`
  (T-SV-191 to T-SV-195).
- Real servers (`:server:integrationTest --tests 'io.argos.server.integrations.collectors.postgres.*'`,
  Docker): `PostgresCollectorIT` (T-SV-196 to T-SV-207, T-SEC-105 to T-SEC-107) on digest-pinned
  official images, 9.6, 17 and 18 by default, `-Pdbm.pg.versions=all` for 9.6, 12, 14, 16, 17 and
  18 (or a list); `PostgresManagedIT` (T-SV-208) only with the `ARGOS_TEST_*_PG_*` variables.
