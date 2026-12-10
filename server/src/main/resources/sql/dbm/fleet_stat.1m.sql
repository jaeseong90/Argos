-- SPDX-License-Identifier: Apache-2.0
--
-- DBM queries across databases (docs/26 section 2.1.3, ADR-0011 C-326): 1m fragment. Per database,
-- query signature, logical database and user the sums of calls, time, rows and errors, filtered by
-- logical database and user (empty: all) and by signatures (sig_all = 1: every signature).
-- @tables dbm_query_stat_1m
SELECT entity_id AS en,
       query_signature AS s,
       database AS d,
       user AS u,
       sum(calls) AS c,
       sum(total_time_ms) AS t,
       sum(rows) AS r,
       sum(errors) AS e,
       groupBitOr(present) AS pr
FROM {db}.{p}{rollup:dbm_query_stat_1m}
WHERE entity_id IN {entities:Array(UInt64)}
  AND minute >= {from:DateTime('UTC')} AND minute < {to:DateTime('UTC')}
  AND ({database:String} = '' OR database = {database:String})
  AND ({user:String} = '' OR user = {user:String})
  AND ({sig_all:UInt8} = 1 OR query_signature IN {sigs:Array(UInt64)})
GROUP BY en, s, d, u
