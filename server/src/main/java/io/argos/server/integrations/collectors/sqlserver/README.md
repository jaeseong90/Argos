# SQL Server collector (DBM)

The database monitoring collector for SQL Server 2012 to 2025 (ADR-0011 C-306, docs/21). It runs
in the server's integration runner over the target's single read-only monitoring connection, with
fixed SQL only, and hands its results to the DBM core (`DbmSink`) and the metric store
(`MetricSink`). Self-hosted servers (Windows and Linux) and Amazon RDS for SQL Server. Query
Store is not used: it is per database and off on many servers; the plan cache is.

## Items

| Item | Interval (minimum) | What it reads | What it produces |
|---|---|---|---|
| `sqlserver_query_metrics` | 60 s (30 s) | `sys.dm_exec_query_stats` (rows executed within twice the time since the last poll, at least 5 minutes, at most 10,000 by total time), `sys.dm_exec_sql_text`, `sys.dm_exec_procedure_stats`, `sys.dm_os_sys_info` | one row per statement of a cached plan (`sourceId` = query hash, a hash of the plan handle and the statement offset; `entrySince` = the plan's `creation_time`): calls, time, rows, CPU, logical and physical reads, logical writes, memory grant, spills; the module (`schema.name`) of a statement inside a procedure, function or trigger; the stored procedures as whole modules; texts only for the statements the core asks for (at most 1,000 per poll, cut at 16,384 characters); the instance start as the reset time |
| `sqlserver_activity` | 10 s (5 s) | `sys.dm_exec_sessions`, `sys.dm_exec_requests`, `sys.dm_exec_connections`, `sys.dm_os_waiting_tasks`, `sys.dm_tran_*` | user sessions running a request, sessions idle in an open transaction, and every blocker (also a system task); wait group and wait type, blockers (request and waiting tasks), transaction and statement start, the running statement (or the last batch of an idle session, cut at 4,096 characters) and its statistics key; at most 1,000 sessions |
| `sqlserver_plans` | 60 s (30 s) | running requests and the recent statements with the most CPU, `sys.dm_exec_text_query_plan` | the cached Showplan XML (never compiled or executed) with `query_plan_hash`, root cost and row estimate; at most 10 per run, 1 per second, 4 MiB each, only those the core wants |
| `sqlserver_deadlocks` | 10 min (60 s) | the ring buffer of the optional `argos_deadlocks` session of the setup SQL, else `system_health` (ring buffer, then event files) | each `xml_deadlock_report` once (`id` = `xe:<time µs>:<hash of the process ids>`): victim, per process session, database, login, application, wait resource, lock mode and input buffer, and the report document (≤ 1 MiB) for the core to mask; the XML is taken apart by the server's XQuery, the collector parses no XML |
| `sqlserver_metrics` | 15 s (10 s) | `sys.dm_os_performance_counters`, `sys.dm_os_sys_info`, `sys.databases`, `sys.dm_os_wait_stats`, `sys.dm_io_virtual_file_stats`, `msdb.dbo.backupset`, `sys.dm_hadr_*` | `sqlserver_*` gauges and counters (batches, compilations, connections, blocked processes, page life expectancy, buffer cache hit ratio, memory, locks, transactions, tempdb version store, per database state, size, log use and transactions, wait time per group, file IO and stalls, backup age, Always On queues, rates and lag) and the common `db_connections_used`, `db_connections_max`, `db_connection_usage`, `db_deadlocks`, `db_replication_lag_seconds`; per-database series for the first 25 databases |
| `sqlserver_settings` | 10 min (60 s) | `sys.configurations`, `sys.databases` | every configuration option (value in use; a configured value that differs is pending, with `pending_reconfigure` or `pending_restart`; documented defaults of the options a DBA reviews) and per database the options `database.<db>.<option>` (compatibility level, recovery model, snapshot isolation, auto close and shrink, page verify, statistics, target recovery time, delayed durability, Query Store) |
| `sqlserver_indexes` | 1 h (5 min) | `sys.indexes`, `sys.index_columns`, `sys.partitions`, `sys.allocation_units`, `sys.dm_db_index_usage_stats` (with the server state permission), `sys.dm_db_missing_index_*` | the indexes of the connected database (key columns, unique, primary, seeks + scans + lookups since start, size), at most 5,000; the optimizer's missing index suggestions of every database as facts (top 8) |

## Version capability table

| Capability | 2012 | 2014 | 2016 | 2017 | 2019 | 2022 | 2025 |
|---|---|---|---|---|---|---|---|
| Server state permission | `VIEW SERVER STATE` | = | = | = | = | `VIEW SERVER PERFORMANCE STATE` (the older one is accepted) | = |
| Login reaches every database | a user per database | `CONNECT ANY DATABASE` | = | = | = | = | = |
| Memory grant column | SP3 | SP2 | yes | = | = | = | = |
| Spills column | no | no | SP2 | yes | = | = | = |
| Availability group secondary lag | queues and rates | = | + `secondary_lag_seconds` | = | = | = | = |
| Database option `query_store` | no | no | yes | = | = | = | = |
| Deadlock source | `system_health` (ring buffer, event files) or `argos_deadlocks` | = | = | = | = | = | = |

Columns are found at run time (the probe looks at the catalog), not by version number. `=` means as
in the previous column. Tested on 2017, 2019, 2022 and 2025 (Linux containers); 2012 to 2016 only
against a real server (`DbmExternalTargetsIT`, `ARGOS_TEST_MSSQL_*`, a person runs it).

## Privileges, reasons and fixes

The setup SQL (`SqlServerInstallSql`, `GET /api/v1/admin/integrations/install-sql?vendor=sqlserver`)
is written for the server version and the variant (self-hosted, RDS):

```sql
USE [master];
CREATE LOGIN [argos_monitor] WITH PASSWORD = N'<password>', CHECK_POLICY = ON, DEFAULT_DATABASE = [master];
CREATE USER [argos_monitor] FOR LOGIN [argos_monitor];
GRANT VIEW SERVER PERFORMANCE STATE TO [argos_monitor];  -- before 2022: VIEW SERVER STATE
GRANT VIEW ANY DEFINITION TO [argos_monitor];
GRANT CONNECT ANY DATABASE TO [argos_monitor];             -- 2014 and later
USE [msdb];
CREATE USER [argos_monitor] FOR LOGIN [argos_monitor];
GRANT SELECT ON [dbo].[backupset] TO [argos_monitor];
-- optional: CREATE EVENT SESSION [argos_deadlocks] ... (xml_deadlock_report, 2 MB ring buffer)
```

The login reads no user table and changes nothing (no `sysadmin`, no `db_datareader`, no
`ALTER`/`CONTROL`). Without `VIEW SERVER STATE` SQL Server shows a login only its own session and
no statistics, without an error, so the probe checks the permission explicitly:

| Reason | When | Fix (in the hint) |
|---|---|---|
| `sqlserver_server_state_missing` | the login lacks the server state permission (query metrics, activity, plans and deadlocks unavailable; metrics and indexes partial) | `GRANT VIEW SERVER PERFORMANCE STATE TO [login];` (before 2022 `VIEW SERVER STATE`) |
| `sqlserver_definition_missing` | the catalog shows only objects the login has a permission on | `GRANT VIEW ANY DEFINITION TO [login];` |
| `sqlserver_xe_session_missing` | no extended event session with a readable target | the optional `argos_deadlocks` step, or start `system_health` |
| `privilege_missing` | a permission was revoked since the last check (error 229, 230, 297, 300) | the GRANT named in the hint |
| `query_stats_truncated`, `metrics_partial`, `collection_throttled` | more than 10,000 statements; a metric group could not be read (the others are kept); the 1% cost budget made the interval longer | as the hint says |

A missing permission never makes an item fail: it reports `warning` with the reason and keeps
what it can read; the runner reads the capabilities again after each connection and every hour.

## Protecting the target

- One connection per target (the runner's), read-only work only, lock timeout and statement
  timeout from the runner, every statement `OPTION (MAXDOP 1)` where it scans DMVs.
- Fixed statements only (`FixedSql` constants), row caps on every statement, text caps (16,384
  characters, session texts 4,096, plans 4 MiB, deadlock documents 1 MiB).
- At most 1% of the target's time: the statements of a target are timed and, over 3 s in any
  5 minutes, the items stretch their interval (up to 8 times) and report `collection_throttled`.
- Texts are read one `sys.dm_exec_sql_text` call per statement the core does not have yet, while a
  quarter of the item's time budget is left.
- Password and secret literals (`PASSWORD = '...'`, `OLD_PASSWORD`, `SECRET`) are replaced by
  `'****'` in every text before it leaves the collector (SQL Server already hides such statements
  in its views; this is the second line). The core masks all other literals (docs/21 section 6).

## Tests

- Unit: `SqlServerCollectorUnitTest` (T-SV-250 to T-SV-253, T-SEC-113a, T-SEC-114a).
- Integration: `SqlServerCollectorIT` (T-SV-260 to T-SV-267, T-SEC-111, T-SEC-113) on the
  digest-pinned Microsoft images: 2022 by default, `-Pdbm.mssql.versions=all` for 2017, 2019, 2022
  and 2025 (about 2 GiB per container, one at a time):

  ```
  ./gradlew :server:integrationTest --tests '*SqlServerCollectorIT*' [-Pdbm.mssql.versions=all]
  ```
