-- SPDX-License-Identifier: Apache-2.0
--
-- SNMP traps (docs/24 sections 8 and 11, ADR-0011 C-307): the stored notifications in [from, to),
-- newest first, one page after the keyset cursor (ts, id). Visibility (PD-5): all_devices = 1 for
-- an administrator, else only the devices of {devices}; unmatched rows (device_entity_id = 0) only
-- with with_unmatched = 1 (administrators). Empty filters are ''.
-- @tables ndm_trap
SELECT toString(id) AS id,
       ts,
       device_entity_id,
       namespace,
       if(startsWith(toString(source_ip), '::ffff:') AND position(toString(source_ip), '.') > 0,
          substring(toString(source_ip), 8),
          toString(source_ip)) AS source,
       toString(version) AS version,
       trap_oid,
       trap_name,
       trap_mib,
       toString(severity) AS severity,
       toString(match_method) AS match_method,
       flags,
       repeat_count,
       engine_id,
       length(vb_oid) AS varbind_count
FROM {db}.{p}ndm_trap
WHERE ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
  AND ({all_devices:UInt8} = 1 OR device_entity_id IN {devices:Array(UInt64)})
  AND ({with_unmatched:UInt8} = 1 OR device_entity_id != 0)
  AND ({only_unmatched:UInt8} = 0 OR device_entity_id = 0)
  AND ({device:UInt64} = 0 OR device_entity_id = {device:UInt64})
  AND ({severity:String} = '' OR toString(severity) = {severity:String})
  AND ({match:String} = '' OR toString(match_method) = {match:String})
  AND ({oid:String} = ''
       OR trap_oid = {oid:String}
       OR startsWith(trap_oid, concat({oid:String}, '.')))
  AND ({name:String} = '' OR positionCaseInsensitiveUTF8(trap_name, {name:String}) > 0)
  AND ({cursor_set:UInt8} = 0
       OR ts < {cursor_ts:DateTime64(3, 'UTC')}
       OR (ts = {cursor_ts:DateTime64(3, 'UTC')} AND toString(id) < {cursor_id:String}))
ORDER BY ts DESC, toString(id) DESC
LIMIT {limit:UInt32}
