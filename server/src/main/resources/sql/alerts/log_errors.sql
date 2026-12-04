-- SPDX-License-Identifier: Apache-2.0
--
-- Alert engine, metric log_errors (ADR-0010 C-280 (8), 12 §5.3): the collected ERROR log lines of
-- an application or one instance in the rule window. Instances in their warm-up grace are left out
-- ({excluded}). The engine divides the count by the window in minutes.
-- @tables logs
SELECT count() AS c
FROM {db}.{p}logs
PREWHERE app_id = {app:UInt32}
     AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
WHERE level = 'ERROR'
  AND ({all:Int64} = 1 OR instance_id = {instance:UInt32})
  AND instance_id NOT IN {excluded:Array(UInt32)}
