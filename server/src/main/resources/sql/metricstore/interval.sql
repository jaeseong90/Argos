-- SPDX-License-Identifier: Apache-2.0
--
-- The collection interval of stored series (ADR-0011 C-345 (2)): the 90th percentile of the
-- spacing in seconds between consecutive raw points of the given series in [from, to), with the
-- number of spacings. The automatic step of a chart is never finer than it, so that a series
-- collected every 15 s is not drawn with 10 s buckets of which every third is empty (a dashed
-- line). The 90th percentile, not the mean: a series whose points jitter around their interval
-- (29 s, 31 s) needs a step above it, while a real gap now and then does not count. The primary
-- key prefix (entity_id, name, series_id) bounds the read; the caller passes at most 50 series and
-- at most 6 hours.
-- @tables metric_point
SELECT quantileExact(0.9)(d) AS p90, count() AS n
FROM
(
    SELECT arrayJoin(arrayDifference(arraySort(groupArray(toUnixTimestamp(ts))))) AS d
    FROM {db}.{p}metric_point
    WHERE entity_id IN {entities:Array(UInt64)}
      AND name = {name:String}
      AND series_id IN {keys:Array(UInt64)}
      AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
    GROUP BY series_id
)
WHERE d > 0
