-- SPDX-License-Identifier: Apache-2.0
--
-- DBM sessions and locks history (docs/26 sections 2.1.5 and 2.2, ADR-0011 C-326): the snapshot
-- of [from, to) with the most blocked sessions, the latest of equals (a range without blocking
-- gives its latest snapshot).
-- @tables dbm_activity
SELECT ts, sessions, active, blocked, idle_in_transaction, truncated
FROM {db}.{p}dbm_activity
WHERE entity_id = {entity:UInt64} AND kind = 'snapshot'
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
ORDER BY blocked DESC, ts DESC
LIMIT 1
