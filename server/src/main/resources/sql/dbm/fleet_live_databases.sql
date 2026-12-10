-- SPDX-License-Identifier: Apache-2.0
--
-- DBM live sessions across databases (docs/26 section 2.1.2, ADR-0011 C-326): per database its
-- newest snapshot in [since, at] and, of that snapshot, the marker's counts, the active client
-- sessions by statement elapsed time ({t1} {t2} {t3} milliseconds: below t1, below t2, below t3,
-- the rest), the sessions waiting on a lock (blocked by another or in the lock wait group), the
-- longest running statement, the longest wait of a blocked session and the idle in transaction
-- sessions with the longest of their transactions.
-- @tables dbm_activity
SELECT entity_id AS en,
       max(ts) AS snap_ts,
       sumIf(sessions, kind = 'snapshot') AS n_sessions,
       maxIf(truncated, kind = 'snapshot') AS n_truncated,
       countIf(kind = 'session' AND state = 'active' AND background = 0) AS n_active,
       countIf(kind = 'session' AND state = 'active' AND background = 0 AND statement_elapsed_ms < {t1:UInt32}) AS b0,
       countIf(kind = 'session' AND state = 'active' AND background = 0 AND statement_elapsed_ms >= {t1:UInt32} AND statement_elapsed_ms < {t2:UInt32}) AS b1,
       countIf(kind = 'session' AND state = 'active' AND background = 0 AND statement_elapsed_ms >= {t2:UInt32} AND statement_elapsed_ms < {t3:UInt32}) AS b2,
       countIf(kind = 'session' AND state = 'active' AND background = 0 AND statement_elapsed_ms >= {t3:UInt32}) AS b3,
       countIf(kind = 'session' AND (notEmpty(blocked_by) OR wait_group = 'lock')) AS lock_waits,
       maxIf(statement_elapsed_ms, kind = 'session' AND state = 'active' AND background = 0) AS longest_ms,
       maxIf(greatest(state_elapsed_ms, statement_elapsed_ms), kind = 'session' AND notEmpty(blocked_by)) AS longest_wait_ms,
       countIf(kind = 'session' AND state = 'idle_in_transaction') AS idle_in_tx,
       maxIf(transaction_elapsed_ms, kind = 'session' AND state = 'idle_in_transaction') AS idle_in_tx_ms
FROM {db}.{p}dbm_activity
WHERE entity_id IN {entities:Array(UInt64)}
  AND ts >= {since:DateTime('UTC')} AND ts <= {at:DateTime('UTC')}
  AND (entity_id, ts) IN (
    SELECT entity_id, max(ts) FROM {db}.{p}dbm_activity
    WHERE entity_id IN {entities:Array(UInt64)} AND kind = 'snapshot'
      AND ts >= {since:DateTime('UTC')} AND ts <= {at:DateTime('UTC')}
    GROUP BY entity_id)
GROUP BY en
ORDER BY en
LIMIT {limit:UInt32}
