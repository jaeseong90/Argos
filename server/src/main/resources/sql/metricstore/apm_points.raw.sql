-- SPDX-License-Identifier: Apache-2.0
--
-- APM metric read adapter (ADR-0011 C-291, 13 §6.5): raw fragment over the agents' metric table.
-- A series is (instance, stored name with labels); its key is "<instance_id>|<name>". Gauges sum
-- value (avg = sum / count, as GET /instances/{id}/metrics), counters sum the reset-corrected delta
-- (the increase, D-16); min, max and last read value and are offered for gauges only.
-- @tables metric
SELECT concat(toString(instance_id), '|', name) AS k,
       toStartOfInterval(ts, toIntervalSecond({step_seconds:UInt32})) AS b,
       count() AS n,
       sum(if({counter:UInt8} = 1, delta, value)) AS s,
       min(value) AS mn,
       max(value) AS mx,
       argMaxState(value, ts) AS l
FROM {db}.{p}metric
WHERE app_id IN {apps:Array(UInt32)} AND instance_id IN {instances:Array(UInt32)}
  AND name IN {names:Array(String)}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY k, b
