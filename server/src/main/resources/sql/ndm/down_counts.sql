-- SPDX-License-Identifier: Apache-2.0
--
-- Device down events per device (docs/26 section 3.1.7, ADR-0011 C-325; the report's network
-- section): the device_down state events (CH V010) of the devices in {devices} in [from, to), most
-- first.
-- @tables ndm_event
SELECT device_entity_id AS d, count() AS n
FROM {db}.{p}ndm_event
WHERE ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
  AND device_entity_id IN {devices:Array(UInt64)}
  AND type = 'device_down'
GROUP BY d
ORDER BY n DESC, d
LIMIT {limit:UInt32}
