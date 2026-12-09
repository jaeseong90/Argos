-- SPDX-License-Identifier: Apache-2.0
--
-- DBM deadlock (docs/21 sections 1 and 2, SQL Server, ADR-0011 C-306): one report with its masked
-- document.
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
       anyLast(p_signature) AS p_signature,
       anyLast(report) AS report,
       max(report_truncated) AS report_truncated
FROM {db}.{p}dbm_deadlock
WHERE entity_id = {entity:UInt64} AND deadlock_id = {id:String}
  AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
GROUP BY id
LIMIT 1
