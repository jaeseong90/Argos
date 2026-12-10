-- SPDX-License-Identifier: Apache-2.0
--
-- Interface state changes (docs/26 section 3.1.3, ADR-0011 C-325): per interface of the devices in
-- {devices} the state events (if_state, CH V010) since {from}: the changes since {recent} (the
-- 24-hour flap count of the interface list) and the time of the last change and of the last down
-- transition.
-- @tables ndm_event
SELECT interface_entity_id AS i,
       countIf(ts >= {recent:DateTime64(3, 'UTC')}) AS changes,
       max(ts) AS last_change,
       maxIf(ts, to_state = 'down') AS last_down
FROM {db}.{p}ndm_event
WHERE ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
  AND device_entity_id IN {devices:Array(UInt64)}
  AND type = 'if_state' AND interface_entity_id != 0
GROUP BY i
LIMIT {limit:UInt32}
