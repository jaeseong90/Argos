-- SPDX-License-Identifier: Apache-2.0
--
-- JDBC resource issues per service (14 §4.8 jdbc-issues group_by=service, ADR-0011 C-310): the
-- transactions of each service with each issue kind from xlog.jdbc_issues (complete counts).
-- @tables xlog
SELECT service_id AS sv,
       countIf(bitAnd(jdbc_issues, 1) != 0) AS k1,
       countIf(bitAnd(jdbc_issues, 2) != 0) AS k2,
       countIf(bitAnd(jdbc_issues, 4) != 0) AS k3,
       countIf(bitAnd(jdbc_issues, 8) != 0) AS k4,
       countIf(bitAnd(jdbc_issues, 16) != 0) AS k5,
       countIf(bitAnd(jdbc_issues, 32) != 0) AS k6
FROM {db}.{p}xlog
WHERE app_id = {app:UInt32}
  AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
  AND jdbc_issues != 0
  AND (length({instances:Array(UInt32)}) = 0 OR instance_id IN {instances:Array(UInt32)})
  AND has({services:Array(UInt64)}, service_id)
GROUP BY sv
LIMIT 1000
