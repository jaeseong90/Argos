-- SPDX-License-Identifier: Apache-2.0
--
-- DBM blocking history of one query (docs/26 section 2.3, ADR-0011 C-326): the session rows in
-- [from, to) that ran the query while blocked by another session or while blocking others, latest
-- first.
-- @tables dbm_activity
SELECT ts, session_id, blocked_by, blocking_count, root_blocker,
       statement_elapsed_ms, state_elapsed_ms, wait_event, toString(wait_group) AS wait_group
FROM {db}.{p}dbm_activity
WHERE entity_id = {entity:UInt64} AND kind = 'session' AND query_signature = {sig:UInt64}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
  AND (notEmpty(blocked_by) OR blocking_count > 0)
ORDER BY ts DESC, session_id
LIMIT {limit:UInt32}
