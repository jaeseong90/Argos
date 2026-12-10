-- SPDX-License-Identifier: Apache-2.0
--
-- DBM live sessions across databases (docs/26 section 2.1.2, ADR-0011 C-326): of the newest
-- snapshot of each database in [since, at], the active client statements running {long_ms} or
-- longer, longest first ({idle} = 0, docs/14 long_running), or the idle in transaction sessions with
-- the oldest transactions ({idle} = 1).
-- @tables dbm_activity
SELECT entity_id AS en, ts, session_id AS sid, database, user, application, client_addr AS client,
       toString(state) AS state, toString(wait_group) AS wait_group, wait_event,
       query_signature AS s, statement_elapsed_ms AS statement_ms,
       transaction_elapsed_ms AS transaction_ms, state_elapsed_ms AS state_ms,
       notEmpty(blocked_by) AS waiting
FROM {db}.{p}dbm_activity
WHERE entity_id IN {entities:Array(UInt64)} AND kind = 'session'
  AND ts >= {since:DateTime('UTC')} AND ts <= {at:DateTime('UTC')}
  AND (entity_id, ts) IN (
    SELECT entity_id, max(ts) FROM {db}.{p}dbm_activity
    WHERE entity_id IN {entities:Array(UInt64)} AND kind = 'snapshot'
      AND ts >= {since:DateTime('UTC')} AND ts <= {at:DateTime('UTC')}
    GROUP BY entity_id)
  AND if({idle:UInt8} = 1, state = 'idle_in_transaction',
         state = 'active' AND background = 0 AND statement_elapsed_ms >= {long_ms:UInt32})
ORDER BY if({idle:UInt8} = 1, transaction_elapsed_ms, statement_elapsed_ms) DESC, en, sid
LIMIT {limit:UInt32}
