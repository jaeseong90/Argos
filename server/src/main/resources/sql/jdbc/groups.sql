-- SPDX-License-Identifier: Apache-2.0
--
-- JDBC resource issue groups (14 §4.8 jdbc-issues groups, ADR-0011 C-310): the JDBC_ISSUE steps of
-- profile_step (profiled transactions only: a sample) of the range, grouped by {by}: 1 kind, 2 kind
-- and statement or pool (name_id: the SQL of a statement, result set or fetch issue, else the pool)
-- and target, 3 kind and pool (connection issues; statement issues carry no pool), 4 kind and
-- service (from the transaction's xlog row). status is the kind (JdbcIssueKind), rows the count
-- (open statements, fetched rows), elapsed_ms the time the connection was held, stack the
-- acquisition stack when captured. The example is the newest step of the group.
-- @tables profile_step, xlog
SELECT p.status AS kind,
       if({by:UInt8} = 2 OR ({by:UInt8} = 3 AND p.status NOT IN (2, 3, 5)), p.name_id, toUInt64(0))
           AS name_key,
       if({by:UInt8} = 2, p.target_id, toUInt64(0)) AS db_key,
       if({by:UInt8} = 4, x.service_id, toUInt64(0)) AS service_key,
       any(p.target_id) AS any_db,
       count() AS cnt,
       uniqExact(p.tx_id) AS tx,
       min(p.ts) AS first_ts,
       max(p.ts) AS last_ts,
       max(p.elapsed_ms) AS max_held_ms,
       max(p.rows) AS max_rows,
       argMax(p.tx_id, (p.ts, p.tx_id)) AS example_tx,
       argMax(notEmpty(p.stack), (p.ts, p.tx_id)) AS has_stack
FROM {db}.{p}profile_step AS p
LEFT JOIN (
    SELECT tx_id, service_id
    FROM {db}.{p}xlog
    WHERE app_id = {app:UInt32}
      AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
      AND jdbc_issues != 0
      AND (length({instances:Array(UInt32)}) = 0 OR instance_id IN {instances:Array(UInt32)})
) AS x ON x.tx_id = p.tx_id
WHERE p.app_id = {app:UInt32}
  AND p.ts >= {from:DateTime64(3, 'UTC')} AND p.ts < {to:DateTime64(3, 'UTC')}
  AND p.type = 'JDBC_ISSUE'
  AND has({kinds:Array(UInt16)}, p.status)
  AND (length({instances:Array(UInt32)}) = 0 OR p.instance_id IN {instances:Array(UInt32)})
GROUP BY kind, name_key, db_key, service_key
ORDER BY cnt DESC, kind, name_key, db_key, service_key
LIMIT {limit:UInt32}
