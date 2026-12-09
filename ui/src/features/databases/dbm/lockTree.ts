// SPDX-License-Identifier: Apache-2.0
//
// Lock chains of an activity snapshot (docs/21 §1 "활성 연결(잠금 사슬)", §3.1, ADR-0011 C-306):
// who blocks whom, as a forest whose roots are the root blockers (sessions that hold locks others
// wait for and wait for nobody themselves). An operator in an outage reads the first root: it is
// the one blocking the most sessions, then the one blocking for the longest.
//
// Rules:
//   - Only sessions in a chain are in the forest (blocked, or blocking someone).
//   - A session waiting for several sessions hangs under its first blocker (by the order the
//     database reported them) and lists the others (`alsoBlockedBy`), so no session appears twice
//     and the tree stays finite.
//   - A blocker missing from the snapshot (an idle session the collector left out, a background
//     process) becomes a placeholder root, so the chain is never cut off at the top.
//   - A cycle (a deadlock caught in the snapshot before the engine resolved it) is broken at its
//     member with the smallest id, which becomes the root; every member is marked `inCycle`.
//   - Depth and size are bounded (a broken report must not hang the page).
//
// The input is any session shape: `key` tells the forest its id, blockers and waited time.

/** Deepest chain level kept; deeper sessions hang at this level (and are counted). */
export const LOCK_TREE_MAX_DEPTH = 32;
/** Most nodes kept in a forest. */
export const LOCK_TREE_MAX_NODES = 2_000;

export interface LockKey {
  readonly id: string;
  /** Sessions holding the locks this one waits for, in the database's order. */
  readonly blockedBy: readonly string[];
  /** How long it has been waiting (ms), or null when unknown or not waiting. */
  readonly waitMs: number | null;
}

export interface LockNode<T> {
  readonly id: string;
  /** The session, or null for a blocker that is not in the snapshot. */
  readonly session: T | null;
  readonly depth: number;
  readonly children: LockNode<T>[];
  /** The other sessions this one also waits for (besides its parent). */
  readonly alsoBlockedBy: readonly string[];
  /** Sessions below it (all levels). */
  readonly blockedTotal: number;
  /** The longest wait among the sessions below it (ms), or null. */
  readonly maxWaitMs: number | null;
  /** Its own wait (ms), or null. */
  readonly waitMs: number | null;
  /** It is part of a blocking cycle. */
  readonly inCycle: boolean;
}

export interface LockForest<T> {
  /** Root blockers, the most harmful first. */
  readonly roots: readonly LockNode<T>[];
  /** Sessions waiting for another session. */
  readonly blockedCount: number;
  /** Blocking cycles found, each as its member ids (sorted). */
  readonly cycles: readonly (readonly string[])[];
  /** Nodes left out at the size bound. */
  readonly omitted: number;
}

interface Mutable<T> {
  id: string;
  session: T | null;
  depth: number;
  children: Mutable<T>[];
  alsoBlockedBy: string[];
  blockedTotal: number;
  maxWaitMs: number | null;
  waitMs: number | null;
  inCycle: boolean;
}

function compareIds(a: string, b: string): number {
  // Numeric ids (PostgreSQL pids, SQL Server session ids) in number order, the rest as text.
  const na = Number(a);
  const nb = Number(b);
  if (Number.isFinite(na) && Number.isFinite(nb) && a.trim() !== '' && b.trim() !== '') {
    return na - nb;
  }
  return a.localeCompare(b);
}

/** The lock forest of a snapshot. */
export function buildLockForest<T>(
  sessions: readonly T[],
  key: (session: T) => LockKey,
): LockForest<T> {
  const byId = new Map<string, { session: T; key: LockKey }>();
  for (const session of sessions) {
    const k = key(session);
    if (!byId.has(k.id)) {
      byId.set(k.id, { session, key: k });
    }
  }
  // The primary blocker of each blocked session (its first blocker that is not itself).
  const parentOf = new Map<string, string>();
  const others = new Map<string, string[]>();
  let blockedCount = 0;
  for (const [id, { key: k }] of byId) {
    const blockers = k.blockedBy.filter((b, i) => b !== id && k.blockedBy.indexOf(b) === i);
    if (blockers.length === 0) {
      continue;
    }
    blockedCount += 1;
    const first = blockers[0];
    if (first !== undefined) {
      parentOf.set(id, first);
      others.set(id, blockers.slice(1));
    }
  }
  // Cycles along the primary-blocker links: break each at its smallest member.
  const cycles: string[][] = [];
  const inCycle = new Set<string>();
  const settled = new Set<string>();
  for (const start of parentOf.keys()) {
    if (settled.has(start)) {
      continue;
    }
    const path: string[] = [];
    const onPath = new Map<string, number>();
    let current: string | undefined = start;
    while (current !== undefined && !settled.has(current) && !onPath.has(current)) {
      onPath.set(current, path.length);
      path.push(current);
      current = parentOf.get(current);
    }
    if (current !== undefined && onPath.has(current)) {
      const members = path.slice(onPath.get(current)).sort(compareIds);
      cycles.push(members);
      for (const m of members) {
        inCycle.add(m);
      }
      const root = members[0];
      if (root !== undefined) {
        parentOf.delete(root);
      }
    }
    for (const id of path) {
      settled.add(id);
    }
  }
  // Nodes of every session in a chain, and placeholders for blockers outside the snapshot.
  const nodes = new Map<string, Mutable<T>>();
  const nodeOf = (id: string): Mutable<T> => {
    let node = nodes.get(id);
    if (node === undefined) {
      const entry = byId.get(id);
      node = {
        id,
        session: entry?.session ?? null,
        depth: 0,
        children: [],
        alsoBlockedBy: others.get(id) ?? [],
        blockedTotal: 0,
        maxWaitMs: null,
        waitMs: entry?.key.waitMs ?? null,
        inCycle: inCycle.has(id),
      };
      nodes.set(id, node);
    }
    return node;
  };
  for (const [child, parent] of parentOf) {
    nodeOf(parent).children.push(nodeOf(child));
  }
  for (const id of inCycle) {
    nodeOf(id);
  }
  const roots = [...nodes.values()].filter((node) => !parentOf.has(node.id));
  // Depths, totals and the size bound, from the roots down (iteratively: chains can be long).
  let kept = 0;
  let omitted = 0;
  const finish = (root: Mutable<T>): void => {
    const order: Mutable<T>[] = [];
    const stack: Mutable<T>[] = [root];
    root.depth = 0;
    while (stack.length > 0) {
      const node = stack.pop();
      if (node === undefined) {
        break;
      }
      order.push(node);
      node.children.sort((a, b) => (b.waitMs ?? -1) - (a.waitMs ?? -1) || compareIds(a.id, b.id));
      const keep: Mutable<T>[] = [];
      for (const child of node.children) {
        if (kept >= LOCK_TREE_MAX_NODES) {
          omitted += 1;
          continue;
        }
        kept += 1;
        keep.push(child);
      }
      node.children = keep;
      for (const child of node.children) {
        child.depth = Math.min(node.depth + 1, LOCK_TREE_MAX_DEPTH);
        stack.push(child);
      }
    }
    for (let i = order.length - 1; i >= 0; i -= 1) {
      const node = order[i];
      if (node === undefined) {
        continue;
      }
      let total = 0;
      let maxWait: number | null = null;
      for (const child of node.children) {
        total += 1 + child.blockedTotal;
        for (const wait of [child.waitMs, child.maxWaitMs]) {
          if (wait !== null && (maxWait === null || wait > maxWait)) {
            maxWait = wait;
          }
        }
      }
      node.blockedTotal = total;
      node.maxWaitMs = maxWait;
    }
  };
  for (const root of roots) {
    kept += 1;
    finish(root);
  }
  roots.sort(
    (a, b) =>
      b.blockedTotal - a.blockedTotal ||
      (b.maxWaitMs ?? -1) - (a.maxWaitMs ?? -1) ||
      compareIds(a.id, b.id),
  );
  return { roots, blockedCount, cycles, omitted };
}

/** The nodes of a forest in display order with their depth (for a flat, virtualisable list). */
export function flattenForest<T>(
  roots: readonly LockNode<T>[],
  collapsed: ReadonlySet<string> = new Set(),
): LockNode<T>[] {
  const out: LockNode<T>[] = [];
  const stack: LockNode<T>[] = [...roots].reverse();
  while (stack.length > 0) {
    const node = stack.pop();
    if (node === undefined) {
      break;
    }
    out.push(node);
    if (!collapsed.has(node.id)) {
      for (let i = node.children.length - 1; i >= 0; i -= 1) {
        const child = node.children[i];
        if (child !== undefined) {
          stack.push(child);
        }
      }
    }
  }
  return out;
}
