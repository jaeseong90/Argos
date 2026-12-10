-- SPDX-License-Identifier: Apache-2.0
--
-- DBM live sessions across databases (docs/26 section 2.1.2, ADR-0011 C-326): the root blockers of
-- the newest snapshot of each database in [since, at] (a session that blocks others and waits on
-- none), with the longest wait of the sessions it blocks directly, most blocked first.
-- @tables dbm_activity
SELECT r.entity_id AS en, r.ts AS ts, r.session_id AS sid, r.database AS database, r.user AS user,
       r.application AS application, r.client_addr AS client, toString(r.state) AS state,
       toString(r.wait_group) AS wait_group, r.query_signature AS s, r.blocking_count AS blocked,
       r.statement_elapsed_ms AS statement_ms, r.transaction_elapsed_ms AS transaction_ms,
       w.longest_wait_ms AS longest_wait_ms
FROM (
  SELECT * FROM {db}.{p}dbm_activity
  WHERE entity_id IN {entities:Array(UInt64)} AND kind = 'session' AND root_blocker = 1
    AND ts >= {since:DateTime('UTC')} AND ts <= {at:DateTime('UTC')}
    AND (entity_id, ts) IN (
    SELECT entity_id, max(ts) FROM {db}.{p}dbm_activity
    WHERE entity_id IN {entities:Array(UInt64)} AND kind = 'snapshot'
      AND ts >= {since:DateTime('UTC')} AND ts <= {at:DateTime('UTC')}
    GROUP BY entity_id)
) AS r
LEFT JOIN (
  SELECT entity_id, ts, blocker, max(greatest(state_elapsed_ms, statement_elapsed_ms)) AS longest_wait_ms
  FROM {db}.{p}dbm_activity
  ARRAY JOIN blocked_by AS blocker
  WHERE entity_id IN {entities:Array(UInt64)} AND kind = 'session'
    AND ts >= {since:DateTime('UTC')} AND ts <= {at:DateTime('UTC')}
    AND (entity_id, ts) IN (
    SELECT entity_id, max(ts) FROM {db}.{p}dbm_activity
    WHERE entity_id IN {entities:Array(UInt64)} AND kind = 'snapshot'
      AND ts >= {since:DateTime('UTC')} AND ts <= {at:DateTime('UTC')}
    GROUP BY entity_id)
  GROUP BY entity_id, ts, blocker
) AS w ON w.entity_id = r.entity_id AND w.ts = r.ts AND w.blocker = r.session_id
ORDER BY blocked DESC, longest_wait_ms DESC, en, sid
LIMIT {limit:UInt32}
