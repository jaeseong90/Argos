-- SPDX-License-Identifier: Apache-2.0
--
-- One SNMP trap (docs/24 sections 8 and 11, ADR-0011 C-307) with its varbind table (masked before
-- storage). The id is a UUIDv7 whose first 48 bits are ts in milliseconds: [from, to) is that
-- millisecond, so one day partition is read. The id is compared as text: the SELECT alias id
-- (toString(id)) also stands for the column in WHERE (ClickHouse aliases), {id} is lower-case.
-- @tables ndm_trap
SELECT toString(id) AS id,
       ts,
       device_entity_id,
       namespace,
       if(startsWith(toString(source_ip), '::ffff:') AND position(toString(source_ip), '.') > 0,
          substring(toString(source_ip), 8),
          toString(source_ip)) AS source,
       toString(version) AS version,
       toString(credential_id) AS credential_id,
       trap_oid,
       trap_name,
       trap_mib,
       toString(severity) AS severity,
       v1_enterprise,
       v1_generic,
       v1_specific,
       if(startsWith(toString(v1_agent_addr), '::ffff:') AND position(toString(v1_agent_addr), '.') > 0,
          substring(toString(v1_agent_addr), 8),
          toString(v1_agent_addr)) AS v1_agent_addr,
       engine_id,
       toString(match_method) AS match_method,
       flags,
       repeat_count,
       uptime_ticks,
       length(vb_oid) AS varbind_count,
       vb_oid,
       vb_name,
       vb_type,
       vb_value
FROM {db}.{p}ndm_trap
WHERE ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
  AND toString(id) = {id:String}
LIMIT 1
