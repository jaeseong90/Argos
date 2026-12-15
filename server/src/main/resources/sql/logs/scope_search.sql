-- SPDX-License-Identifier: Apache-2.0
--
-- Log search over applications and hosts, newest first (POST /logs/search and /logs/export): the
-- scope and filters of scope_count.sql, then the keyset of the page cursor (ts, h) below the last
-- row of the previous page (the first page passes the largest values). h is a hash of the line, the
-- tie-breaker of lines logged in the same millisecond. LIMIT is the page size + 1.
-- Scope (ADR-0011 C-340): the Java agent lines of the applications the caller may see and asked
-- for ({apps_all} = 1: every application) and the host agent lines (app_id 0) of the hosts the
-- caller may see and asked for ({hosts_all} = 1: every host); the server computes both from the
-- caller's application scope and the host entities' teams. A named host also brings the Java agent
-- lines of the instances that run on it ({host_instances}, runs_on, only of applications the
-- caller may see; ADR-0011 C-345 (6)).
-- Filters (14 §4.20, ADR-0010 C-280 (7), ADR-0011 C-340 source and file): empty arrays, 0 and ''
-- mean "no filter"; levels always holds the selected levels. Text: in token mode every word
-- t0..t7 of the search text must be a token of the message or the stack (hasToken: the tokenbf_v1
-- index idx_message prunes granules); in substring mode sub is matched case-insensitively, bounded
-- by the query limits (14 §3).
-- @tables logs
SELECT toUnixTimestamp64Milli(ts) AS ts_ms,
       cityHash64(app_id, entity_id, instance_id, file, logger, thread, message, stack) AS h,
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
     AND ((app_id != 0 AND ({apps_all:UInt8} = 1 OR app_id IN {apps:Array(UInt32)}
                               OR instance_id IN {host_instances:Array(UInt32)}))
          OR (app_id = 0 AND entity_id != 0
              AND ({hosts_all:UInt8} = 1 OR entity_id IN {hosts:Array(UInt64)})))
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
  AND (ts, cityHash64(app_id, entity_id, instance_id, file, logger, thread, message, stack))
      < ({c_ts:DateTime64(3, 'UTC')}, {c_h:UInt64})
ORDER BY ts DESC, h DESC
LIMIT {limit:UInt32}
