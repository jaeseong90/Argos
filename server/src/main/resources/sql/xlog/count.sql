-- SPDX-License-Identifier: Apache-2.0
--
-- XLog total (14 §4.5, 13 §6.3 (3)): the points of the range and filters, counted before the points
-- are read so that N = ceil(total / limit) of the deterministic sampling (A-5) is known. Whether the
-- points that satisfy the sampling rule exceed the limit (meta.truncated) is counted by points.sql.
-- Also the count of the drag summary (POST .../xlog/summary). Empty arrays and -1 mean "no filter".
-- {y:Identifier} between y_min and y_max is the Y-axis rectangle of a drag (ADR-0011 C-331 (6)): the
-- server picks y from a fixed column list; elapsed_ms between 0 and 2^32 - 1 is no rectangle.
-- @tables xlog
SELECT count() AS total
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
