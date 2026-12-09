-- SPDX-License-Identifier: Apache-2.0
--
-- DBM database list (docs/21 section 8, ADR-0011 C-306): per database of the list the snapshot
-- count, the active client sessions per wait group (load = count / snapshots; an active
-- session without a wait is on CPU), and the summed sessions and blocked sessions of the
-- snapshot markers.
-- @tables dbm_activity
SELECT entity_id AS en,
       countIf(kind = 'snapshot') AS snaps,
       countIf(kind = 'session' AND state = 'active' AND background = 0 AND wait_group IN ('none', 'cpu')) AS g_cpu,
       countIf(kind = 'session' AND state = 'active' AND background = 0 AND wait_group = 'io') AS g_io,
       countIf(kind = 'session' AND state = 'active' AND background = 0 AND wait_group = 'lock') AS g_lock,
       countIf(kind = 'session' AND state = 'active' AND background = 0 AND wait_group = 'commit_log') AS g_commit_log,
       countIf(kind = 'session' AND state = 'active' AND background = 0 AND wait_group = 'network') AS g_network,
       countIf(kind = 'session' AND state = 'active' AND background = 0 AND wait_group = 'other') AS g_other,
       sumIf(sessions, kind = 'snapshot') AS sessions_sum,
       sumIf(blocked, kind = 'snapshot') AS blocked_sum
FROM {db}.{p}dbm_activity
WHERE entity_id IN {entities:Array(UInt64)}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY en
ORDER BY en
LIMIT {limit:UInt32}
