-- SPDX-License-Identifier: Apache-2.0
--
-- SNMP traps across devices (docs/26 section 3.1.5, ADR-0011 C-325): the stored notifications (CH
-- V009, one row per 60-second repeat summary) of the devices in {devices} (the caller's visible
-- devices after the device, site and room filters; PD-5) in [from, to); unmatched rows
-- (device_entity_id = 0) only with with_unmatched = 1 (administrators without a device filter).
-- crit = 1 keeps critical traps. Empty arrays are no filter.
-- The count of rows per device (0: unmatched), most first.
-- @tables ndm_trap
SELECT device_entity_id AS d, count() AS n
FROM {db}.{p}ndm_trap
WHERE ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
  AND (device_entity_id IN {devices:Array(UInt64)}
       OR ({with_unmatched:UInt8} = 1 AND device_entity_id = 0))
  AND (length({sev:Array(String)}) = 0 OR toString(severity) IN {sev:Array(String)})
  AND ({crit:UInt8} = 0 OR toString(severity) = 'critical')
GROUP BY d
ORDER BY n DESC, d
LIMIT {limit:UInt32}
