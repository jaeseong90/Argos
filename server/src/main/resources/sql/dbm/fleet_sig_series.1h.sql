-- SPDX-License-Identifier: Apache-2.0
--
-- DBM queries of a database (docs/26 section 2.2 "계획 변경", ADR-0011 C-326): 1h fragment. Per
-- signature of {sigs} and bucket the calls and the time.
-- @tables dbm_query_stat_1h
SELECT query_signature AS s,
       toStartOfInterval(hour, toIntervalSecond({step_seconds:UInt32})) AS b,
       sum(calls) AS c,
       sum(total_time_ms) AS t
FROM {db}.{p}{rollup:dbm_query_stat_1h}
WHERE entity_id = {entity:UInt64}
  AND hour >= {from:DateTime('UTC')} AND hour < {to:DateTime('UTC')}
  AND query_signature IN {sigs:Array(UInt64)}
GROUP BY s, b
