-- SPDX-License-Identifier: Apache-2.0
--
-- Generic metric query (14 §4.24, 13 §6.5, ADR-0011 C-290): time aggregation per series and step
-- ({time}: avg = sum / count, sum, min, max, last), then space aggregation per group and step
-- ({space}: avg, sum, min, max, count = series reporting). The group of a series comes from the
-- server (transform of the series id to a group index 1..n, from the PostgreSQL labels and the
-- entity tags). Groups are ranked by their last value (the value of their latest step with data,
-- descending), and only the first {max_groups} are returned (the server asks for one more than it
-- shows, to know whether it cut). A step without points has no row: the API fills null, never 0.
SELECT g, b, v, r
FROM (
  SELECT g, b, v, dense_rank() OVER (ORDER BY lv DESC, g ASC) AS r
  FROM (
    SELECT g, b, v, argMax(v, b) OVER (PARTITION BY g) AS lv
    FROM (
      SELECT transform(k, {keys:Array(UInt64)}, {groups:Array(UInt32)}, toUInt32(0)) AS g,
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
