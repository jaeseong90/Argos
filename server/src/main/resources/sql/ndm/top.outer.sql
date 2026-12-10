-- SPDX-License-Identifier: Apache-2.0
--
-- Network performance Top N (docs/26 section 3.1.7, ADR-0011 C-325): per entity the largest series
-- average and maximum (an interface's direction, a device's sensor) and the sum over its series,
-- ordered by {order} (avg, max or sum), largest first.
-- @tables metric_point, metric_point_1m, metric_point_1h
SELECT e,
       max(a) AS avg_v,
       max(m) AS max_v,
       sum(t) AS sum_v
FROM (SELECT e, k, sum(s) / sum(n) AS a, max(mx) AS m, sum(s) AS t
      FROM ({segments})
      GROUP BY e, k
      HAVING sum(n) > 0)
GROUP BY e
ORDER BY multiIf({order:String} = 'max', max_v, {order:String} = 'sum', sum_v, avg_v) DESC, e
LIMIT {limit:UInt32}
