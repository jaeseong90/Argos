# Oracle collector (DBM)

The database monitoring collector for Oracle Database 11g Release 2 to 23ai (ADR-0011 C-306,
docs/21). It runs in the server's integration runner over the target's single read-only
monitoring connection, with fixed SQL only, and hands its results to the DBM core (`DbmSink`) and
the metric store (`MetricSink`). Self-hosted databases (non-CDB, CDB root, pluggable database) and
Amazon RDS for Oracle. The driver (ojdbc) is not shipped: the operator puts the jar in the driver
directory (docs/21 section 5.3).

**Licensed options are never touched (C-298).** The collectors read only base views granted one by
one: no Active Session History, no AWR (`DBA_HIST_*`), no SQL Monitor, no metric views
(`V$SYSMETRIC` ...), no `DBMS_*` package, no `SELECT_CATALOG_ROLE` or `SELECT ANY DICTIONARY`.
`OracleViews` holds the allow list; `OracleViewAllowListTest` (archTest, T-SEC-112) checks every
statement of `OracleSql` against it and that no other class of the package builds Oracle SQL.

## Items

| Item | Interval (minimum) | What it reads | What it produces |
|---|---|---|---|
| `oracle_query_metrics` | 60 s (30 s) | `V$SQLSTATS` (rows active within twice the time since the last poll, at least 5 minutes, at most 10,000 by elapsed time), `V$INSTANCE` | one row per statement and plan (`sourceId` = `sql_id:plan_hash_value`, `:con_id` on 12c and later): executions, elapsed time, rows processed, CPU, buffer gets, disk reads, fetches, parse calls, user IO, application (row locks), concurrency, cluster and PL/SQL times, physical read and write bytes, direct writes; texts (`SQL_FULLTEXT`) only for the statements the core asks for (at most 1,000 per poll, cut at 16,384 characters); the instance start as the reset time |
| `oracle_activity` | 10 s (5 s) | `V$SESSION`, `V$SQL`, `V$TRANSACTION` | its own samples (not ASH): user sessions in a call, sessions idle in a transaction (with its start), every blocker (also a background process); session id `SID,SERIAL#`, wait group from the wait class and event, blocker, the current (or previous) statement's text and statistics key; at most 1,000 sessions |
| `oracle_plans` | 60 s (30 s) | `V$SQLSTATS`, `V$SQL_PLAN` | the plan the statement ran with (never `EXPLAIN PLAN` or `DBMS_XPLAN`) as a JSON array of `V$SQL_PLAN` rows (`ORACLE_ROWS_JSON`), plan hash, root cost and cardinality; at most 10 per run, 1 per second, only those the core wants |
| `oracle_metrics` | 15 s (10 s) | `V$SYSSTAT`, `V$SYSTEM_WAIT_CLASS`, `V$RESOURCE_LIMIT`, `V$SESSION`, `V$INSTANCE`, `V$DATABASE`, `V$SGA`, `V$PGASTAT`, `DBA_TABLESPACE_USAGE_METRICS`, `V$DATAGUARD_STATS` | `oracle_*` counters and gauges (commits, rollbacks, reads, writes, executions, parses, redo, sorts, CPU and DB time, deadlocks, enqueue waits, logons, network bytes, buffer cache hit ratio, wait time per class, sessions and processes against their limits, active, blocked and idle-in-transaction sessions, uptime, open mode, SGA, PGA, the 50 fullest tablespaces, Data Guard lag) and the common `db_connections_used`, `db_connections_max`, `db_connection_usage`, `db_deadlocks`, `db_replication_lag_seconds`; a pluggable database shows no `V$RESOURCE_LIMIT` rows, so there the sessions of `V$SESSION` count against the `SESSIONS` parameter; a group whose view is not granted is skipped (`skipped_groups`) |
| `oracle_settings` | 10 min (60 s) | `V$PARAMETER`, `V$SPPARAMETER` | every parameter (displayed value; source `default`, `alter_system` or `parameter_file`; the default from `DEFAULT_VALUE` on 12.2 and later; a static parameter whose server parameter file value differs is pending a restart) |
| `oracle_indexes` | 1 h (5 min) | `DBA_INDEXES`, `DBA_IND_COLUMNS`, `DBA_CONSTRAINTS` (else the `ALL_*` views); 12.2 and later `DBA_INDEX_USAGE`, `V$INDEX_USAGE_INFO`, `V$INSTANCE` | the indexes of the non-Oracle-maintained schemas (key columns, unique, primary, size from leaf blocks); at most 5,000; use counts from index usage tracking (below) |

Oracle has no deadlock report outside trace files: deadlocks show as `db_deadlocks`
(`enqueue deadlocks`), not as `DbmSink.deadlocks` reports.

The fact `db_role` of `oracle_metrics` is `V$DATABASE.DATABASE_ROLE` in lower case with
underscores: `primary`, `physical_standby`, `logical_standby`, `snapshot_standby`, `far_sync`.

### Index use (index usage tracking)

From 12.2 the database tracks index use by itself (index usage tracking: on by default, sampled
by default, flushed to `DBA_INDEX_USAGE` every 15 minutes). It is part of the database, not of a
pack: the Licensing Information User Manual lists the views and packages of the Diagnostics Pack
and the Tuning Pack, and neither `DBA_INDEX_USAGE` nor `V$INDEX_USAGE_INFO` is on those lists
([19c Licensing Information](https://docs.oracle.com/en/database/oracle/oracle-database/19/dblic/Licensing-Information.html),
[DBA_INDEX_USAGE](https://docs.oracle.com/en/database/oracle/oracle-database/19/refrn/DBA_INDEX_USAGE.html),
[V$INDEX_USAGE_INFO](https://docs.oracle.com/en/database/oracle/oracle-database/19/refrn/V-INDEX_USAGE_INFO.html)).
Both views are on the allow list and in the setup SQL for 12.2 and later (SYSDBA `GRANT SELECT ON
SYS.DBA_INDEX_USAGE`, `SYS.V_$INDEX_USAGE_INFO`; RDS `grant_sys_object`).

`IndexInfo.scans` is `TOTAL_ACCESS_COUNT` of the index's row. An index without a row is unused (0)
only when its absence means something: tracking is on (`INDEX_STATS_ENABLED`) and the instance has
been up 7 days or more (the counts live in memory until the flush and restart with the instance)
and the list was not cut at 5,000 rows; otherwise its use is unknown (null), so a young instance
never yields an unused index recommendation. Sampled tracking can miss a rarely used index; the
fact `index_usage_collection` (`sampled` or `all`) says which mode the database uses. Facts:
`index_usage` (`tracked`, `tracking_too_short`, `tracking_off`, or `oracle_index_usage_unavailable`
before 12.2 or without the grants), `index_usage_rows`, `index_usage_truncated`. The collector never
runs `ALTER INDEX ... MONITORING USAGE` (a change on the target).

## Driver and character sets

- The operator's driver directory holds the drivers (docs/21 section 5.3): ojdbc11 23.x for 19c
  and later, ojdbc8 19.x for 11.2 to 18 (Oracle's support matrix). The runner picks the newest jar
  that supports the server version; with only ojdbc11 23.x it still connects to older servers
  (outside Oracle's matrix): the tests run ojdbc11 23.7 against XE 11.2 and 18 as well.
- `orai18n.jar` is not needed by the collectors. The thin driver converts every database character
  set (Korean `KO16MSWIN949` and `KO16KSC5601` included) for `CHAR`, `VARCHAR2` and `CLOB` columns
  read directly; `orai18n.jar` is needed only for character data inside object or collection
  types, which the collectors never read. An `orai18n.jar` placed in the directory anyway is loaded
  together with the ojdbc jars of the same major version.

## Version capability table

| Capability | 11.2 | 12.1 | 12.2 | 18 | 19 | 21 | 23ai |
|---|---|---|---|---|---|---|---|
| Containers (`CON_ID`, `V$CONTAINERS`) | no | yes | = | = | = | = | = |
| Parameter defaults (`V$PARAMETER.DEFAULT_VALUE`) | no | no | yes | = | = | = | = |
| Full version (`VERSION_FULL`) | no | no | no | yes | = | = | = |
| Index use (`DBA_INDEX_USAGE`, `V$INDEX_USAGE_INFO`) | no (`oracle_index_usage_unavailable`) | no | yes | = | = | = | = |
| Common user `C##...` from the root (`CONTAINER_DATA = ALL`) | no | yes | = | = | = | = | = |
| Profile limits enforced | `RESOURCE_LIMIT = TRUE` needed | default on | = | = | = | = | = |
| Allowed views, server-side timeouts | = | = | = | = | = | = | = |

Columns and views are found at run time (the probe reads `ALL_VIEWS` and `ALL_TAB_COLUMNS`), not by
version number. `=` means as in the previous column. Tested on Free 23ai, XE 21, XE 18 and XE 11.2
(gvenzl images); 19c and RDS only against a real database (`DbmExternalTargetsIT`,
`ARGOS_TEST_ORACLE_*`, a person runs it).

## Privileges, reasons and fixes

The setup SQL (`OracleInstallSql`, `GET /api/v1/admin/integrations/install-sql?vendor=oracle`) is
written for the version and the variant and runs as `SYS AS SYSDBA`: only SYS can grant its `V_$` and
`DBA_` views (a DBA gets ORA-01031; `GRANT ANY OBJECT PRIVILEGE` does not reach SYS objects). A local
account (in the pluggable database or non-CDB):

```sql
CREATE PROFILE ARGOS_MONITOR LIMIT SESSIONS_PER_USER 5 CPU_PER_CALL 3000
  LOGICAL_READS_PER_CALL 10000000 FAILED_LOGIN_ATTEMPTS 10;
CREATE USER ARGOS_MONITOR IDENTIFIED BY "<password>" PROFILE ARGOS_MONITOR;
GRANT CREATE SESSION TO ARGOS_MONITOR;
GRANT SELECT ON SYS.V_$SQLSTATS TO ARGOS_MONITOR;   -- one GRANT per allowed view
...
GRANT SELECT ON SYS.DBA_INDEXES TO ARGOS_MONITOR;
```

A name starting with `C##` makes a common user granted with `CONTAINER = ALL` and `ALTER USER ...
SET CONTAINER_DATA = ALL CONTAINER = CURRENT` (one target for every PDB, from the root). On RDS
the grants are `EXEC rdsadmin.rdsadmin_util.grant_sys_object('V_$SQLSTATS', 'ARGOS_MONITOR',
'SELECT');`. The account has no role and only `CREATE SESSION`; it reads no application row.

| Reason | When | Fix (in the hint) |
|---|---|---|
| `oracle_view_access_missing` | a view the item needs is not granted (the hint names them) | the GRANT (or the RDS `grant_sys_object`) for each named view |
| `oracle_timed_statistics_off` | `TIMED_STATISTICS = FALSE`: no elapsed or CPU time | `ALTER SYSTEM SET timed_statistics = TRUE;` |
| `oracle_index_scope_limited` | no `DBA_INDEXES`, `DBA_IND_COLUMNS` or `DBA_CONSTRAINTS`: only the tables the account may access | the dictionary step of the setup SQL |
| `privilege_missing` | a grant was revoked since the last check (ORA-00942, ORA-01031) | the GRANT named in the hint |
| `query_stats_truncated`, `metrics_partial`, `collection_throttled` | more than 10,000 statements; a metric group could not be read (the others are kept); the 1% cost budget made the interval longer | as the hint says |

The probe also lists roles and privileges beyond what the collectors need (`DBA`,
`SELECT ANY DICTIONARY`, `SELECT_CATALOG_ROLE` ...) so the connection page can ask to remove them.

## Protecting the target

- One connection per target (the runner's), read-only work only, read timeout from the runner,
  and the profile caps sessions, CPU and logical reads per call on the server side.
- Fixed statements only (`FixedSql` constants in `OracleSql`), row caps on every statement, text
  caps (16,384 characters, session texts 4,096, 1,000 plan rows).
- At most 1% of the target's time: the statements of a target are timed and, over 3 s in any
  5 minutes, the items stretch their interval (up to 8 times) and report `collection_throttled`.
- `V$SQLSTATS` instead of `V$SQL` for the statement list (no library cache latch for the scan).
- The shared pool keeps `CREATE USER ... IDENTIFIED BY ...` as written: the password of `IDENTIFIED
  BY` (and the old one of `REPLACE`) is replaced by `****` in every text before it leaves the
  collector. The core masks all other literals (docs/21 section 6).

## Restarts

When the database stops, the old session's next statement fails as a broken connection (or, when
nothing reaches the client, times out and the session fails the runner's one-second validity check
before the next run) and the runner reconnects after its backoff (5 s, doubling up to 5 minutes); a
connection while it is down fails at connect, without the password in the reason. Counters read
lower than before give no increase (never a negative one), uptime starts again, and the index use
counts not yet flushed are gone (one more reason for the 7-day rule above). `OracleCollectorIT`
T-SV-437 stops and starts the container to check this.

## Tests

- Unit: `OracleCollectorUnitTest` (T-SV-254 to T-SV-257, T-SV-432b, T-SV-434a, T-SEC-113b,
  T-SEC-114b); archTest `OracleViewAllowListTest` (T-SEC-112a to T-SEC-112c).
- Integration: `OracleCollectorIT` (T-SV-270 to T-SV-276, T-SV-432d, T-SV-434b, T-SV-437,
  T-SEC-111, T-SEC-113) on the
  digest-pinned gvenzl images: Free 23ai by default, `-Pdbm.oracle.versions=all` for 23ai, XE 21, XE 18
  and XE 11 (3 to 4 GiB per container, one at a time; ojdbc11 from the Gradle task
  `itOracleDrivers`, dev-only):

  ```
  ./gradlew :server:integrationTest --tests '*OracleCollectorIT*' [-Pdbm.oracle.versions=all]
  ```
