-- SPDX-License-Identifier: Apache-2.0
--
-- XLog drag summary percentiles (14 §4.5 POST .../xlog/summary, ADR-0010 C-270): p50 and p95 of
-- elapsed_ms over the rectangle by nearest rank, the value at rank ceil(p * n) of the sorted values
-- (the definition the transaction explorer applies to the rows it lists). quantileExact returns the
-- element at index floor(level * n); the API passes level = (ceil(p * n) - 0.5) / n for the count n
-- that xlog/count read first, which selects index ceil(p * n) - 1. Used while n is at most
-- XlogService.EXACT_PERCENTILE_ROWS (4 bytes a row in memory); above that
-- xlog/summary_percentiles_estimated.
-- @tables xlog
SELECT quantilesExact({l50:Float64}, {l95:Float64})(elapsed_ms) AS q
FROM {db}.{p}xlog
WHERE app_id = {app:UInt32}
  AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
  AND kind IN {kinds:Array(String)}
  AND (length({services:Array(UInt64)}) = 0 OR service_id IN {services:Array(UInt64)})
  AND (length({instances:Array(UInt32)}) = 0 OR instance_id IN {instances:Array(UInt32)})
  AND ({error:Int8} < 0 OR error = {error:Int8})
  AND ({jdbc_mask:UInt8} = 0 OR bitAnd(jdbc_issues, {jdbc_mask:UInt8}) != 0)
  AND elapsed_ms >= {min_ms:UInt32} AND elapsed_ms <= {max_ms:UInt32}
  AND {y:Identifier} >= {y_min:Int64} AND {y:Identifier} <= {y_max:Int64}
