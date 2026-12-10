-- SPDX-License-Identifier: Apache-2.0
--
-- DBM day summary (docs/26 section 2.1.5, ADR-0011 C-326): per database and hour of the day
-- (bucket i = whole hours since {origin}) the database time and calls of every statement from the
-- minute rollup (kept 90 days; the last minutes reach it within the rollup delay).
-- @tables dbm_query_stat_1m
SELECT entity_id AS en,
       intDiv(toUInt32(minute) - {origin:UInt32}, 3600) AS i,
       sum(total_time_ms) AS t,
       sum(calls) AS c
FROM {db}.{p}{rollup:dbm_query_stat_1m}
WHERE entity_id IN {entities:Array(UInt64)}
  AND minute >= {from:DateTime('UTC')} AND minute < {to:DateTime('UTC')}
GROUP BY en, i
ORDER BY en, i
LIMIT {limit:UInt32}
