-- SPDX-License-Identifier: Apache-2.0
--
-- DBM activity (docs/21 section 8, ADR-0011 C-306): the rows of one snapshot: the marker first,
-- then the sessions, root blockers and blockers first, then the longest running.
-- @tables dbm_activity
SELECT toString(kind) AS kind, session_id, database, user, application, client_addr, toString(state) AS state,
       background, toString(wait_group) AS wait_group, wait_event, query_signature AS s,
       text_truncated, statement_elapsed_ms, transaction_elapsed_ms, state_elapsed_ms,
       blocked_by, blocking_count, root_blocker,
       sessions, active, blocked, idle_in_transaction, truncated
FROM {db}.{p}dbm_activity
WHERE entity_id = {entity:UInt64} AND ts = {ts:DateTime('UTC')}
ORDER BY kind = 'snapshot' DESC, root_blocker DESC, blocking_count DESC,
         statement_elapsed_ms DESC, session_id
LIMIT {limit:UInt32}
