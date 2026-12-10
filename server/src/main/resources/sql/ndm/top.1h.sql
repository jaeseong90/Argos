-- SPDX-License-Identifier: Apache-2.0
--
-- Network performance Top N (docs/26 section 3.1.7, ADR-0011 C-325): hour fragment (see the raw one).
-- @tables metric_point_1h
SELECT entity_id AS e, series_id AS k, sum(sample_count) AS n, sum(sum_v) AS s, max(max_v) AS mx
FROM {db}.{p}{rollup:metric_point_1h}
WHERE entity_id IN {entities:Array(UInt64)} AND name = {name:String}
  AND hour >= {from:DateTime('UTC')} AND hour < {to:DateTime('UTC')}
GROUP BY e, k
