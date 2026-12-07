-- SPDX-License-Identifier: Apache-2.0
--
-- Rollup SELECT of metric_point_1h (docs/13 section 4.8, ADR-0011 C-290), source metric_point_1m
-- (cascade). Shared by the materialized view metric_point_1h_mv ({where} = '') and the rollup
-- rebuild ({where} = 'AND <predicate on minute>', D-14).
SELECT
    entity_id,
    name,
    series_id,
    toStartOfHour(minute)     AS hour,
    sum(sample_count)         AS sample_count,
    sum(sum_v)                AS sum_v,
    min(min_v)                AS min_v,
    max(max_v)                AS max_v,
    argMaxMergeState(last_v)  AS last_v
FROM {db}.{p}metric_point_1m
WHERE true {where}
GROUP BY entity_id, name, series_id, hour
