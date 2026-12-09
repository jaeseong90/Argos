-- SPDX-License-Identifier: Apache-2.0
--
-- DBM wait events (docs/21 section 8, ADR-0011 C-306): active client samples per wait group and
-- event in [from, to), most first (load = n / snapshots).
-- @tables dbm_activity
SELECT if(wait_group = 'none', 'cpu', toString(wait_group)) AS g, wait_event AS ev, count() AS n
FROM {db}.{p}dbm_activity
WHERE entity_id = {entity:UInt64}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
  AND kind = 'session' AND state = 'active' AND background = 0
GROUP BY g, ev
ORDER BY n DESC, g, ev
LIMIT {limit:UInt32}
