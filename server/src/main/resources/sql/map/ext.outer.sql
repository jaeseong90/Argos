-- SPDX-License-Identifier: Apache-2.0
--
-- Application map (14 §4.8 map): application -> outgoing call host edges, one row per application
-- and host (complete outgoing call statistics; merge of map/ext.{raw,1m,1h}). The p95 is estimated
-- from the summed 15 buckets by the API (C-14). Busiest pairs first, exact LIMIT (C-64).
SELECT a,
       host_id,
       sum(c) AS cnt,
       sum(e) AS err,
       sum(t) AS timeouts,
       sum(s) AS sum_ms,
       max(mx) AS max_ms,
       sumForEach(bk) AS buckets
FROM ({segments})
GROUP BY a, host_id
ORDER BY cnt DESC, a, host_id
LIMIT {limit:UInt32}
