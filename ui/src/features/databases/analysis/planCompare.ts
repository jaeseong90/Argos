// SPDX-License-Identifier: Apache-2.0
//
// Side-by-side plan comparison (docs/26 §2.1.5 and §2.3, ADR-0011 C-326): two plan trees of one
// query aligned node by node. The roots pair; under every pair the children pair by the longest
// common subsequence of their operation, object and index, then by position inside each gap when
// the two nodes share an operation family or an object (one node turned into another: changed);
// the rest is a node only before (removed) or only after (added). A paired node whose operation,
// object or index differ is changed; its cost and row estimates are compared either way and a
// factor of two or more marks an estimate change. The rows are in display order (depth first), so
// a table can show the two plans next to each other with the differences marked in text.
import type { PlanCategory, PlanNode, PlanView } from '../dbm/planTree';

/** How a row of the comparison differs. */
export type PlanDiffStatus = 'same' | 'changed' | 'added' | 'removed';

export interface PlanDiffRow {
  /** Unique within the comparison (`b:<before id>|a:<after id>`). */
  readonly key: string;
  readonly depth: number;
  readonly before: PlanNode | null;
  readonly after: PlanNode | null;
  readonly status: PlanDiffStatus;
  /** after / before of the node's total cost (null: a side or a cost is missing, or before is 0). */
  readonly costRatio: number | null;
  /** after / before of the estimated rows (null as costRatio). */
  readonly rowsRatio: number | null;
  /** The cost or the row estimate moved by a factor of two or more. */
  readonly estimateChanged: boolean;
}

export interface PlanDiff {
  readonly rows: readonly PlanDiffRow[];
  readonly changed: number;
  readonly added: number;
  readonly removed: number;
  /** Rows whose estimates moved by a factor of two or more (any status but added or removed). */
  readonly estimates: number;
  /** after / before of the plans' total cost (null when a cost is missing or before is 0). */
  readonly totalCostRatio: number | null;
}

/** A ratio at or beyond this factor (or its inverse) marks an estimate change. */
export const ESTIMATE_FACTOR = 2;

/** Rows of a comparison at most (both plans are capped at PLAN_NODES_MAX nodes already). */
export const PLAN_DIFF_ROWS_MAX = 10_000;

function keyOf(node: PlanNode): string {
  return `${String(node.operation)}\u0000${String(node.object ?? '')}\u0000${String(node.index ?? '')}`;
}

/** Two nodes are one node that changed: same operation family or the same object. */
function similar(a: PlanNode, b: PlanNode): boolean {
  if (a.object !== null && b.object !== null && String(a.object) === String(b.object)) {
    return true;
  }
  return (
    sameFamily(a.category, b.category) && String(a.operation) !== '' && String(b.operation) !== ''
  );
}

function sameFamily(a: PlanCategory, b: PlanCategory): boolean {
  if (a === b) {
    return a !== 'other';
  }
  // A table scan that became an index access (or back) is the same step of the plan.
  const access = (c: PlanCategory) => c === 'scan' || c === 'index';
  return access(a) && access(b);
}

/** after / before, null when either is missing or before is not positive. */
export function ratio(before: number | null, after: number | null): number | null {
  if (before === null || after === null || !(before > 0) || !Number.isFinite(after)) {
    return null;
  }
  return after / before;
}

function moved(r: number | null, before: number | null, after: number | null): boolean {
  if (r !== null) {
    return r >= ESTIMATE_FACTOR || r <= 1 / ESTIMATE_FACTOR;
  }
  // From nothing to something (or back): a zero estimate that is no longer zero.
  return before !== null && after !== null && before === 0 && after > 0;
}

/** Index pairs of the longest common subsequence of a and b by key (ascending). */
function lcs(a: readonly PlanNode[], b: readonly PlanNode[]): [number, number][] {
  const n = a.length;
  const m = b.length;
  if (n === 0 || m === 0) {
    return [];
  }
  const ka = a.map(keyOf);
  const kb = b.map(keyOf);
  // Children lists are short; a quadratic table is fine (bounded by the node caps).
  const table: number[][] = Array.from({ length: n + 1 }, () => new Array<number>(m + 1).fill(0));
  for (let i = n - 1; i >= 0; i -= 1) {
    const row = table[i];
    const below = table[i + 1];
    if (row === undefined || below === undefined) {
      continue;
    }
    for (let j = m - 1; j >= 0; j -= 1) {
      row[j] = ka[i] === kb[j] ? (below[j + 1] ?? 0) + 1 : Math.max(below[j] ?? 0, row[j + 1] ?? 0);
    }
  }
  const out: [number, number][] = [];
  let i = 0;
  let j = 0;
  while (i < n && j < m) {
    if (ka[i] === kb[j]) {
      out.push([i, j]);
      i += 1;
      j += 1;
    } else if ((table[i + 1]?.[j] ?? 0) >= (table[i]?.[j + 1] ?? 0)) {
      i += 1;
    } else {
      j += 1;
    }
  }
  return out;
}

type Pair = { readonly before: PlanNode | null; readonly after: PlanNode | null };

/** The children of two paired nodes as pairs, in display order. */
export function pairChildren(a: readonly PlanNode[], b: readonly PlanNode[]): Pair[] {
  const anchors = lcs(a, b);
  const out: Pair[] = [];
  let i = 0;
  let j = 0;
  const gap = (iEnd: number, jEnd: number): void => {
    const restA = a.slice(i, iEnd);
    const restB = b.slice(j, jEnd);
    const usedB = new Set<number>();
    for (const left of restA) {
      let match = -1;
      for (let k = 0; k < restB.length; k += 1) {
        const right = restB[k];
        if (!usedB.has(k) && right !== undefined && similar(left, right)) {
          match = k;
          break;
        }
      }
      if (match >= 0) {
        // Anything after-only before the match keeps its place.
        for (let k = 0; k < match; k += 1) {
          const right = restB[k];
          if (!usedB.has(k) && right !== undefined) {
            usedB.add(k);
            out.push({ before: null, after: right });
          }
        }
        usedB.add(match);
        out.push({ before: left, after: restB[match] ?? null });
      } else {
        out.push({ before: left, after: null });
      }
    }
    restB.forEach((right, k) => {
      if (!usedB.has(k)) {
        out.push({ before: null, after: right });
      }
    });
  };
  for (const [ai, bj] of anchors) {
    gap(ai, bj);
    out.push({ before: a[ai] ?? null, after: b[bj] ?? null });
    i = ai + 1;
    j = bj + 1;
  }
  gap(a.length, b.length);
  return out;
}

function statusOf(before: PlanNode | null, after: PlanNode | null): PlanDiffStatus {
  if (before === null) {
    return 'added';
  }
  if (after === null) {
    return 'removed';
  }
  return keyOf(before) === keyOf(after) ? 'same' : 'changed';
}

/** The two plans aligned node by node (either may be missing: every node then added or removed). */
export function diffPlans(before: PlanView | null, after: PlanView | null): PlanDiff {
  const rows: PlanDiffRow[] = [];
  let changed = 0;
  let added = 0;
  let removed = 0;
  let estimates = 0;
  const stack: { pair: Pair; depth: number }[] = [];
  if (before !== null || after !== null) {
    stack.push({ pair: { before: before?.root ?? null, after: after?.root ?? null }, depth: 0 });
  }
  while (stack.length > 0 && rows.length < PLAN_DIFF_ROWS_MAX) {
    const item = stack.pop();
    if (item === undefined) {
      break;
    }
    const { pair, depth } = item;
    const status = statusOf(pair.before, pair.after);
    const costRatio = ratio(pair.before?.totalCost ?? null, pair.after?.totalCost ?? null);
    const rowsRatio = ratio(pair.before?.rows ?? null, pair.after?.rows ?? null);
    const estimateChanged =
      pair.before !== null &&
      pair.after !== null &&
      (moved(costRatio, pair.before.totalCost, pair.after.totalCost) ||
        moved(rowsRatio, pair.before.rows, pair.after.rows));
    if (status === 'changed') {
      changed += 1;
    } else if (status === 'added') {
      added += 1;
    } else if (status === 'removed') {
      removed += 1;
    }
    if (estimateChanged) {
      estimates += 1;
    }
    rows.push({
      key: `b:${pair.before?.id ?? '-'}|a:${pair.after?.id ?? '-'}`,
      depth,
      before: pair.before,
      after: pair.after,
      status,
      costRatio,
      rowsRatio,
      estimateChanged,
    });
    const kids =
      pair.before !== null && pair.after !== null
        ? pairChildren(pair.before.children, pair.after.children)
        : pair.before !== null
          ? pair.before.children.map((c) => ({ before: c, after: null }))
          : (pair.after?.children ?? []).map((c) => ({ before: null, after: c }));
    for (let k = kids.length - 1; k >= 0; k -= 1) {
      const kid = kids[k];
      if (kid !== undefined) {
        stack.push({ pair: kid, depth: depth + 1 });
      }
    }
  }
  return {
    rows,
    changed,
    added,
    removed,
    estimates,
    totalCostRatio: ratio(before?.totalCost ?? null, after?.totalCost ?? null),
  };
}

/** The rows that differ (any status but same, or a moved estimate) with their ancestors kept. */
export function differingRows(rows: readonly PlanDiffRow[]): PlanDiffRow[] {
  const keep = new Array<boolean>(rows.length).fill(false);
  const path: number[] = [];
  rows.forEach((row, i) => {
    while (path.length > row.depth) {
      path.pop();
    }
    path.push(i);
    if (row.status !== 'same' || row.estimateChanged) {
      for (const p of path) {
        keep[p] = true;
      }
    }
  });
  return rows.filter((_, i) => keep[i]);
}
