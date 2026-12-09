# MySQL collector (DBM)

The database monitoring collector for MySQL 5.6 to 9.x, 8.4 LTS included (ADR-0011 C-306,
docs/21). It runs in the server's integration runner over the target's single read-only
monitoring connection, with fixed SQL only, and hands its results to the DBM core (`DbmSink`) and
the metric store (`MetricSink`). Self-hosted servers, Amazon RDS for MySQL and Amazon Aurora MySQL.
MariaDB is outside the formal range: what works is in the table below, tested once on 11.4.

The JDBC driver, MySQL Connector/J, is GPL-2.0 with the Universal FOSS exception and never ships
with Argos: the operator puts it into the driver directory (`argos.integrations.driver-dir`).
Connector/J 8.0.x serves MySQL 5.6 and 5.7, 9.x serves 8.0 and later; with both in the directory
the runner picks by server version.

## Items

| Item | Interval (minimum) | What it reads | What it produces |
|---|---|---|---|
| `mysql_query_metrics` | 10 s (10 s) | `performance_schema.events_statements_summary_by_digest`: every row on the first poll, then the rows whose `LAST_SEEN` falls in the window since the previous poll (database clock, 15 s margin); `Uptime` | one row per schema and digest (`sourceId` = `schema:digest`): calls, time, errors, rows (sent + affected), first seen, and the counters lock time, rows sent, affected and examined, temporary tables and disk tables, sort rows and merge passes, no index and no good index used, full scans and joins, warnings, CPU time (8.0.28+); texts at most 1,000 per poll in batches of 50: the sample statement with its literals (8.0.3+, when the server kept it whole) or the digest text, cut at 16,384 characters, password literals redacted; server start as the statistics reset time; the NULL-digest row of a full table as the poll's overflow row; counter `mysql_digest_overflow_calls` |
| `mysql_activity` | 10 s (5 s) | `performance_schema.threads`, `events_statements_current`, `events_waits_current`, `session_connect_attrs`; `information_schema.INNODB_TRX`; on a lock wait `performance_schema.data_lock_waits` (8.0+) or `information_schema.INNODB_LOCK_WAITS` (5.6, 5.7, MariaDB); on a metadata lock wait `performance_schema.metadata_locks` | busy sessions and sessions idle in a transaction (at most 1,000): state, wait event and group, blockers (row locks and metadata locks), transaction and statement start, program name, client host, statement text (password literals redacted) and its digest (8.0+). Without the Performance Schema: `information_schema.PROCESSLIST` |
| `mysql_plans` | 1 min (30 s) | sample statements of the digests seen in the last hour (8.0.3+), else the recent statements of `events_statements_history` | JSON plans (`EXPLAIN FORMAT=JSON`) through the setup SQL's procedures `argos.explain_statement(schema, statement)` for the statements the core wants: one SELECT only, at most 1 per second with bursts of 5, at most 10 per run, a failed statement retried after an hour; total cost (`query_cost`, 5.7+); a plan in JSON format version 2 (8.3+, when `explain_json_format_version = 2` and a procedure without the version 1 step) gives the cost and row estimate of its root operation (`estimated_total_cost`, `estimated_rows`) |
| `mysql_metrics` | 15 s (10 s) | `SHOW GLOBAL STATUS`, a few global variables, `information_schema.INNODB_METRICS` (PROCESS), `SHOW REPLICA STATUS`/`SHOW SLAVE STATUS`, Aurora `information_schema.REPLICA_HOST_STATUS` | `mysql_*` metrics (below) and the common `db_connections_used`, `db_connections_max`, `db_connection_usage`, `db_deadlocks`, `db_replication_lag_seconds`; the fact `db_role` |
| `mysql_settings` | 10 min (1 min) | `SHOW GLOBAL VARIABLES`; 8.0+: `performance_schema.variables_info`, `persisted_variables` | every variable (at most 4,000); `init_connect`, `init_file`, `init_slave`/`init_replica` and names ending in a password word or holding secret, token or credential are listed without their value; 8.0+: source (`compiled`, `persisted`, `command_line`, ...) and pending restart (`SET PERSIST_ONLY` of a read-only variable) |
| `mysql_indexes` | 1 h (5 min) | `information_schema.STATISTICS` (with key part expressions on 8.0.13+), `performance_schema.table_io_waits_summary_by_index_usage`, `mysql.innodb_index_stats` (optional grant) | indexes of the application schemas (at most 10,000 key parts): key columns, unique, primary, scans since the server started, size in bytes |

Metrics of `mysql_metrics` (counters are reported as increases): connections, aborted clients and
connects, bytes received and sent, `mysql_commands{command=select|insert|update|delete|replace|commit|rollback}`,
queries, questions, slow queries, temporary tables and disk tables, full scans and joins, sort merge
passes, table lock waits, threads created, opened tables, `mysql_innodb_rows{operation}`, buffer pool
read requests, reads and waits for free pages, InnoDB data reads, writes and fsyncs, log waits and
bytes written, row lock waits and time, `mysql_performance_schema_digest_lost`, InnoDB deadlocks and
lock timeouts, history list length; gauges threads connected and running, open tables, prepared
statements, max used connections, uptime, buffer pool pages (total, free, dirty) and usage percent,
max connections, buffer pool size, read-only (`read_only` or `super_read_only`), replica lag, IO and
SQL thread state per channel, Aurora replica lag.

The fact `db_role` of `mysql_metrics` is the server's role: on Aurora `writer` (its own row of
`REPLICA_HOST_STATUS` has `SESSION_ID = 'MASTER_SESSION_ID'`) or `reader`; elsewhere `replica`
when `SHOW REPLICA STATUS` (or `SHOW SLAVE STATUS`) returns a row and `primary` when it returns
none. Without `REPLICATION CLIENT` (the status is not readable) the fact is absent.

`db_deadlocks` counts every deadlock on each version, from a different source:

- MySQL 8.0 and later: `INNODB_METRICS` `lock_deadlocks`.
- MySQL 5.6 and 5.7: `lock_deadlocks` misses the deadlocks whose victim is the transaction that
  closed the cycle (the usual case; seen in `MysqlCollectorIT`), so a poll also counts one when the
  time of "LATEST DETECTED DEADLOCK" in `SHOW ENGINE INNODB STATUS` changed. Only that time line is
  read; the rest of the output (the statements of the transactions) is dropped at once. Several
  missed deadlocks within one poll count as one: a lower bound.
- MariaDB: the `Innodb_deadlocks` status variable (its `INNODB_METRICS` has no `STATUS` column; the
  history list length comes from `Innodb_history_list_length`, lock timeouts are not reported).

`mysql_innodb_deadlocks` stays the server's own counter, gaps included.

## Version capability table

| Capability | 5.6 | 5.7 | 8.0 | 8.4 LTS | 9.x | MariaDB 11.4 (outside the range) |
|---|---|---|---|---|---|---|
| Driver (Connector/J) | 8.0.x (unverified by Oracle) | 8.0.x | 9.x | = | = | 9.x |
| Monitoring account | `GRANT USAGE ... WITH MAX_USER_CONNECTIONS 3` | `CREATE USER ... WITH MAX_USER_CONNECTIONS 3` | = (`caching_sha2_password`: TLS needed) | = | = | = (`BINLOG MONITOR`, `REPLICA MONITOR`) |
| Session limits set by Argos | JDBC timeout, `lock_wait_timeout`, `innodb_lock_wait_timeout`, read only | + `max_execution_time` | = | = | = | JDBC timeout, lock timeouts, read only |
| Statement statistics | digest table | = | + sample statement with literals (8.0.3), CPU time (8.0.28), percentiles (not passed on) | = | = | digest table (`performance_schema = ON` needed) |
| Statement texts | normalized digest text | = | sample statement | = | = | normalized digest text |
| Running sessions, waits | threads, current statement and wait (no nesting level: one row per thread) | + outermost statement of a stored program | + digest of the running statement | = | = | as 5.7 |
| Row lock blockers | `INNODB_LOCK_WAITS` | = | `data_lock_waits` | = | = | `INNODB_LOCK_WAITS` |
| Metadata lock blockers | no (`metadata_locks` from 5.7) | instrument turned on by the setup SQL | on by default | = | = | as 5.7 |
| Plans | `EXPLAIN FORMAT=JSON` without cost, recent statements of each session | + `query_cost` | + plans of sample statements | = (format version 2 also read: root `estimated_total_cost`, `estimated_rows`, operation nodes) | = (JSON format version 1, asked by the procedure: 9.x defaults to 2; version 2 read as in 8.4) | MariaDB JSON (different shape) |
| Deadlocks (`db_deadlocks`) | `lock_deadlocks` + latest deadlock time of `SHOW ENGINE INNODB STATUS` | = | `lock_deadlocks` | = | = | `Innodb_deadlocks` |
| Settings source and pending restart | no | no | `variables_info`, `persisted_variables` | = | = | no |
| Replica status | `SHOW SLAVE STATUS` | = | `SHOW REPLICA STATUS` from 8.0.22 | = | = | `SHOW REPLICA STATUS` from 10.5.1 |
| Statement text length | 1,024 bytes fixed | `performance_schema_max_sql_text_length` | = | = | = | = |

`=` means as in the previous column. Tested on 5.6, 5.7, 8.0, 8.4, 9.x and MariaDB 11.4 (official
images pinned by digest, `MysqlCollectorIT`); RDS and Aurora follow from their documentation and
need a human check (`REPLICA_HOST_STATUS`, `/rdsdbbin` detection).

## Privileges, reasons and fixes

The setup SQL (`MysqlInstallSql`, `GET /api/v1/admin/integrations/install-sql?vendor=mysql`) is
written for the server version and the variant (self-hosted, RDS, Aurora), with a purpose, who runs
it and the items that need it for each step:

1. The account, at most 3 connections. MySQL has no per-account session variables: Argos sets the
   timeouts and a read-only transaction on each session.
2. `PROCESS` and `REPLICATION CLIENT` on `*.*` (MariaDB 10.5.2+: `BINLOG MONITOR`,
   `REPLICA MONITOR`), `SELECT` on `performance_schema.*`. No SELECT on application tables.
3. The consumers (`UPDATE performance_schema.setup_consumers`, an administrator step; my.cnf lines in
   the notes, or an optional event on RDS and Aurora where they are lost at reboot).
4. Plans: a locked account `argos_explain` that may SELECT and SHOW VIEW in the listed schemas and run
   nothing; the router `argos.explain_statement(schema, statement)` (SQL SECURITY INVOKER) and in
   each schema `explain_statement(statement)` owned by `argos_explain` (on RDS and Aurora by the master
   user). Both refuse anything but one SELECT: semicolons, comments (versioned comments included),
   `INTO`, functions with side effects (`SLEEP`, `GET_LOCK`, `LOAD_FILE`, `NEXTVAL`, ...), stored
   functions, views and statements over 16,384 characters; the plan runs with a 1-second metadata
   lock timeout and nothing is executed. Views are refused because they run with their definer's
   rights: in `MysqlCollectorIT` an `EXPLAIN` of a view that calls a stored function ran the
   function on 5.6, 5.7 and MariaDB 11.4 (not on 8.0 and later). On MySQL the schema procedure first
   sets `explain_json_format_version = 1` (8.3+; MySQL 9.x writes version 2 by default, which the
   plan view does not read) through a prepared statement that servers without the variable skip, so
   a procedure made for 8.0 still gives version 1 after an upgrade to 9.x.
5. `REFERENCES` on each application schema (index definitions without access to the data) and,
   optionally, `SELECT` on `mysql.innodb_index_stats` (index sizes).

Each item's `check` reports what it can do and, when it cannot, the reason code and the SQL to run:

| Reason | When | Fix (in the hint) |
|---|---|---|
| `mysql_performance_schema_off` | `performance_schema` is OFF | `performance_schema = ON` in my.cnf (parameter group on AWS), restart |
| `mysql_consumer_disabled` | a consumer the item needs is off | the `UPDATE performance_schema.setup_consumers` statement and the my.cnf lines |
| `mysql_process_missing` | no PROCESS: other sessions' transactions, locks and InnoDB metrics are hidden without an error | `GRANT PROCESS ON *.* TO <account>;` |
| `mysql_explain_procedure_missing` | no procedure the account may run for a statement's schema | the plan steps of the setup SQL for that schema |
| `mysql_text_length_short` | `performance_schema_max_sql_text_length` < 4096: longer statements are cut and get no plan | the three length variables in my.cnf, restart |
| `mysql_metadata_hidden` | no index definitions visible but index usage exists | `GRANT REFERENCES ON <schema>.* TO <account>;` |
| `mysql_digest_table_full` | the digest table is full: new statement shapes are counted together | raise `performance_schema_digests_size`, or `TRUNCATE` the digest table |
| `privilege_missing` | a SELECT, PROCESS or EXECUTE was revoked while collecting | the GRANT named in the hint |
| `query_stats_truncated`, `metrics_partial`, `collection_throttled` | more than 10,000 statements; a metric group could not be read (the others are kept); the 1% cost budget made the interval longer | as the hint says |

## Restarts

When the server goes away, the old session's next statement fails as a broken connection (or, when
nothing reaches the client, times out and the session no longer answers the runner's one-second
validity check before the next run) and the runner reconnects after its backoff (5 s, doubling up to
5 minutes); a connection while the server is down fails at connect, without the password in the
reason. The items keep their state: the first counter reading after the restart is lower than the
last one, so it gives no increase (never a negative one), and the server start (`Uptime`) moves.
Performance Schema consumers are runtime settings: after a restart only the defaults are on
(`events_waits_current` is off) until the setup SQL's event `argos.enable_consumers` (every 10
minutes, `event_scheduler = ON`) or `my.cnf` turns them on again; until then the affected items
report `mysql_consumer_disabled`. `MysqlCollectorIT` T-SV-435 stops and starts the container to
check this.

## Target protection

- One connection per target with `MAX_USER_CONNECTIONS 3` on the account; the session runs a
  read-only transaction with `max_execution_time` 5 s (5.7.8+), `lock_wait_timeout` 5 s,
  `innodb_lock_wait_timeout` 5 s and a JDBC timeout of 5 s on every statement.
- Fixed statements only; row and text limits; the 1% cost budget (3 s in 5 minutes) stretches the
  interval up to 8 times.
- Statement texts and plans go to the core unmasked except for password literals (the core masks
  every literal); errors are reported as `MySQL error <code> (SQLSTATE <state>)`, never with the
  server's message; the package writes no log lines.
