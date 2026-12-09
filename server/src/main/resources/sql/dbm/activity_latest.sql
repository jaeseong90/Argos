-- SPDX-License-Identifier: Apache-2.0
--
-- DBM activity (docs/21 section 8, ADR-0011 C-306): the time of the latest snapshot at or before
-- {at} and not before {since} (0 when there is none).
-- @tables dbm_activity
SELECT max(ts) AS latest, count() AS n
FROM {db}.{p}dbm_activity
WHERE entity_id = {entity:UInt64} AND kind = 'snapshot'
  AND ts >= {since:DateTime('UTC')} AND ts <= {at:DateTime('UTC')}
