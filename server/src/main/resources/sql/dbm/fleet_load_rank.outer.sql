-- SPDX-License-Identifier: Apache-2.0
--
-- DBM area load (docs/26 section 2.1.1, ADR-0011 C-326): the databases by average load (average
-- active sessions: per bucket the sum of the wait groups' averages, averaged over the buckets
-- with data) and their peak bucket, most loaded first.
-- @tables metric_point, metric_point_1m, metric_point_1h
SELECT en, sum(l) / count() AS load, max(l) AS peak
FROM (
  SELECT en, b, sum(a) AS l
  FROM (SELECT en, sid, b, sum(v) / sum(n) AS a FROM ({segments}) GROUP BY en, sid, b)
  GROUP BY en, b
)
GROUP BY en
ORDER BY load DESC, en
LIMIT {limit:UInt32}
