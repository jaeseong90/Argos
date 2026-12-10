-- SPDX-License-Identifier: Apache-2.0
--
-- DBM area load (docs/26 section 2.1.1, ADR-0011 C-326): per database, wait group ({sids} to
-- {groups}: the series of db_active_sessions, the series 'none' counted as cpu) and bucket of
-- {trend_seconds} the average load.
-- @tables metric_point, metric_point_1m, metric_point_1h
SELECT en, g, toStartOfInterval(b, toIntervalSecond({trend_seconds:UInt32})) AS tb, avg(l) AS l
FROM (
  SELECT en, transform(sid, {sids:Array(UInt64)}, {groups:Array(String)}, 'other') AS g, b,
         sum(a) AS l
  FROM (SELECT en, sid, b, sum(v) / sum(n) AS a FROM ({segments}) GROUP BY en, sid, b)
  GROUP BY en, g, b
)
GROUP BY en, g, tb
ORDER BY en, g, tb
LIMIT {max_rows:UInt32}
