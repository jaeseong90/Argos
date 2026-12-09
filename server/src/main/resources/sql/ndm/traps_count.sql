-- SPDX-License-Identifier: Apache-2.0
--
-- SNMP traps received in [from, to) for the network summary (docs/14 section 4.27 traps_1h, ADR-0011
-- C-307): the sum of repeat_count, which is 1 for a stored trap and the number of repeats for a
-- 60-second repeat summary row (flag dedup_summary, docs/24 section 8.6), so the result counts the
-- received notifications. Visibility as sql/ndm/traps.sql: all_devices = 1 for an administrator,
-- else only the devices of {devices}; unmatched rows (device_entity_id = 0) only with
-- with_unmatched = 1 (administrators).
-- @tables ndm_trap
SELECT toUInt64(sum(repeat_count)) AS traps
FROM {db}.{p}ndm_trap
WHERE ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
  AND ({all_devices:UInt8} = 1 OR device_entity_id IN {devices:Array(UInt64)})
  AND ({with_unmatched:UInt8} = 1 OR device_entity_id != 0)
