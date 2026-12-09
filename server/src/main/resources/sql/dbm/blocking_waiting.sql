-- SPDX-License-Identifier: Apache-2.0
--
-- DBM blocking (docs/21 sections 1 and 8, ADR-0011 C-306): the queries that waited for a lock
-- held by another session in [from, to): samples and the longest wait in milliseconds.
-- @tables dbm_activity
SELECT query_signature AS s, count() AS samples, max(if(state_elapsed_ms >= 0, state_elapsed_ms, statement_elapsed_ms)) AS wait_ms
FROM {db}.{p}dbm_activity
WHERE entity_id = {entity:UInt64} AND kind = 'session' AND notEmpty(blocked_by)
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY s
ORDER BY samples DESC, s
LIMIT {limit:UInt32}
