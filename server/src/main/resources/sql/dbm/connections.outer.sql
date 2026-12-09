-- SPDX-License-Identifier: Apache-2.0
--
-- DBM overview connections (docs/21 section 8, ADR-0011 C-306): the average of each gauge per
-- bucket.
-- @tables metric_point, metric_point_1m, metric_point_1h
SELECT b, m, sum(v) / sum(n) AS val
FROM ({segments})
GROUP BY b, m
ORDER BY b, m
LIMIT {max_rows:UInt32}
