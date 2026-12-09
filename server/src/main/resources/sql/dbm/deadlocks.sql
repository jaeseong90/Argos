-- SPDX-License-Identifier: Apache-2.0
--
-- DBM deadlocks (docs/21 sections 1 and 2, SQL Server, ADR-0011 C-306): the reports in [from, to),
-- latest first; a report read twice before the merge is one row (GROUP BY id).
-- @tables dbm_deadlock
SELECT deadlock_id AS id,
       max(ts) AS at,
       anyLast(victim_session) AS victim,
       anyLast(p_session) AS p_session,
       anyLast(p_victim) AS p_victim,
       anyLast(p_database) AS p_database,
       anyLast(p_user) AS p_user,
       anyLast(p_application) AS p_application,
       anyLast(p_wait_resource) AS p_wait_resource,
       anyLast(p_lock_mode) AS p_lock_mode,
       anyLast(p_signature) AS p_signature
FROM {db}.{p}dbm_deadlock
WHERE entity_id = {entity:UInt64}
  AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
GROUP BY id
ORDER BY at DESC, id
LIMIT {limit:UInt32}
