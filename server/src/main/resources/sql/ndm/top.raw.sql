-- SPDX-License-Identifier: Apache-2.0
--
-- Network performance Top N (docs/26 section 3.1.7, ADR-0011 C-325): raw fragment. Per entity and
-- series of the metric {name} among {entities} (the caller's visible devices or their monitored
-- interfaces) the point count, value sum and maximum.
-- @tables metric_point
SELECT entity_id AS e, series_id AS k, count() AS n, sum(value) AS s, max(value) AS mx
FROM {db}.{p}metric_point
WHERE entity_id IN {entities:Array(UInt64)} AND name = {name:String}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY e, k
