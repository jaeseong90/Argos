// SPDX-License-Identifier: Apache-2.0
//
// T-UI-505 to T-UI-507: the side-by-side plan comparison (docs/26 §2.3, ADR-0011 C-326): two
// plans aligned node by node, a scan that became an index access shown as one changed step, the
// steps only one plan has as added or removed, estimates that moved twofold or more, and the
// "only differences" view keeping the path to every difference.
// Requirements (test/README.md §5): { type: 'req', description: 'C-326' }
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';
import type { PlanCategory, PlanNode, PlanView } from '../dbm/planTree';

import { diffPlans, differingRows, ESTIMATE_FACTOR, pairChildren, ratio } from './planCompare';

function node(
  id: string,
  operation: string,
  category: PlanCategory,
  options: {
    object?: string;
    index?: string;
    cost?: number | null;
    rows?: number | null;
    children?: PlanNode[];
  } = {},
): PlanNode {
  return {
    id,
    operation: untrusted(operation),
    category,
    object: options.object === undefined ? null : untrusted(options.object),
    index: options.index === undefined ? null : untrusted(options.index),
    totalCost: options.cost ?? null,
    ownCost: null,
    rows: options.rows ?? null,
    details: [],
    children: options.children ?? [],
  };
}

function plan(root: PlanNode): PlanView {
  let count = 0;
  const walk = (n: PlanNode): void => {
    count += 1;
    n.children.forEach(walk);
  };
  walk(root);
  return { root, totalCost: root.totalCost, nodeCount: count };
}

const BEFORE = plan(
  node('0', 'Hash Join', 'join', {
    cost: 100,
    rows: 1000,
    children: [
      node('0.0', 'Seq Scan', 'scan', { object: 'orders', cost: 60, rows: 1000 }),
      node('0.1', 'Seq Scan', 'scan', { object: 'customers', cost: 30, rows: 50 }),
    ],
  }),
);

const AFTER = plan(
  node('0', 'Hash Join', 'join', {
    cost: 400,
    rows: 1100,
    children: [
      node('0.0', 'Index Scan', 'index', {
        object: 'orders',
        index: 'orders_pkey',
        cost: 20,
        rows: 1000,
      }),
      node('0.1', 'Seq Scan', 'scan', { object: 'customers', cost: 30, rows: 50 }),
      node('0.2', 'Sort', 'sort', { cost: 340, rows: 1100 }),
    ],
  }),
);

describe('T-UI-505 two plans aligned node by node', () => {
  it('T-UI-505 the same plan is all same, with no estimate change and a total ratio of 1', () => {
    const diff = diffPlans(BEFORE, BEFORE);
    expect(diff.rows.map((r) => r.status)).toEqual(['same', 'same', 'same']);
    expect(diff.rows.map((r) => r.depth)).toEqual([0, 1, 1]);
    expect([diff.changed, diff.added, diff.removed, diff.estimates]).toEqual([0, 0, 0, 0]);
    expect(diff.totalCostRatio).toBe(1);
    expect(differingRows(diff.rows)).toEqual([]);
  });

  it('T-UI-505 a missing plan makes every node of the other added or removed', () => {
    expect(diffPlans(null, AFTER).rows.map((r) => r.status)).toEqual([
      'added',
      'added',
      'added',
      'added',
    ]);
    const gone = diffPlans(BEFORE, null);
    expect(gone.removed).toBe(3);
    expect(gone.totalCostRatio).toBeNull();
    expect(diffPlans(null, null).rows).toEqual([]);
  });
});

describe('T-UI-506 a changed step, added and removed steps', () => {
  it('T-UI-506 a table scan that became an index scan of the same table is one changed row', () => {
    const diff = diffPlans(BEFORE, AFTER);
    const rows = diff.rows.map((r) => [
      r.status,
      r.before === null ? null : String(r.before.operation),
      r.after === null ? null : String(r.after.operation),
    ]);
    expect(rows).toEqual([
      ['same', 'Hash Join', 'Hash Join'],
      ['changed', 'Seq Scan', 'Index Scan'],
      ['same', 'Seq Scan', 'Seq Scan'],
      ['added', null, 'Sort'],
    ]);
    expect([diff.changed, diff.added, diff.removed]).toEqual([1, 1, 0]);
  });

  it('T-UI-506 children are matched by operation, table and index first, the rest in order', () => {
    const a = [
      node('a', 'Seq Scan', 'scan', { object: 't1' }),
      node('b', 'Nested Loop', 'join'),
      node('c', 'Aggregate', 'aggregate'),
    ];
    const b = [
      node('x', 'Nested Loop', 'join'),
      node('y', 'Aggregate', 'aggregate'),
      node('z', 'Materialize', 'other'),
    ];
    const pairs = pairChildren(a, b).map((p) => [p.before?.id ?? null, p.after?.id ?? null]);
    expect(pairs).toEqual([
      ['a', null],
      ['b', 'x'],
      ['c', 'y'],
      [null, 'z'],
    ]);
    // Two "other" nodes are not one changed node unless they read the same object.
    expect(
      pairChildren([node('p', 'Limit', 'other')], [node('q', 'Unique', 'other')]).map((p) => [
        p.before?.id ?? null,
        p.after?.id ?? null,
      ]),
    ).toEqual([
      ['p', null],
      [null, 'q'],
    ]);
  });
});

describe('T-UI-507 moved estimates and the differences view', () => {
  it('T-UI-507 a cost or row estimate that moved twofold or more is marked; the total ratio is after / before', () => {
    const diff = diffPlans(BEFORE, AFTER);
    expect(ESTIMATE_FACTOR).toBe(2);
    const join = diff.rows[0];
    const scan = diff.rows[1];
    const same = diff.rows[2];
    expect(join?.costRatio).toBe(4);
    expect(join?.estimateChanged).toBe(true);
    expect(scan?.costRatio).toBeCloseTo(1 / 3, 6);
    expect(scan?.estimateChanged).toBe(true);
    expect(same?.estimateChanged).toBe(false);
    expect(diff.estimates).toBe(2);
    expect(diff.totalCostRatio).toBe(4);
    expect(ratio(0, 10)).toBeNull();
    expect(ratio(10, null)).toBeNull();
    const fromZero = diffPlans(
      plan(node('0', 'Seq Scan', 'scan', { object: 't', rows: 0 })),
      plan(node('0', 'Seq Scan', 'scan', { object: 't', rows: 5 })),
    );
    expect(fromZero.rows[0]?.estimateChanged).toBe(true);
  });

  it('T-UI-507 only differences keeps each difference with the path to it', () => {
    const deep = plan(
      node('0', 'Limit', 'other', {
        children: [
          node('0.0', 'Sort', 'sort', {
            children: [node('0.0.0', 'Seq Scan', 'scan', { object: 't', rows: 10 })],
          }),
          node('0.1', 'Result', 'other'),
        ],
      }),
    );
    const changed = plan(
      node('0', 'Limit', 'other', {
        children: [
          node('0.0', 'Sort', 'sort', {
            children: [node('0.0.0', 'Seq Scan', 'scan', { object: 't', rows: 100 })],
          }),
          node('0.1', 'Result', 'other'),
        ],
      }),
    );
    const diff = diffPlans(deep, changed);
    expect(diff.rows.map((r) => r.estimateChanged)).toEqual([false, false, true, false]);
    expect(differingRows(diff.rows).map((r) => r.after?.id)).toEqual(['0', '0.0', '0.0.0']);
  });
});
