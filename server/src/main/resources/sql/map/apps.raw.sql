-- SPDX-License-Identifier: Apache-2.0
--
-- Application map (14 §4.8 map): raw fragment of the application nodes (the live tail, unaligned
-- edges and ranges up to 6 h), per application.
-- @tables xlog
SELECT app_id AS a,
       count() AS c,
       countIf(error = 1) AS e,
       sum(elapsed_ms) AS s,
       quantilesDDState(0.01, 0.5, 0.95, 0.99)(elapsed_ms) AS q
FROM {db}.{p}xlog
WHERE app_id IN {apps:Array(UInt32)} AND kind IN {kinds:Array(String)}
  AND ts >= {from:DateTime64(3, 'UTC')} AND ts < {to:DateTime64(3, 'UTC')}
GROUP BY a
