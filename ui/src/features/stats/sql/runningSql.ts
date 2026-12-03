// SPDX-License-Identifier: Apache-2.0
//
// "Running now" of the SQL statistics (docs/15 §9.13 "SQL 통계", ADR-0010 C-265 (4)): the requests
// of the latest active snapshot (docs/14 §4.9, the `active` topic) that are running a SQL statement
// (state SQL, docs/11 ActiveState IN_SQL), grouped by the statement text the agent reports
// (`state_detail`, cut at 2 KB by the agent). Per group: how many requests run it, the longest
// elapsed time at the snapshot and the instances. When the same statement runs in 3 or more
// requests at once and the longest has run 3 s or more, the group carries "possible lock wait":
// requests piling up on one statement is what a lock looks like from the application. Database
// internal locks and sessions are database monitoring and stay outside Argos (C-265 (4)).
import type { ActiveInstance, ActiveItem, ActiveTransactions } from '../../../api/active';
import type { Untrusted } from '../../../api/untrusted';

/** The active state of a request running a SQL statement (IN_SQL). */
export const RUNNING_SQL_STATE = 'SQL';
/** Concurrent requests on one statement from which a lock wait is suspected. */
export const LOCK_WAIT_MIN_REQUESTS = 3;
/** Longest elapsed time (ms) from which a lock wait is suspected. */
export const LOCK_WAIT_MIN_ELAPSED_MS = 3000;
/** Groups shown on the card; the rest are counted ("N more statements"). */
export const RUNNING_SQL_MAX_GROUPS = 5;

export interface RunningInstance {
  readonly instanceId: number;
  readonly name: Untrusted | null;
  readonly count: number;
}

export interface RunningSqlGroup {
  /** The statement text (null: the agent sent none). */
  readonly sql: Untrusted | null;
  readonly count: number;
  readonly longestMs: number;
  /** Instances running it, most requests first. */
  readonly instances: readonly RunningInstance[];
  readonly lockWait: boolean;
}

export interface RunningSql {
  readonly groups: readonly RunningSqlGroup[];
  /** Requests running SQL in the snapshot. */
  readonly requests: number;
}

function stateOf(item: ActiveItem): string {
  return item.state.toUpperCase();
}

/** The SQL groups of a snapshot: most requests first, then the longest elapsed. */
export function runningSql(snapshot: ActiveTransactions | null | undefined): RunningSql {
  if (snapshot === null || snapshot === undefined) {
    return { groups: [], requests: 0 };
  }
  const names = new Map<number, ActiveInstance['name']>();
  for (const instance of snapshot.per_instance) {
    names.set(instance.instance_id, instance.name);
  }
  const groups = new Map<
    string,
    { sql: Untrusted | null; count: number; longestMs: number; instances: Map<number, number> }
  >();
  let requests = 0;
  for (const item of snapshot.items) {
    if (stateOf(item) !== RUNNING_SQL_STATE) {
      continue;
    }
    requests += 1;
    const key = item.state_detail ?? '';
    const group = groups.get(key) ?? {
      sql: item.state_detail,
      count: 0,
      longestMs: 0,
      instances: new Map<number, number>(),
    };
    group.count += 1;
    group.longestMs = Math.max(group.longestMs, item.elapsed_ms);
    group.instances.set(item.instance_id, (group.instances.get(item.instance_id) ?? 0) + 1);
    groups.set(key, group);
  }
  const out: RunningSqlGroup[] = [...groups.values()].map((group) => ({
    sql: group.sql,
    count: group.count,
    longestMs: group.longestMs,
    instances: [...group.instances.entries()]
      .map(([instanceId, count]) => ({ instanceId, name: names.get(instanceId) ?? null, count }))
      .sort((a, b) => b.count - a.count || a.instanceId - b.instanceId),
    lockWait: isLockWait(group.count, group.longestMs),
  }));
  out.sort((a, b) => b.count - a.count || b.longestMs - a.longestMs);
  return { groups: out, requests };
}

/** The "possible lock wait" rule: ≥ 3 concurrent requests and the longest ≥ 3 s. */
export function isLockWait(count: number, longestMs: number): boolean {
  return count >= LOCK_WAIT_MIN_REQUESTS && longestMs >= LOCK_WAIT_MIN_ELAPSED_MS;
}
