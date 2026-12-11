-- SPDX-License-Identifier: Apache-2.0
--
-- XLog drag summary percentiles above XlogService.EXACT_PERCENTILE_ROWS rows (ADR-0010 C-270): p50
-- and p95 of elapsed_ms as t-digest estimates (bounded memory for a 24-hour rectangle). The API marks
-- them percentiles_estimated; the screens show the estimated badge (C-14).
-- @tables xlog
SELECT quantilesTDigest(0.5, 0.95)(elapsed_ms) AS q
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
