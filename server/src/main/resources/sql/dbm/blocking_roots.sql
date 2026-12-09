-- SPDX-License-Identifier: Apache-2.0
--
-- DBM blocking (docs/21 sections 1 and 8, ADR-0011 C-306): the root blockers in [from, to) per
-- session: samples, the most sessions blocked directly, the longest transaction (lock holding
-- time) in milliseconds, the last query, first and last seen.
-- @tables dbm_activity
SELECT session_id AS sid,
       anyLast(user) AS user,
       anyLast(application) AS application,
       argMax(query_signature, ts) AS s,
       count() AS samples,
       max(blocking_count) AS max_blocked,
       max(greatest(transaction_elapsed_ms, statement_elapsed_ms, state_elapsed_ms)) AS hold_ms,
       min(ts) AS first_seen,
       max(ts) AS last_seen
FROM {db}.{p}dbm_activity
WHERE entity_id = {entity:UInt64} AND kind = 'session' AND root_blocker = 1
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY sid
ORDER BY samples DESC, max_blocked DESC, sid
LIMIT {limit:UInt32}
