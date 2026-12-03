-- SPDX-License-Identifier: Apache-2.0
--
-- Application map (14 §4.8 map, F-U11): the application nodes over the range, one row per
-- application (merge of map/apps.{raw,1m,1h}; transaction percentiles merge the DD states, C-53).
SELECT a,
       sum(c) AS cnt,
       sum(e) AS err,
       sum(s) AS sum_ms,
       quantilesDDMerge(0.01, 0.5, 0.95, 0.99)(q) AS q
FROM ({segments})
GROUP BY a
ORDER BY a
LIMIT {limit:UInt32}
