-- SPDX-License-Identifier: Apache-2.0
--
-- DBM changes and events across databases (docs/26 section 2.1.4, ADR-0011 C-326): the deadlock
-- reports of the databases in [from, to), latest first; a report read twice before the merge is
-- one row (GROUP BY entity, id).
-- @tables dbm_deadlock
SELECT entity_id AS en,
       deadlock_id AS id,
       max(ts) AS at,
       length(anyLast(p_session)) AS processes
FROM {db}.{p}dbm_deadlock
WHERE entity_id IN {entities:Array(UInt64)}
  AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
GROUP BY en, id
ORDER BY at DESC, en, id
LIMIT {limit:UInt32}
