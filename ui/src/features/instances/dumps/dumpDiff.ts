// SPDX-License-Identifier: Apache-2.0
//
// Comparison of two thread dumps of the same instance (docs/15 §9.8 "두 덤프 비교", ADR-0010 C-266),
// computed in the browser from the two results of GET /commands/{id}/result (no server change):
// thread counts per state and their change, the threads present in both dumps with an identical
// stack (possibly stuck: the same frames in the same state at two moments), the threads that
// appeared and disappeared, and how the locks threads wait for changed (holder, waiters).
//
// A thread is the same thread in both dumps when its JVM thread id and its name match (ids are
// unique within one JVM; the name guards against a restart between the dumps reusing an id). A
// thread without an id is matched by its name and its position among threads of that name.
//
// "Possibly stuck" is emphasised only when the identical stack says something: a BLOCKED or
// RUNNABLE thread, or a thread that serves the same transaction in both dumps. A waiting thread
// with the same stack and no transaction is most often an idle pool thread: it is counted, not
// emphasised.
//
// Every string here is collected data (Untrusted): the view renders it through SafeText and
// CodeBlock only.
import type { CommandResultView } from '../../../api/commands';
import type { Untrusted } from '../../../api/untrusted';

import {
  buildDumpModel,
  lockId,
  STATE_GROUPS,
  type DumpModel,
  type DumpThread,
  type StateGroup,
} from './dumpModel';

/** Threads listed per section (new, gone, unchanged) before "and N more". */
export const DIFF_LIST_MAX = 100;

/** The change of one state's thread count. */
export interface StateChange {
  readonly group: StateGroup;
  readonly before: number;
  readonly after: number;
  readonly change: number;
}

/** A thread found in both dumps with an identical stack. */
export interface SameStackThread {
  readonly before: DumpThread;
  readonly after: DumpThread;
  /** Emphasised: BLOCKED or RUNNABLE, or the same transaction in both dumps. */
  readonly suspect: boolean;
  /** Why it is emphasised (null when it is not). */
  readonly reason: 'blocked' | 'runnable' | 'transaction' | null;
}

/** A thread found in both dumps whose state changed. */
export interface StateMove {
  readonly before: DumpThread;
  readonly after: DumpThread;
}

/** How a lock that some thread waits for changed between the dumps. */
export interface LockChange {
  /** Normalised lock id (dumpModel.lockId). */
  readonly lock: string;
  /** The lock as a dump wrote it. */
  readonly label: Untrusted;
  readonly holderBefore: DumpThread | null;
  readonly holderAfter: DumpThread | null;
  readonly waitersBefore: number;
  readonly waitersAfter: number;
  /** The same thread holds it in both dumps and threads wait for it in both: contention lasts. */
  readonly persistent: boolean;
  /** What changed: the lock is new or gone, the holder changed, or only the waiters. */
  readonly kind: 'new' | 'gone' | 'holder' | 'waiters' | 'same';
}

export interface DumpDiff {
  readonly before: DumpModel;
  readonly after: DumpModel;
  readonly totalChange: number;
  readonly states: readonly StateChange[];
  /** Emphasised threads with the same stack, BLOCKED first, then RUNNABLE, then transactions. */
  readonly suspects: readonly SameStackThread[];
  /** Threads with the same stack that are not emphasised (mostly idle pools). */
  readonly unchanged: readonly SameStackThread[];
  /** Threads in both dumps whose state changed (stack or state differ). */
  readonly moved: readonly StateMove[];
  readonly appeared: readonly DumpThread[];
  readonly disappeared: readonly DumpThread[];
  /** Locks with a holder or waiters in either dump, changed ones and lasting contention first. */
  readonly locks: readonly LockChange[];
  /** Either result was cut (by size or a stack at the depth limit). */
  readonly truncated: boolean;
}

/** The identity of a thread across dumps (see the file comment). */
export function threadIdentity(thread: DumpThread, occurrence: number): string {
  return thread.id === null
    ? `name:${thread.name}#${String(occurrence)}`
    : `id:${String(thread.id)}|${thread.name}`;
}

function byIdentity(threads: readonly DumpThread[]): Map<string, DumpThread> {
  const out = new Map<string, DumpThread>();
  const seen = new Map<string, number>();
  for (const thread of threads) {
    const n = seen.get(thread.name) ?? 0;
    seen.set(thread.name, n + 1);
    const key = threadIdentity(thread, thread.id === null ? n : 0);
    if (!out.has(key)) {
      out.set(key, thread);
    }
  }
  return out;
}

function sameStack(a: DumpThread, b: DumpThread): boolean {
  if (a.group !== b.group || a.frames.length !== b.frames.length || a.frames.length === 0) {
    return false;
  }
  for (let i = 0; i < a.frames.length; i += 1) {
    if (a.frames[i] !== b.frames[i]) {
      return false;
    }
  }
  return true;
}

function suspectReason(before: DumpThread, after: DumpThread): SameStackThread['reason'] {
  if (after.group === 'BLOCKED') {
    return 'blocked';
  }
  // The same request at the same frame twice says more than "running".
  if (after.txId !== null && after.txId === before.txId) {
    return 'transaction';
  }
  if (after.group === 'RUNNABLE') {
    return 'runnable';
  }
  return null;
}

const REASON_ORDER: Readonly<Record<NonNullable<SameStackThread['reason']>, number>> = {
  blocked: 0,
  transaction: 1,
  runnable: 2,
};

interface LockSide {
  readonly label: Untrusted;
  readonly holder: DumpThread | null;
  readonly waiters: number;
}

/** Every lock some thread holds while others wait, or that threads wait for, in one dump. */
function lockSides(model: DumpModel): Map<string, LockSide> {
  const out = new Map<string, LockSide>();
  for (const relation of model.locks) {
    out.set(relation.lock, {
      label: relation.label,
      holder: relation.holder,
      waiters: relation.waiters.length,
    });
  }
  return out;
}

function sameThread(a: DumpThread | null, b: DumpThread | null): boolean {
  if (a === null || b === null) {
    return a === b;
  }
  return a.id === b.id && a.name === b.name;
}

function lockChanges(before: DumpModel, after: DumpModel): LockChange[] {
  const a = lockSides(before);
  const b = lockSides(after);
  const ids = new Set<string>([...a.keys(), ...b.keys()]);
  const out: LockChange[] = [];
  for (const lock of ids) {
    const x = a.get(lock);
    const y = b.get(lock);
    const label = y?.label ?? x?.label;
    if (label === undefined) {
      continue;
    }
    const holderBefore = x?.holder ?? null;
    const holderAfter = y?.holder ?? null;
    const waitersBefore = x?.waiters ?? 0;
    const waitersAfter = y?.waiters ?? 0;
    const sameHolder = sameThread(holderBefore, holderAfter);
    const persistent =
      x !== undefined && y !== undefined && holderAfter !== null && sameHolder && waitersBefore > 0;
    let kind: LockChange['kind'];
    if (x === undefined) {
      kind = 'new';
    } else if (y === undefined) {
      kind = 'gone';
    } else if (!sameHolder) {
      kind = 'holder';
    } else if (waitersBefore !== waitersAfter) {
      kind = 'waiters';
    } else {
      kind = 'same';
    }
    out.push({
      lock,
      label,
      holderBefore,
      holderAfter,
      waitersBefore,
      waitersAfter,
      persistent,
      kind,
    });
  }
  // Lasting contention first, then by waiters now, then by the change of waiters.
  out.sort(
    (p, q) =>
      Number(q.persistent) - Number(p.persistent) ||
      q.waitersAfter - p.waitersAfter ||
      Math.abs(q.waitersAfter - q.waitersBefore) - Math.abs(p.waitersAfter - p.waitersBefore) ||
      p.lock.localeCompare(q.lock),
  );
  return out;
}

/**
 * The comparison of two dump results. `earlier` and `later` are the two results in time order
 * (the caller orders them by the dumps' times).
 */
export function diffDumps(
  earlier: Pick<CommandResultView, 'threads' | 'deadlocks' | 'truncated'>,
  later: Pick<CommandResultView, 'threads' | 'deadlocks' | 'truncated'>,
): DumpDiff {
  const before = buildDumpModel(earlier);
  const after = buildDumpModel(later);
  const states = STATE_GROUPS.map((group) => ({
    group,
    before: before.counts[group],
    after: after.counts[group],
    change: after.counts[group] - before.counts[group],
  }));
  const a = byIdentity(before.threads);
  const b = byIdentity(after.threads);
  const suspects: SameStackThread[] = [];
  const unchanged: SameStackThread[] = [];
  const moved: StateMove[] = [];
  const appeared: DumpThread[] = [];
  for (const [key, thread] of b) {
    const old = a.get(key);
    if (old === undefined) {
      appeared.push(thread);
    } else if (sameStack(old, thread)) {
      const reason = suspectReason(old, thread);
      const entry: SameStackThread = {
        before: old,
        after: thread,
        suspect: reason !== null,
        reason,
      };
      (reason === null ? unchanged : suspects).push(entry);
    } else {
      moved.push({ before: old, after: thread });
    }
  }
  const disappeared: DumpThread[] = [];
  for (const [key, thread] of a) {
    if (!b.has(key)) {
      disappeared.push(thread);
    }
  }
  suspects.sort(
    (p, q) =>
      REASON_ORDER[p.reason ?? 'runnable'] - REASON_ORDER[q.reason ?? 'runnable'] ||
      p.after.index - q.after.index,
  );
  return {
    before,
    after,
    totalChange: after.total - before.total,
    states,
    suspects,
    unchanged,
    moved,
    appeared,
    disappeared,
    locks: lockChanges(before, after),
    truncated: before.truncated || after.truncated,
  };
}

/** The lock a thread waits for, normalised (for the "waits for" text of a suspect). */
export function waitedLock(thread: DumpThread): string | null {
  return thread.waitingOn === null ? null : lockId(thread.waitingOn);
}
