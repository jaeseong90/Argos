-- SPDX-License-Identifier: Apache-2.0
--
-- DBM activity (docs/21 section 8, ADR-0011 C-306): the snapshot markers in [from, to), the
-- latest first.
-- @tables dbm_activity
SELECT ts, sessions, active, blocked, idle_in_transaction, truncated
FROM {db}.{p}dbm_activity
WHERE entity_id = {entity:UInt64} AND kind = 'snapshot'
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
ORDER BY ts DESC
LIMIT {limit:UInt32}
