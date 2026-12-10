-- SPDX-License-Identifier: Apache-2.0
--
-- Interface capacity forecast input (docs/26 section 3.1.7, ADR-0011 C-325): per interface of
-- {entities} (the caller's visible monitored interfaces) and UTC day of [from, to) the 95th
-- percentile of the hourly average utilization, the larger direction of each hour.
-- @tables metric_point_1h
SELECT e, toString(toDate(h)) AS d, quantileExact(0.95)(v) AS p95, count() AS hours
FROM (SELECT e, h, max(sv / sc) AS v
      FROM (SELECT entity_id AS e, series_id AS k, hour AS h,
                   sum(sample_count) AS sc, sum(sum_v) AS sv
            FROM {db}.{p}{rollup:metric_point_1h}
            WHERE entity_id IN {entities:Array(UInt64)} AND name = 'snmp_if_utilization_percent'
              AND hour >= {from:DateTime('UTC')} AND hour < {to:DateTime('UTC')}
            GROUP BY e, k, h)
      WHERE sc > 0
      GROUP BY e, h)
GROUP BY e, d
ORDER BY e, d
LIMIT {limit:UInt32}
