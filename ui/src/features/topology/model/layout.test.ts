// SPDX-License-Identifier: Apache-2.0
//
// T-UI-402 (C-322, docs/25 §2.3): the automatic layout is deterministic (the same picture whatever
// the input order), layers run top to bottom (edge devices above switches above unmanaged
// neighbours), no two nodes share a place, a barycentre sweep keeps linked nodes close, a wide
// layer wraps, and more than 200 nodes are drawn in namespace blocks.
// T-UI-403 (C-322, docs/25 §2.3): manual positions: saved points snap to the grid and win, a new
// device takes its automatic point clear of the saved ones and is marked new, the saved layout is
// bounded (600 entries) and a malformed saved layout is ignored; fit and focus views.
// Requirements (test/README.md §5): { type: 'req', description: 'C-322' }
import { describe, expect, it } from 'vitest';

import { campusGraph, estateGraph, node } from '../testing/fixtures';

import { bundleLinks, type TopoGraph } from './graph';
import {
  autoLayout,
  boundsOf,
  fitView,
  focusView,
  GRID,
  GROUP_THRESHOLD,
  layoutToSave,
  MAX_PER_ROW,
  mergePositions,
  namespaceGroups,
  savedPositions,
  snapToGrid,
  type LayoutInput,
} from './layout';

function inputOf(graph: TopoGraph): LayoutInput {
  return {
    nodes: graph.nodes,
    links: bundleLinks(graph.links).map((b) => ({ a: b.a, b: b.b })),
    dependencies: graph.dependencies,
  };
}

function shuffled<T>(items: readonly T[], seed: number): T[] {
  const out = [...items];
  let s = seed;
  for (let i = out.length - 1; i > 0; i -= 1) {
    s = (s * 1103515245 + 12345) % 2147483648;
    const j = s % (i + 1);
    const tmp = out[i] as T;
    out[i] = out[j] as T;
    out[j] = tmp;
  }
  return out;
}

describe('T-UI-402 automatic layout', () => {
  it('gives the same positions whatever the input order', () => {
    const g = campusGraph();
    const first = autoLayout(inputOf(g));
    for (const seed of [1, 7, 42]) {
      const again = autoLayout({
        nodes: shuffled(g.nodes, seed),
        links: shuffled(inputOf(g).links, seed + 1),
        dependencies: [],
      });
      expect([...again.positions].sort()).toEqual([...first.positions].sort());
    }
  });

  it('draws layers top to bottom and never two nodes on one point', () => {
    const { positions } = autoLayout(inputOf(campusGraph()));
    const y = (id: string): number => positions.get(id)?.y ?? Number.NaN;
    expect(y('rtr-1')).toBe(y('fw-1'));
    expect(y('core-1')).toBeGreaterThan(y('fw-1'));
    expect(y('acc-1')).toBeGreaterThan(y('core-1'));
    expect(y('ap-1')).toBeGreaterThan(y('acc-1'));
    expect(y('chassis:aa')).toBeGreaterThan(y('ap-1'));
    const keys = [...positions.values()].map((p) => `${String(p.x)},${String(p.y)}`);
    expect(new Set(keys).size).toBe(keys.length);
  });

  it('keeps a node under the parent it links to (barycentre)', () => {
    // Two cores, each with its own access switch: the access switch of core "a" (named "z..." so
    // the name order alone would put it on the right) goes under core "a".
    const nodes = [
      node('r', { type: 'router' }),
      node('ca', { name: 'core-a' }),
      node('cb', { name: 'core-b' }),
      node('xa', { name: 'z-access' }),
      node('xb', { name: 'a-access' }),
    ];
    const links = [
      { a: 'r', b: 'ca' },
      { a: 'r', b: 'cb' },
      { a: 'ca', b: 'xa' },
      { a: 'cb', b: 'xb' },
    ];
    const { positions } = autoLayout({ nodes, links, dependencies: [] });
    expect(positions.get('xa')?.x).toBeLessThan(positions.get('xb')?.x ?? 0);
    expect(positions.get('ca')?.x).toBeLessThan(positions.get('cb')?.x ?? 0);
  });

  it('wraps a layer wider than the row limit into several rows', () => {
    const g = estateGraph(MAX_PER_ROW * 2 + 3, 1);
    // No links: every switch in one layer.
    const { positions } = autoLayout({ nodes: g.nodes, links: [], dependencies: [] });
    const rows = new Set([...positions.values()].map((p) => p.y));
    expect(rows.size).toBe(3);
  });

  it('draws more than 200 nodes in namespace blocks', () => {
    const g = estateGraph(GROUP_THRESHOLD + 40, 4);
    const result = autoLayout(inputOf(g));
    expect(result.blocks.map((b) => b.namespace)).toEqual(['ns-0', 'ns-1', 'ns-2', 'ns-3']);
    expect(result.positions.size).toBe(g.nodes.length);
    // Every node lies inside its namespace's block, and blocks do not overlap.
    for (const n of g.nodes) {
      const p = result.positions.get(n.id);
      const block = result.blocks.find((b) => b.namespace === n.namespace);
      expect(p).toBeDefined();
      expect(block).toBeDefined();
      if (p !== undefined && block !== undefined) {
        expect(p.x).toBeGreaterThanOrEqual(block.x);
        expect(p.x).toBeLessThanOrEqual(block.x + block.width);
        expect(p.y).toBeGreaterThanOrEqual(block.y);
        expect(p.y).toBeLessThanOrEqual(block.y + block.height);
      }
    }
    for (const a of result.blocks) {
      for (const b of result.blocks) {
        if (a === b) continue;
        const apart =
          a.x + a.width <= b.x ||
          b.x + b.width <= a.x ||
          a.y + a.height <= b.y ||
          b.y + b.height <= a.y;
        expect(apart).toBe(true);
      }
    }
    // Deterministic too.
    expect(autoLayout(inputOf(g))).toEqual(result);
  });

  it('puts an unmanaged neighbour in the namespace of the device that sees it', () => {
    const groups = namespaceGroups({
      nodes: [
        node('a', { namespace: 'dc-2' }),
        node('u', { kind: 'unmanaged', state: 'unmanaged', namespace: null }),
      ],
      links: [{ a: 'a', b: 'u' }],
      dependencies: [],
    });
    expect(groups).toEqual([{ namespace: 'dc-2', nodes: expect.any(Array) as unknown }]);
    expect(groups[0]?.nodes.map((n) => n.id)).toEqual(['a', 'u']);
  });
});

describe('T-UI-403 manual positions, saved layout and views', () => {
  it('lets saved points win, snapped, and marks new devices placed clear of them', () => {
    const auto = new Map([
      ['a', { x: 100, y: 100 }],
      ['b', { x: 250, y: 100 }],
      ['c', { x: 400, y: 100 }],
    ]);
    const saved = new Map([
      ['a', { x: 403, y: 98 }],
      ['b', { x: 251, y: 239 }],
      ['gone', { x: 0, y: 0 }],
    ]);
    const { positions, fresh } = mergePositions(auto, saved);
    expect(positions.get('a')).toEqual({ x: 400, y: 100 });
    expect(positions.get('b')).toEqual({ x: 260, y: 240 });
    expect(positions.has('gone')).toBe(false);
    expect([...fresh]).toEqual(['c']);
    // c's automatic point (400, 100) is where a was saved: nudged down the grid.
    const c = positions.get('c');
    expect(c?.x).toBe(400);
    expect(c?.y).toBeGreaterThanOrEqual(160);
  });

  it('keeps the automatic layout when nothing is saved', () => {
    const auto = new Map([['a', { x: 1, y: 2 }]]);
    const merged = mergePositions(auto, new Map());
    expect(merged.positions).toEqual(auto);
    expect(merged.fresh.size).toBe(0);
  });

  it('snaps to the grid and saves at most 600 entries', () => {
    expect(snapToGrid({ x: 29, y: -31 })).toEqual({ x: 20, y: -40 });
    expect(GRID).toBe(20);
    const many = new Map<string, { x: number; y: number }>();
    for (let i = 0; i < 700; i += 1) many.set(`n${String(i)}`, { x: i, y: i });
    expect(Object.keys(layoutToSave(many))).toHaveLength(600);
    expect(layoutToSave(new Map([['a', { x: 11, y: 9 }]]))).toEqual({ a: [20, 0] });
  });

  it('ignores malformed saved entries', () => {
    expect(savedPositions(null).size).toBe(0);
    expect(savedPositions('x').size).toBe(0);
    const parsed = savedPositions({ a: [1, 2], b: ['1', 2], c: [Number.NaN, 1], d: 3 });
    expect([...parsed.keys()]).toEqual(['a']);
  });

  it('fits the drawing into the view and focuses a point', () => {
    const box = boundsOf(
      new Map([
        ['a', { x: 0, y: 0 }],
        ['b', { x: 1000, y: 500 }],
      ]),
    );
    const view = fitView(box, 800, 400);
    expect(view.k).toBeLessThan(1);
    // The box centre lands on the view centre.
    expect(500 * view.k + view.x).toBeCloseTo(400);
    expect(250 * view.k + view.y).toBeCloseTo(200);
    expect(fitView(null, 800, 400)).toEqual({ x: 0, y: 0, k: 1 });
    const focus = focusView({ x: 100, y: 50 }, 800, 400, 1.2);
    expect(100 * focus.k + focus.x).toBeCloseTo(400);
    expect(50 * focus.k + focus.y).toBeCloseTo(200);
  });
});
