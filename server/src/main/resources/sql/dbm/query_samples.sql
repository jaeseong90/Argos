-- SPDX-License-Identifier: Apache-2.0
--
-- DBM query samples (docs/21 section 8, ADR-0011 C-306): the sampled sessions that ran one query
-- signature in [from, to), the latest first.
-- @tables dbm_activity
SELECT ts, session_id, database, user, application, client_addr, toString(state) AS state,
       background, toString(wait_group) AS wait_group, wait_event, query_signature AS s,
       text_truncated, statement_elapsed_ms, transaction_elapsed_ms, state_elapsed_ms,
       blocked_by, blocking_count, root_blocker
FROM {db}.{p}dbm_activity
WHERE entity_id = {entity:UInt64} AND kind = 'session' AND query_signature = {sig:UInt64}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
ORDER BY ts DESC, session_id
LIMIT {limit:UInt32}
