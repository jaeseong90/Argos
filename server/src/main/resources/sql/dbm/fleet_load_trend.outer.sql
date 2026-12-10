-- SPDX-License-Identifier: Apache-2.0
--
-- DBM area load (docs/26 section 2.1.1, ADR-0011 C-326): the small load trend of the database list,
-- per database and bucket of {trend_seconds} the average load (sum of the wait groups).
-- @tables metric_point, metric_point_1m, metric_point_1h
SELECT en, toStartOfInterval(b, toIntervalSecond({trend_seconds:UInt32})) AS tb, avg(l) AS l
FROM (
  SELECT en, b, sum(a) AS l
  FROM (SELECT en, sid, b, sum(v) / sum(n) AS a FROM ({segments}) GROUP BY en, sid, b)
  GROUP BY en, b
)
GROUP BY en, tb
ORDER BY en, tb
LIMIT {max_rows:UInt32}
