-- SPDX-License-Identifier: Apache-2.0
--
-- Log lines per level over time (POST /apps/{appId}/logs/histogram): the filters of count.sql,
-- counted per bucket of step_seconds (the screen's level bars).
-- Filters (14 §4.20, ADR-0010 C-280 (7), ADR-0011 C-340 source and file): empty arrays, 0 and ''
-- mean "no filter"; levels always holds the selected levels. Text: in token mode every word
-- t0..t7 of the search text must be a token of the message or the stack (hasToken: the tokenbf_v1
-- index idx_message prunes granules); in substring mode sub is matched case-insensitively, bounded
-- by the query limits (14 §3).
-- @tables logs
SELECT toStartOfInterval(ts, toIntervalSecond({step_seconds:UInt32})) AS b,
       countIf(level = 'ERROR') AS error,
       countIf(level = 'WARN') AS warn,
       countIf(level = 'INFO') AS info
FROM {db}.{p}logs
PREWHERE app_id = {app:UInt32}
     AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
WHERE ({env:String} = '' OR env = {env:String})
  AND (length({instances:Array(UInt32)}) = 0 OR instance_id IN {instances:Array(UInt32)})
  AND level IN {levels:Array(String)}
  AND ({logger:String} = '' OR startsWith(logger, {logger:String}))
  AND ({tx:UInt64} = 0 OR tx_id = {tx:UInt64})
  AND ({trace:String} = '' OR trace_id = toFixedString(unhex({trace:String}), 16))
  AND (length({sources:Array(String)}) = 0 OR source IN {sources:Array(String)})
  AND ({file:String} = '' OR startsWith(file, {file:String}))
  AND ({t0:String} = '' OR ifNull(hasTokenOrNull(message, {t0:String}), 0) = 1
       OR ifNull(hasTokenOrNull(stack, {t0:String}), 0) = 1)
  AND ({t1:String} = '' OR ifNull(hasTokenOrNull(message, {t1:String}), 0) = 1
       OR ifNull(hasTokenOrNull(stack, {t1:String}), 0) = 1)
  AND ({t2:String} = '' OR ifNull(hasTokenOrNull(message, {t2:String}), 0) = 1
       OR ifNull(hasTokenOrNull(stack, {t2:String}), 0) = 1)
  AND ({t3:String} = '' OR ifNull(hasTokenOrNull(message, {t3:String}), 0) = 1
       OR ifNull(hasTokenOrNull(stack, {t3:String}), 0) = 1)
  AND ({t4:String} = '' OR ifNull(hasTokenOrNull(message, {t4:String}), 0) = 1
       OR ifNull(hasTokenOrNull(stack, {t4:String}), 0) = 1)
  AND ({t5:String} = '' OR ifNull(hasTokenOrNull(message, {t5:String}), 0) = 1
       OR ifNull(hasTokenOrNull(stack, {t5:String}), 0) = 1)
  AND ({t6:String} = '' OR ifNull(hasTokenOrNull(message, {t6:String}), 0) = 1
       OR ifNull(hasTokenOrNull(stack, {t6:String}), 0) = 1)
  AND ({t7:String} = '' OR ifNull(hasTokenOrNull(message, {t7:String}), 0) = 1
       OR ifNull(hasTokenOrNull(stack, {t7:String}), 0) = 1)
  AND ({sub:String} = ''
       OR positionCaseInsensitiveUTF8(message, {sub:String}) > 0
       OR positionCaseInsensitiveUTF8(stack, {sub:String}) > 0)
GROUP BY b
ORDER BY b
LIMIT {limit:UInt32}
