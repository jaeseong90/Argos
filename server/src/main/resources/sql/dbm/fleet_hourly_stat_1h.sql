-- SPDX-License-Identifier: Apache-2.0
--
-- DBM day summary (docs/26 section 2.1.5, ADR-0011 C-326): fleet_hourly_stat_1m for a day older
-- than the minute rollup: the hour rollup (kept 400 days).
-- @tables dbm_query_stat_1h
SELECT entity_id AS en,
       intDiv(toUInt32(hour) - {origin:UInt32}, 3600) AS i,
       sum(total_time_ms) AS t,
       sum(calls) AS c
FROM {db}.{p}{rollup:dbm_query_stat_1h}
WHERE entity_id IN {entities:Array(UInt64)}
  AND hour >= {from:DateTime('UTC')} AND hour < {to:DateTime('UTC')}
GROUP BY en, i
ORDER BY en, i
LIMIT {limit:UInt32}
