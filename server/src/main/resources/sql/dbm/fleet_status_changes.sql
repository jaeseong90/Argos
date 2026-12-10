-- SPDX-License-Identifier: Apache-2.0
--
-- DBM changes and events across databases (docs/26 section 2.1.4, ADR-0011 C-326): the minutes in
-- which the collection status of a database changed. Per database and minute the worst item status
-- of the argos_integration_status gauge (0 ok, 1 warning, 2 critical; 3 unknown only when every
-- item is unknown), then the minutes whose status differs from the previous minute with a point.
-- The lookback before {from} gives the first minute its previous status; changes before {from}
-- are dropped.
-- @tables metric_point_1m
SELECT en, m, w, pw
FROM (
  SELECT en, m, w,
         lagInFrame(w, 1, toInt8(-1)) OVER (PARTITION BY en ORDER BY m ASC
                                            ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) AS pw
  FROM (
    SELECT entity_id AS en,
           minute AS m,
           toInt8(if(max(if(max_v < 2.5, max_v, -1.0)) < 0, 3,
                     round(max(if(max_v < 2.5, max_v, -1.0))))) AS w
    FROM {db}.{p}{rollup:metric_point_1m}
    WHERE entity_id IN {entities:Array(UInt64)}
      AND name = 'argos_integration_status'
      AND minute >= {lookback:DateTime('UTC')} AND minute < {to:DateTime('UTC')}
    GROUP BY en, m
  )
)
WHERE pw >= 0 AND w != pw AND m >= {from:DateTime('UTC')}
ORDER BY m DESC, en
LIMIT {limit:UInt32}
