-- SPDX-License-Identifier: Apache-2.0
--
-- DBM managed database recommendations (docs/21 section 5.4): the CloudWatch disk queue depth and
-- storage figures of one database in [from, to): average, maximum, last value and point count per
-- metric (aws_rds_*, written by the CloudWatch runner every minute).
-- @tables metric_point
SELECT name,
       avg(value) AS avg_v,
       max(value) AS max_v,
       argMax(value, ts) AS last_v,
       count() AS points
FROM {db}.{p}metric_point
WHERE entity_id = {entity:UInt64}
  AND name IN ('aws_rds_disk_queue_depth', 'aws_rds_free_storage_space_percent',
               'aws_rds_free_storage_space_bytes', 'aws_rds_allocated_storage_bytes',
               'aws_rds_max_allocated_storage_bytes')
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
GROUP BY name
ORDER BY name
LIMIT 8
