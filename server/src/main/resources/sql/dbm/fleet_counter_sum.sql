-- SPDX-License-Identifier: Apache-2.0
--
-- DBM area (docs/26 section 2.1.1, ADR-0011 C-326): per database the sum of a counter metric
-- ({name}, stored as increases, for example db_deadlocks) in [from, to).
-- @tables metric_point
SELECT entity_id AS en, sum(value) AS v
FROM {db}.{p}metric_point
WHERE entity_id IN {entities:Array(UInt64)}
  AND name = {name:String}
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY en
ORDER BY en
LIMIT {limit:UInt32}
