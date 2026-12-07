-- SPDX-License-Identifier: Apache-2.0
--
-- Rollup SELECT of metric_point_1m (docs/13 section 4.8, ADR-0011 C-290), source metric_point.
-- Shared by the materialized view metric_point_1m_mv ({where} = '') and the rollup rebuild
-- ({where} = 'AND <predicate on ts>', D-14). avg = sum_v / sample_count; last_v is the value of the
-- latest point of the minute (argMax state). Counters carry increases, so sum_v is the increase.
SELECT
    entity_id,
    name,
    series_id,
    toStartOfMinute(ts)    AS minute,
    count()                AS sample_count,
    sum(value)             AS sum_v,
    min(value)             AS min_v,
    max(value)             AS max_v,
    argMaxState(value, ts) AS last_v
FROM {db}.{p}metric_point
WHERE true {where}
GROUP BY entity_id, name, series_id, minute
