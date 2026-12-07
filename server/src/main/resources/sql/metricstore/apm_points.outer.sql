-- SPDX-License-Identifier: Apache-2.0
--
-- APM metric read adapter query (14 §4.24, 13 §6.5, ADR-0011 C-291): the outer template of
-- points.outer with the adapter's series key "<instance_id>|<stored name>" (a String). Time
-- aggregation per series and step, then space aggregation per group and step; groups ranked by
-- their last value, the first {max_groups} returned. A step without points has no row (null).
SELECT g, b, v, r
FROM (
  SELECT g, b, v, dense_rank() OVER (ORDER BY lv DESC, g ASC) AS r
  FROM (
    SELECT g, b, v, argMax(v, b) OVER (PARTITION BY g) AS lv
    FROM (
      SELECT transform(k, {keys:Array(String)}, {groups:Array(UInt32)}, toUInt32(0)) AS g,
             b,
             multiIf({space:String} = 'sum', sum(tv),
                     {space:String} = 'min', min(tv),
                     {space:String} = 'max', max(tv),
                     {space:String} = 'count', toFloat64(count()),
                     avg(tv)) AS v
      FROM (
        SELECT k,
               b,
               multiIf({time:String} = 'sum', sum(s),
                       {time:String} = 'min', min(mn),
                       {time:String} = 'max', max(mx),
                       {time:String} = 'last', argMaxMerge(l),
                       sum(s) / sum(n)) AS tv
        FROM ({segments})
        GROUP BY k, b
      )
      GROUP BY g, b
    )
  )
)
WHERE r <= {max_groups:UInt32}
ORDER BY r, b
LIMIT {max_rows:UInt32}
