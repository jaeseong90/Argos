-- SPDX-License-Identifier: Apache-2.0
--
-- DBM session detail (docs/26 section 2.3, ADR-0011 C-326): the rows of one session in [from, to),
-- oldest first (the same session in the snapshots around a sample).
-- @tables dbm_activity
SELECT ts, toString(kind) AS kind, session_id, database, user, application, client_addr,
       toString(state) AS state, background, toString(wait_group) AS wait_group, wait_event,
       query_signature AS s, text_truncated, statement_elapsed_ms, transaction_elapsed_ms,
       state_elapsed_ms, blocked_by, blocking_count, root_blocker
FROM {db}.{p}dbm_activity
WHERE entity_id = {entity:UInt64} AND kind = 'session' AND session_id = {session:String}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
ORDER BY ts
LIMIT {limit:UInt32}
