// SPDX-License-Identifier: Apache-2.0
//
// Active-session snapshot view model (docs/21 §3.3, §8 (5), ADR-0011 C-306): the rows of the
// sessions tab and the lock chains, independent of the API shape (an adapter maps the API's
// snapshot onto these when it lands). Durations are measured from the snapshot time, not the
// browser clock, so a past snapshot reads the same at any time.
import type { Untrusted } from '../../../api/untrusted';

import type { LockKey } from './lockTree';
import { WAIT_GROUPS, type WaitGroupKey } from './waitGroups';

export const SESSION_STATES = ['active', 'idle_in_transaction', 'idle', 'other'] as const;
export type SessionStateKey = (typeof SESSION_STATES)[number];

/** Most sessions one snapshot shows (the collector keeps at most this many, docs/21 §3.3). */
export const SESSION_ROWS_MAX = 1_000;

export interface ActiveSessionView {
  /**
   * The engine's session id (PostgreSQL pid, MySQL processlist id, SQL Server session_id, Oracle
   * `sid,serial#`): the collectors build it from numbers, so it is used as a key and in links.
   */
  readonly id: string;
  readonly database: Untrusted | null;
  readonly user: Untrusted | null;
  readonly application: Untrusted | null;
  readonly client: Untrusted | null;
  readonly state: SessionStateKey;
  readonly background: boolean;
  readonly waitGroup: WaitGroupKey | null;
  readonly waitEvent: Untrusted | null;
  readonly transactionStart: number | null;
  readonly statementStart: number | null;
  readonly stateSince: number | null;
  /** The normalised query's signature (decimal), linking to the query page; null when unknown. */
  readonly signature: string | null;
  /** The normalised (masked) statement text. */
  readonly text: Untrusted | null;
  readonly textTruncated: boolean;
  /** The sessions this one waits for (empty when not blocked). */
  readonly blockedBy: readonly string[];
  /** The application whose name equals the session's program name (APM link), when known. */
  readonly app?: { readonly appId: number; readonly appName: Untrusted } | null;
}

export function parseSessionState(raw: string | null | undefined): SessionStateKey {
  const key = (raw ?? '')
    .trim()
    .toLowerCase()
    .replace(/[\s-]+/g, '_');
  return (SESSION_STATES as readonly string[]).includes(key) ? (key as SessionStateKey) : 'other';
}

/** Milliseconds from `since` to the snapshot time, or null. */
export function elapsedMs(since: number | null, at: number): number | null {
  return since === null ? null : Math.max(0, at - since);
}

/** The lock-tree key of a session: wait time = time in its current state while blocked. */
export function lockKeyOf(at: number): (session: ActiveSessionView) => LockKey {
  return (session) => ({
    id: session.id,
    blockedBy: session.blockedBy,
    waitMs:
      session.blockedBy.length > 0
        ? elapsedMs(session.stateSince ?? session.statementStart, at)
        : null,
  });
}

/** The ids of sessions that block another session in the snapshot (lock-chain roots and links). */
export function blockerIds(sessions: readonly ActiveSessionView[]): Set<string> {
  const out = new Set<string>();
  for (const s of sessions) {
    for (const b of s.blockedBy) {
      if (b !== s.id) {
        out.add(b);
      }
    }
  }
  return out;
}

export interface SessionCounts {
  readonly total: number;
  readonly byState: Readonly<Record<SessionStateKey, number>>;
  /** Active (non-background) sessions per wait group; a null group counts as cpu (on CPU). */
  readonly byWaitGroup: Readonly<Record<WaitGroupKey, number>>;
  readonly blocked: number;
  readonly blockers: number;
  readonly background: number;
}

export function countSessions(sessions: readonly ActiveSessionView[]): SessionCounts {
  const byState: Record<SessionStateKey, number> = {
    active: 0,
    idle_in_transaction: 0,
    idle: 0,
    other: 0,
  };
  const byWaitGroup = Object.fromEntries(WAIT_GROUPS.map((g) => [g, 0])) as Record<
    WaitGroupKey,
    number
  >;
  let blocked = 0;
  let background = 0;
  for (const s of sessions) {
    byState[s.state] += 1;
    if (s.background) {
      background += 1;
    } else if (s.state === 'active') {
      byWaitGroup[s.waitGroup ?? 'cpu'] += 1;
    }
    if (s.blockedBy.some((b) => b !== s.id)) {
      blocked += 1;
    }
  }
  return {
    total: sessions.length,
    byState,
    byWaitGroup,
    blocked,
    blockers: blockerIds(sessions).size,
    background,
  };
}

export interface SessionFilter {
  readonly db: string | null;
  readonly user: string | null;
  /** Free text: matches the id, application, client, wait event or statement text. */
  readonly q: string | null;
  readonly includeIdle: boolean;
  readonly includeBackground: boolean;
}

export function filterSessions(
  sessions: readonly ActiveSessionView[],
  filter: SessionFilter,
): ActiveSessionView[] {
  const q = filter.q?.trim().toLowerCase() ?? '';
  const blockers = blockerIds(sessions);
  return sessions.filter((s) => {
    // A blocker is always kept: hiding an idle-in-transaction blocker would hide the cause.
    const keep = blockers.has(s.id);
    if (!keep && !filter.includeIdle && s.state === 'idle') {
      return false;
    }
    if (!keep && !filter.includeBackground && s.background) {
      return false;
    }
    if (filter.db !== null && filter.db !== '' && s.database !== filter.db) {
      return false;
    }
    if (filter.user !== null && filter.user !== '' && s.user !== filter.user) {
      return false;
    }
    if (q === '') {
      return true;
    }
    return [s.id, s.application, s.client, s.waitEvent, s.text].some(
      (v) => v !== null && v.toLowerCase().includes(q),
    );
  });
}

export type SessionSortKey = 'duration' | 'transaction' | 'id' | 'state' | 'wait';

/** Sorts a copy: by statement duration (default), transaction age, id, state or wait group. */
export function sortSessions(
  sessions: readonly ActiveSessionView[],
  key: SessionSortKey,
  at: number,
  desc = true,
): ActiveSessionView[] {
  const value = (s: ActiveSessionView): number | string | null => {
    switch (key) {
      case 'duration':
        return elapsedMs(s.statementStart, at);
      case 'transaction':
        return elapsedMs(s.transactionStart, at);
      case 'id':
        return /^\d+$/.test(s.id) ? Number(s.id) : s.id;
      case 'state':
        return SESSION_STATES.indexOf(s.state);
      case 'wait':
        return s.waitGroup === null ? -1 : WAIT_GROUPS.indexOf(s.waitGroup);
    }
  };
  const sign = desc ? -1 : 1;
  return [...sessions].sort((a, b) => {
    const va = value(a);
    const vb = value(b);
    if (va === null || vb === null) {
      return va === vb ? 0 : va === null ? 1 : -1;
    }
    if (typeof va === 'number' && typeof vb === 'number') {
      return (va - vb) * sign || a.id.localeCompare(b.id);
    }
    return String(va).localeCompare(String(vb)) * sign;
  });
}

/** The distinct non-empty values of a field, sorted, for the filter selects. */
export function distinctValues(
  sessions: readonly ActiveSessionView[],
  field: 'database' | 'user',
): string[] {
  const out = new Set<string>();
  for (const s of sessions) {
    const v = s[field];
    if (v !== null && v !== '') {
      out.add(v);
    }
  }
  return [...out].sort((a, b) => a.localeCompare(b));
}
