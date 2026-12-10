-- SPDX-License-Identifier: Apache-2.0
--
-- Network events across devices (docs/26 section 3.1.5, ADR-0011 C-325): the state events (CH
-- V010) of the devices in {devices} (the caller's visible devices after the device, site and room
-- filters; PD-5) in [from, to). The severity is derived: device_down and the down transition of a
-- critical interface ({crit_ifaces}) are critical; SNMP not responding, reboot, speed change,
-- engine id change, missing and other down transitions are warnings; the rest is info. crit = 1
-- keeps critical events and the events of critical interfaces. Empty arrays are no filter.
-- The count per device, most first.
-- @tables ndm_event
SELECT device_entity_id AS d, count() AS n
FROM (SELECT ts, device_entity_id, interface_entity_id, type, from_state, to_state, detail,
             multiIf(type = 'device_down', 'critical',
                       type = 'if_state' AND to_state = 'down'
                         AND has({crit_ifaces:Array(UInt64)}, interface_entity_id), 'critical',
                       type IN ('snmp_unresponsive', 'reboot', 'speed_change', 'engine_id_changed', 'missing')
                         OR (type = 'if_state' AND to_state = 'down'), 'warning',
                       'info') AS severity
      FROM {db}.{p}ndm_event
      WHERE ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
        AND device_entity_id IN {devices:Array(UInt64)})
WHERE (length({types:Array(String)}) = 0 OR type IN {types:Array(String)})
  AND (length({sev:Array(String)}) = 0 OR severity IN {sev:Array(String)})
  AND ({crit:UInt8} = 0 OR severity = 'critical' OR has({crit_ifaces:Array(UInt64)}, interface_entity_id))
GROUP BY d
ORDER BY n DESC, d
LIMIT {limit:UInt32}
