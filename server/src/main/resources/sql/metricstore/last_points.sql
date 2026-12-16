-- SPDX-License-Identifier: Apache-2.0
--
-- The newest stored point of given series at or after a time (ADR-0011 C-347): a CloudWatch
-- collector that restarts continues after what it wrote before (docs/27 section 3.1 item 8). The
-- primary key prefix (entity_id, name, series_id) bounds the read; the caller passes at most
-- 10,000 series and a range of at most 3 hours and 10 minutes.
-- @tables metric_point
SELECT series_id, max(ts) AS last_ts
FROM {db}.{p}metric_point
WHERE entity_id IN {entities:Array(UInt64)}
  AND name IN {names:Array(String)}
  AND series_id IN {keys:Array(UInt64)}
  AND ts >= {since:DateTime('UTC')}
GROUP BY series_id
LIMIT 10000
