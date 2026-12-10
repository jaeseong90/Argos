-- SPDX-License-Identifier: Apache-2.0
--
-- DBM plan change history (docs/26 section 2.1.5, ADR-0011 C-326): per database and query of a
-- change ({sigs}[k] of {entities}[k] changed at {changes}[k], Unix seconds) the calls, database
-- time and rows of the {window} seconds before and after the change, from the minute rollup.
-- @tables dbm_query_stat_1m
SELECT entity_id AS en,
       query_signature AS s,
       sumIf(calls, minute < cat) AS c_before,
       sumIf(total_time_ms, minute < cat) AS t_before,
       sumIf(rows, minute < cat) AS r_before,
       sumIf(calls, minute >= cat) AS c_after,
       sumIf(total_time_ms, minute >= cat) AS t_after,
       sumIf(rows, minute >= cat) AS r_after
FROM (
  SELECT entity_id, query_signature, minute, calls, total_time_ms, rows,
         toDateTime(transform(concat(toString(entity_id), ':', toString(query_signature)),
                              {keys:Array(String)}, {changes:Array(Int64)}, toInt64(0)), 'UTC') AS cat
  FROM {db}.{p}{rollup:dbm_query_stat_1m}
  WHERE entity_id IN {entities:Array(UInt64)}
    AND query_signature IN {sigs:Array(UInt64)}
    AND minute >= {from:DateTime('UTC')} AND minute < {to:DateTime('UTC')}
)
WHERE toUInt32(cat) > 0
  AND minute >= cat - toIntervalSecond({window:UInt32})
  AND minute < cat + toIntervalSecond({window:UInt32})
GROUP BY en, s
ORDER BY en, s
LIMIT {limit:UInt32}
