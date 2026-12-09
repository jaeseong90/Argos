-- SPDX-License-Identifier: Apache-2.0
--
-- JDBC resource issues (14 §4.8 jdbc-issues totals, ADR-0011 C-310): the transactions of the range
-- per issue kind from xlog.jdbc_issues (complete: every transaction carries its bits, sampled or
-- not). Bit k - 1 is kind k (proto JdbcIssueKind 1 to 6).
-- @tables xlog
SELECT countIf(bitAnd(jdbc_issues, 1) != 0) AS k1,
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
