-- SPDX-License-Identifier: Apache-2.0
--
-- Log lines of one trace (GET /traces/{traceId}/logs, the Logs tab of the trace screen, ADR-0010
-- C-280 (5)): every application the caller may see ({all} = 1, or app_id in {apps}), oldest first.
-- @tables logs
SELECT toUnixTimestamp64Milli(ts) AS ts_ms,
       app_id,
       env,
       instance_id,
       level,
       logger,
       thread,
       message,
       tx_id,
       hex(trace_id) AS trace_hex,
       span_id,
       exception_class,
       stack,
       truncated,
       mdc,
       entity_id,
       source,
       file,
       attributes
FROM {db}.{p}logs
PREWHERE ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
     AND ({all:UInt8} = 1 OR app_id IN {apps:Array(UInt32)})
WHERE trace_id = toFixedString(unhex({trace:String}), 16)
ORDER BY ts, app_id, instance_id
LIMIT {limit:UInt32}
