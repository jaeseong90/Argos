-- SPDX-License-Identifier: Apache-2.0
--
-- Hardware status of devices (docs/26 section 3.1.1, ADR-0011 C-325): per device of {entities}
-- (the caller's visible devices) and status metric the worst last value of its series since
-- {from}: 1 warning, 2 critical, 0 when every series is ok or unknown (docs/24 status map).
-- @tables metric_point
SELECT e, m, max(if(v = 1 OR v = 2, v, 0)) AS status
FROM (SELECT entity_id AS e, name AS m, series_id, argMax(value, ts) AS v
      FROM {db}.{p}metric_point
      WHERE entity_id IN {entities:Array(UInt64)}
        AND name IN ('snmp_temperature_status', 'snmp_fan_status', 'snmp_psu_status',
                     'snmp_module_status')
        AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
      GROUP BY e, m, series_id)
GROUP BY e, m
LIMIT {limit:UInt32}
