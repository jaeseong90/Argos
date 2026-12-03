-- SPDX-License-Identifier: Apache-2.0
--
-- Application map (14 §4.8 map, F-U11): application -> application edges from the parent/child
-- relation of distributed traces, aggregated here per (caller, callee) pair. A callee transaction
-- (its incoming traceparent made it a child: incoming_trace = 1) names its caller in one of two
-- ways, as the trace view reads them (14 §4.7, ADR-0010 C-223 (1), C-242 (2)):
--   1. caller_app_id != 0: the Argos tracestate entry, sent only to the hosts of
--      propagation.argos-state.hosts (not by default);
--   2. caller_app_id = 0 (the default configuration): the incoming parent span id is the caller
--      transaction's own span_id, so the caller is the transaction of the same trace with that
--      span_id.
-- The second form is a join. Its build side (the right side of the hash join) is the small one:
-- the callee rows that need it. The probe side streams the transactions of the window, already cut
-- to the span ids that a callee names (IN set). Callers may start before the window (a callee at
-- its start) or a little after it (two hosts' clocks): {caller_from} and {caller_to} widen it.
-- caller_app_id is an agent value the server does not trust (11 §6): only listed applications count.
-- Numbers describe the callee transactions of the kind ({kinds}): count, errors, elapsed sum, DD
-- percentiles (C-53). Busiest pairs first, exact LIMIT (C-64).
-- @tables xlog
SELECT caller,
       callee,
       count() AS cnt,
       countIf(error = 1) AS err,
       sum(elapsed_ms) AS sum_ms,
       quantilesDD(0.01, 0.5, 0.95, 0.99)(elapsed_ms) AS q
FROM (
    SELECT caller_app_id AS caller, app_id AS callee, elapsed_ms, error
    FROM {db}.{p}xlog
    WHERE app_id IN {apps:Array(UInt32)} AND kind IN {kinds:Array(String)}
      AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
      AND caller_app_id != 0 AND caller_app_id IN {apps:Array(UInt32)}
    UNION ALL
    SELECT pt.app_id AS caller, ct.app_id AS callee, ct.elapsed_ms AS elapsed_ms, ct.error AS error
    FROM (
        SELECT app_id, trace_id, span_id
        FROM {db}.{p}xlog
        WHERE app_id IN {apps:Array(UInt32)}
          AND ts >= {caller_from:DateTime64(3, 'UTC')} AND ts < {caller_to:DateTime64(3, 'UTC')}
          AND span_id IN (
              SELECT parent_span_id
              FROM {db}.{p}xlog
              WHERE app_id IN {apps:Array(UInt32)} AND kind IN {kinds:Array(String)}
                AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
                AND incoming_trace = 1 AND caller_app_id = 0 AND parent_span_id != 0)
    ) AS pt
    INNER JOIN (
        SELECT app_id, trace_id, parent_span_id, elapsed_ms, error
        FROM {db}.{p}xlog
        WHERE app_id IN {apps:Array(UInt32)} AND kind IN {kinds:Array(String)}
          AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
          AND incoming_trace = 1 AND caller_app_id = 0 AND parent_span_id != 0
    ) AS ct ON pt.trace_id = ct.trace_id AND pt.span_id = ct.parent_span_id
)
GROUP BY caller, callee
ORDER BY cnt DESC, caller, callee
LIMIT {limit:UInt32}
