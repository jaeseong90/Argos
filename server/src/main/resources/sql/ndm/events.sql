-- SPDX-License-Identifier: Apache-2.0
--
-- Network device state events (docs/24 section 9.3, CH V010, ADR-0011 C-307): one device's events in
-- [from, to), newest first; iface = 0 is every event of the device, else that interface's only.
-- @tables ndm_event
SELECT ts,
       interface_entity_id,
       type,
       from_state,
       to_state,
       detail
FROM {db}.{p}ndm_event
WHERE device_entity_id = {device:UInt64}
  AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
  AND ({iface:UInt64} = 0 OR interface_entity_id = {iface:UInt64})
ORDER BY ts DESC, interface_entity_id, type
LIMIT {limit:UInt32}
