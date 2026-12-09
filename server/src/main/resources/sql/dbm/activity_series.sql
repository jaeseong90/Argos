-- SPDX-License-Identifier: Apache-2.0
--
-- DBM activity over time (docs/21 sections 3.4 and 8, ADR-0011 C-306): per bucket the snapshot
-- count, the active client sessions per wait group (load = count / snapshots), the summed
-- blocked sessions of the snapshot markers, the blocked samples and the longest wait of a
-- blocked session in milliseconds.
-- @tables dbm_activity
SELECT toStartOfInterval(ts, toIntervalSecond({step_seconds:UInt32})) AS b,
       countIf(kind = 'snapshot') AS snaps,
       countIf(kind = 'session' AND state = 'active' AND background = 0 AND wait_group IN ('none', 'cpu')) AS g_cpu,
       countIf(kind = 'session' AND state = 'active' AND background = 0 AND wait_group = 'io') AS g_io,
       countIf(kind = 'session' AND state = 'active' AND background = 0 AND wait_group = 'lock') AS g_lock,
       countIf(kind = 'session' AND state = 'active' AND background = 0 AND wait_group = 'commit_log') AS g_commit_log,
       countIf(kind = 'session' AND state = 'active' AND background = 0 AND wait_group = 'network') AS g_network,
       countIf(kind = 'session' AND state = 'active' AND background = 0 AND wait_group = 'other') AS g_other,
       sumIf(blocked, kind = 'snapshot') AS blocked_sum,
       countIf(kind = 'session' AND notEmpty(blocked_by)) AS blocked_samples,
       maxIf(if(state_elapsed_ms >= 0, state_elapsed_ms, statement_elapsed_ms), kind = 'session' AND notEmpty(blocked_by)) AS block_max_ms
FROM {db}.{p}dbm_activity
WHERE entity_id = {entity:UInt64}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY b
ORDER BY b
LIMIT {max_rows:UInt32}
