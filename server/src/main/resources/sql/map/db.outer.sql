-- SPDX-License-Identifier: Apache-2.0
--
-- Application map (14 §4.8 map): application -> database edges, one row per application and JDBC
-- target (complete SQL statistics, D-12; merge of map/db.{raw,1m,1h}). The p95 is estimated from
-- the summed 15 buckets by the API (LatencyEstimate, C-14). Busiest pairs first, exact LIMIT
-- (C-64); the API reports a cut list as truncated.
SELECT a,
       db_id,
       sum(c) AS cnt,
       sum(e) AS err,
       sum(s) AS sum_ms,
       max(mx) AS max_ms,
       sumForEach(bk) AS buckets
FROM ({segments})
GROUP BY a, db_id
ORDER BY cnt DESC, a, db_id
LIMIT {limit:UInt32}
