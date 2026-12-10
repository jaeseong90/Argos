-- SPDX-License-Identifier: Apache-2.0
--
-- DBM area (docs/26 section 2.1.1, ADR-0011 C-326): per database and metric of {names} the newest
-- value in [since, at] of each series, the largest of the series (the longest running query, the
-- longest blocking, the replication lag of the replicas), with the time of the newest point.
-- @tables metric_point
SELECT en, name, max(v) AS v, max(t) AS t
FROM (
  SELECT entity_id AS en, name, series_id, argMax(value, ts) AS v, max(ts) AS t
  FROM {db}.{p}metric_point
  WHERE entity_id IN {entities:Array(UInt64)}
    AND name IN {names:Array(String)}
    AND ts >= {since:DateTime('UTC')} AND ts <= {at:DateTime('UTC')}
  GROUP BY en, name, series_id
)
GROUP BY en, name
ORDER BY en, name
LIMIT {limit:UInt32}
