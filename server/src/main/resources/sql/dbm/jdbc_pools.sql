-- SPDX-License-Identifier: Apache-2.0
--
-- DBM calling services (docs/26 section 2.2, ADR-0011 C-309, C-326): per calling application and
-- connection pool the agent's pool gauges and wait counters of [from, to) from the minute rollup:
-- the instances that reported, the average and peak active connections, the average idle ones,
-- the pool maximum, the peak waiting threads and the waits (count and seconds).
-- @tables metric_1m
SELECT app_id AS app,
       extract(name, 'pool="([^"]*)"') AS pool,
       uniqExact(instance_id) AS instances,
       sumIf(avg_sum, startsWith(name, 'jdbc_pool_active{')) AS active_sum,
       sumIf(sample_count, startsWith(name, 'jdbc_pool_active{')) AS active_n,
       maxIf(max_v, startsWith(name, 'jdbc_pool_active{')) AS active_max,
       sumIf(avg_sum, startsWith(name, 'jdbc_pool_idle{')) AS idle_sum,
       sumIf(sample_count, startsWith(name, 'jdbc_pool_idle{')) AS idle_n,
       maxIf(max_v, startsWith(name, 'jdbc_pool_max{')) AS pool_max,
       maxIf(max_v, startsWith(name, 'jdbc_pool_waiting{')) AS waiting_max,
       sumIf(increase, startsWith(name, 'jdbc_pool_wait_count_total{')) AS wait_count,
       sumIf(increase, startsWith(name, 'jdbc_pool_wait_seconds_total{')) AS wait_seconds
FROM {db}.{p}{rollup:metric_1m}
WHERE app_id IN {apps:Array(UInt32)}
  AND minute >= {from:DateTime('UTC')} AND minute < {to:DateTime('UTC')}
  AND startsWith(name, 'jdbc_pool_')
  AND position(name, 'pool="') > 0
GROUP BY app, pool
ORDER BY app, pool
LIMIT {limit:UInt32}
