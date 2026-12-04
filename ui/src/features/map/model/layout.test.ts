// SPDX-License-Identifier: Apache-2.0
//
// T-UI-030 (F-U11, docs/15 §9.15): the layered layout of the application map is deterministic (the
// same picture whatever the input order), puts every callee right of its callers, survives cycles
// and self-calls, never lets two nodes overlap, and parks nodes without edges on a grid below; the
// edge colour bands, widths and curves, and the remembered positions (bounded, per map).
// Requirements (test/README.md §5): { type: 'req', description: 'F-U11' }
import { beforeEach, describe, expect, it } from 'vitest';

import { bounds, layeredLayout, type LayoutEdge, type LayoutNode, type Point } from './layout';
import {
  edgeGeometry,
  edgeStub,
  edgeWidth,
  errorBand,
  EDGE_MAX_WIDTH,
  EDGE_MIN_WIDTH,
  STUB_LENGTH,
} from './mapModel';
import { MAX_SCOPES, readPositions, writePositions } from './positions';

export const REQ = { type: 'req', description: 'F-U11' };

function node(id: string, width = 200, height = 90): LayoutNode {
  return { id, width, height };
}

function overlaps(a: Point & LayoutNode, b: Point & LayoutNode): boolean {
  return a.x < b.x + b.width && b.x < a.x + a.width && a.y < b.y + b.height && b.y < a.y + a.height;
}

function boxes(nodes: readonly LayoutNode[], positions: ReadonlyMap<string, Point>) {
  return nodes.map((n) => {
    const p = positions.get(n.id);
    if (p === undefined) {
      throw new Error(`no position for ${n.id}`);
    }
    return { ...n, ...p };
  });
}

function expectNoOverlap(nodes: readonly LayoutNode[], positions: ReadonlyMap<string, Point>) {
  const placed = boxes(nodes, positions);
  for (let i = 0; i < placed.length; i += 1) {
    for (let j = i + 1; j < placed.length; j += 1) {
      const a = placed[i];
      const b = placed[j];
      if (a !== undefined && b !== undefined) {
        expect(overlaps(a, b), `${a.id} overlaps ${b.id}`).toBe(false);
      }
    }
  }
}

const NODES: readonly LayoutNode[] = [
  node('app:1'),
  node('app:2'),
  node('app:3'),
  node('db:9', 176, 56),
  node('ext:7', 176, 56),
  node('app:4'),
];
const EDGES: readonly LayoutEdge[] = [
  { from: 'app:4', to: 'app:1' },
  { from: 'app:1', to: 'app:2' },
  { from: 'app:1', to: 'app:3' },
  { from: 'app:2', to: 'db:9' },
  { from: 'app:3', to: 'db:9' },
  { from: 'app:3', to: 'ext:7' },
];

describe('layered layout (docs/15 §9.15)', () => {
  it('T-UI-030 places callers left of callees, layer by the longest path', () => {
    const result = layeredLayout(NODES, EDGES);
    expect(result.layers).toEqual([['app:4'], ['app:1'], ['app:2', 'app:3'], ['db:9', 'ext:7']]);
    for (const e of EDGES) {
      const from = result.positions.get(e.from);
      const to = result.positions.get(e.to);
      expect(from).toBeDefined();
      expect(to).toBeDefined();
      expect((to?.x ?? 0) > (from?.x ?? 0), `${e.from} -> ${e.to}`).toBe(true);
    }
    expectNoOverlap(NODES, result.positions);
  });

  it('T-UI-030 is deterministic: the same positions for any input order', () => {
    const a = layeredLayout(NODES, EDGES);
    const b = layeredLayout([...NODES].reverse(), [...EDGES].reverse());
    expect([...b.positions.entries()].sort()).toEqual([...a.positions.entries()].sort());
    expect(b.width).toBe(a.width);
    expect(b.height).toBe(a.height);
    // And on every run.
    expect(layeredLayout(NODES, EDGES).positions).toEqual(a.positions);
  });

  it('T-UI-030 breaks cycles and ignores self-calls and unknown nodes', () => {
    const nodes = [node('a'), node('b'), node('c')];
    const edges: LayoutEdge[] = [
      { from: 'a', to: 'b' },
      { from: 'b', to: 'c' },
      { from: 'c', to: 'a' },
      { from: 'b', to: 'b' },
      { from: 'b', to: 'ghost' },
    ];
    const result = layeredLayout(nodes, edges);
    expect(result.positions.size).toBe(3);
    expect(result.layers.flat().sort()).toEqual(['a', 'b', 'c']);
    // The DFS from "a" (id order) reverses c -> a: a, b, c left to right.
    expect(result.layerOf.get('a')).toBe(0);
    expect(result.layerOf.get('b')).toBe(1);
    expect(result.layerOf.get('c')).toBe(2);
    expectNoOverlap(nodes, result.positions);
  });

  it('T-UI-030 parks nodes without edges on a grid below the connected part, no overlaps', () => {
    const nodes = [...NODES, node('app:8'), node('app:9'), node('app:10'), node('app:11')];
    const result = layeredLayout(nodes, EDGES);
    const connected = bounds(NODES, result.positions);
    expect(connected).not.toBeNull();
    for (const id of ['app:8', 'app:9', 'app:10', 'app:11']) {
      expect(result.layerOf.has(id)).toBe(false);
      expect(result.positions.get(id)?.y ?? 0).toBeGreaterThan(connected?.maxY ?? 0);
    }
    expectNoOverlap(nodes, result.positions);
    const all = bounds(nodes, result.positions);
    expect(all?.maxX ?? 0).toBeLessThanOrEqual(result.width);
    expect(all?.maxY ?? 0).toBeLessThanOrEqual(result.height);
  });

  it('T-UI-030 handles a wide fan-out and an empty map without overlaps', () => {
    const nodes = [
      node('app:1'),
      ...Array.from({ length: 30 }, (_, i) => node(`db:${String(i)}`, 176, 56)),
    ];
    const edges = nodes.slice(1).map((n) => ({ from: 'app:1', to: n.id }));
    const result = layeredLayout(nodes, edges);
    expect(result.layers).toHaveLength(2);
    expectNoOverlap(nodes, result.positions);
    // The single caller is centred on the column of its callees.
    const callees = bounds(nodes.slice(1), result.positions);
    const caller = result.positions.get('app:1');
    expect(
      Math.abs((caller?.y ?? 0) + 45 - ((callees?.minY ?? 0) + (callees?.maxY ?? 0)) / 2),
    ).toBeLessThan(1);
    const empty = layeredLayout([], []);
    expect(empty.positions.size).toBe(0);
    expect(empty.layers).toEqual([]);
  });

  it('T-UI-030 orders a layer by the barycentre of its callers (fewer crossings)', () => {
    // a1 -> b2 and a2 -> b1: b1 follows a2 to the bottom.
    const nodes = [node('a1'), node('a2'), node('b1'), node('b2'), node('z')];
    const edges = [
      { from: 'z', to: 'a1' },
      { from: 'z', to: 'a2' },
      { from: 'a1', to: 'b2' },
      { from: 'a2', to: 'b1' },
    ];
    const result = layeredLayout(nodes, edges);
    expect(result.layers[1]).toEqual(['a1', 'a2']);
    expect(result.layers[2]).toEqual(['b2', 'b1']);
  });
});

describe('map layout bands (ADR-0010 C-271 round 3)', () => {
  const chain = Array.from({ length: 10 }, (_, i) => node(`n${String(i)}`, 200, 90));
  const chainEdges: LayoutEdge[] = chain
    .slice(1)
    .map((n, i) => ({ from: `n${String(i)}`, to: n.id }));

  it('T-UI-030 keeps one band without an aspect, wraps a long chain into bands for a wide view', () => {
    const flat = layeredLayout(chain, chainEdges);
    expect(new Set([...flat.positions.values()].map((p) => p.y)).size).toBe(1);
    const banded = layeredLayout(chain, chainEdges, { aspect: 2.4 });
    const ys = [...new Set([...banded.positions.values()].map((p) => p.y))];
    expect(ys.length).toBeGreaterThan(1);
    expect(banded.width).toBeLessThan(flat.width);
    expectNoOverlap(chain, banded.positions);
    // Layers stay in order inside a band and the bands follow each other top to bottom.
    const first = banded.positions.get('n0');
    const last = banded.positions.get('n9');
    expect(last?.y ?? 0).toBeGreaterThan(first?.y ?? 0);
    // Every band holds at least three layers.
    const perBand = [...banded.positions.values()].filter((p) => p.y === first?.y).length;
    expect(perBand).toBeGreaterThanOrEqual(3);
  });

  it('T-UI-030 does not band a short chain', () => {
    const short = chain.slice(0, 4);
    const result = layeredLayout(short, chainEdges.slice(0, 3), { aspect: 2.4 });
    expect(new Set([...result.positions.values()].map((p) => p.y)).size).toBe(1);
  });
});

describe('attached nodes, compact leaves and band numbers (UI review round 4)', () => {
  it("T-UI-030 puts an attached node right under its owner, in the owner's column, no layer of its own", () => {
    const apps = ['a1', 'a2', 'a3'].map((id) => node(id, 208, 104));
    const groups = ['g1', 'g2', 'g3'].map((id) => node(id, 208, 56));
    const edges: LayoutEdge[] = [
      { from: 'a1', to: 'a2' },
      { from: 'a2', to: 'a3' },
      { from: 'a1', to: 'g1' },
      { from: 'a2', to: 'g2' },
      { from: 'a3', to: 'g3' },
    ];
    const attach = new Map([
      ['g1', 'a1'],
      ['g2', 'a2'],
      ['g3', 'a3'],
    ]);
    const all = [...apps, ...groups];
    const attached = layeredLayout(all, edges, { attach, gapAttach: 16 });
    // Three layers (the applications), not six.
    expect(attached.layers).toEqual([['a1'], ['a2'], ['a3']]);
    for (const [child, owner] of attach) {
      const c = attached.positions.get(child);
      const o = attached.positions.get(owner);
      expect(c?.x, child).toBe(o?.x);
      expect(c?.y, child).toBe((o?.y ?? 0) + 104 + 16);
      expect(attached.layerOf.get(child)).toBe(attached.layerOf.get(owner));
      expect(attached.bandOf.get(child)).toBe(attached.bandOf.get(owner));
    }
    expectNoOverlap(all, attached.positions);
    const loose = layeredLayout(all, edges);
    expect(loose.layers.length).toBeGreaterThan(attached.layers.length);
    expect(attached.width).toBeLessThan(loose.width);
  });

  it('T-UI-030 ignores an attachment to an unknown or attached owner', () => {
    const nodes = [node('a'), node('b'), node('c', 200, 56)];
    const result = layeredLayout(nodes, [{ from: 'a', to: 'b' }], {
      attach: new Map([
        ['c', 'ghost'],
        ['b', 'c'],
        ['c', 'b'],
      ]),
    });
    expect(result.positions.size).toBe(3);
    expectNoOverlap(nodes, result.positions);
  });

  it('T-UI-030 stacks compact leaves closer than other nodes of a column', () => {
    const leaves = ['d1', 'd2', 'd3'].map((id) => ({ ...node(id, 208, 56), compact: true }));
    const nodes = [node('app', 208, 104), ...leaves];
    const edges = leaves.map((leaf) => ({ from: 'app', to: leaf.id }));
    const result = layeredLayout(nodes, edges, { gapY: 24, gapCompact: 8 });
    const ys = leaves.map((leaf) => result.positions.get(leaf.id)?.y ?? 0).sort((a, b) => a - b);
    expect((ys[1] ?? 0) - (ys[0] ?? 0)).toBe(56 + 8);
    expect((ys[2] ?? 0) - (ys[1] ?? 0)).toBe(56 + 8);
    expectNoOverlap(nodes, result.positions);
  });

  it('T-UI-030 numbers the bands of a wrapped chain top to bottom', () => {
    const chain = Array.from({ length: 10 }, (_, i) => node(`n${String(i)}`, 200, 90));
    const chainEdges = chain.slice(1).map((n, i) => ({ from: `n${String(i)}`, to: n.id }));
    const banded = layeredLayout(chain, chainEdges, { aspect: 2.4 });
    expect(banded.bandOf.get('n0')).toBe(0);
    const last = banded.bandOf.get('n9') ?? 0;
    expect(last).toBeGreaterThan(0);
    const flat = layeredLayout(chain, chainEdges);
    expect(new Set(flat.bandOf.values())).toEqual(new Set([0]));
  });
});

describe('edge bands, widths and curves', () => {
  it('T-UI-030 error bands: below 1 % neutral, from 1 % warning, from 5 % critical', () => {
    expect(errorBand(null)).toBe('ok');
    expect(errorBand(0)).toBe('ok');
    expect(errorBand(0.0099)).toBe('ok');
    expect(errorBand(0.01)).toBe('warn');
    expect(errorBand(0.049)).toBe('warn');
    expect(errorBand(0.05)).toBe('critical');
  });

  it('T-UI-030 width grows with the square root of the calls, within the bounds', () => {
    expect(edgeWidth(null, 100)).toBe(EDGE_MIN_WIDTH);
    expect(edgeWidth(0, 100)).toBe(EDGE_MIN_WIDTH);
    expect(edgeWidth(100, 100)).toBe(EDGE_MAX_WIDTH);
    expect(edgeWidth(25, 100)).toBeCloseTo(
      EDGE_MIN_WIDTH + (EDGE_MAX_WIDTH - EDGE_MIN_WIDTH) / 2,
      1,
    );
    expect(edgeWidth(500, 100)).toBe(EDGE_MAX_WIDTH);
  });

  it('T-UI-030 curves: right side to left side forward, an arc below backwards, a loop for itself', () => {
    const a = { x: 0, y: 0, width: 200, height: 90 };
    const b = { x: 300, y: 100, width: 176, height: 56 };
    expect(edgeGeometry(a, b, false).d).toMatch(/^M 200 45 C .* 300 128$/);
    const back = edgeGeometry(b, a, false);
    expect(back.d.startsWith('M 388 156')).toBe(true);
    expect(back.label.y).toBeGreaterThan(156);
    expect(edgeGeometry(a, a, true).d.startsWith('M 176 0')).toBe(true);
  });

  it('T-UI-030 joins stacked boxes with a straight line and keeps long arcs near the boxes (round 4)', () => {
    const app = { x: 0, y: 0, width: 208, height: 104 };
    const group = { x: 0, y: 120, width: 208, height: 56 };
    expect(edgeGeometry(app, group, false).d).toBe('M 104 104 L 104 120');
    expect(edgeGeometry(group, app, false).d).toBe('M 104 120 L 104 104');
    // A farther node of the same column: an arc out of the left side, not through the column.
    const far = { x: 0, y: 400, width: 208, height: 104 };
    const side = edgeGeometry(far, app, false);
    expect(side.d.startsWith('M 0 452 C -')).toBe(true);
    // A long call back to the left stays within 80 px under the lower box.
    const back = edgeGeometry({ x: 2000, y: 0, width: 208, height: 104 }, app, false);
    const low = Number(/C [\d.]+ ([\d.]+)/.exec(back.d)?.[1]);
    expect(low).toBeLessThanOrEqual(104 + 80);
  });

  it('T-UI-030 draws an edge between bands as two stubs with a direction glyph place', () => {
    const from = { x: 500, y: 0, width: 208, height: 104 };
    const to = { x: 24, y: 400, width: 208, height: 104 };
    const stub = edgeStub(from, to);
    expect(stub.d).toBe(
      `M 708 52 L ${String(708 + STUB_LENGTH)} 52 M ${String(24 - STUB_LENGTH)} 452 L 24 452`,
    );
    expect(stub.more.x).toBeGreaterThan(708 + STUB_LENGTH);
  });
});

describe('remembered positions (argos.ui.mapPositions)', () => {
  beforeEach(() => {
    localStorage.clear();
  });

  it('T-UI-030 keeps positions per map, rounds them, forgets on reset and keeps the newest maps', () => {
    writePositions('app:1:1', new Map([['app:1', { x: 10.4, y: 20.6 }]]));
    writePositions('env:prod', new Map([['db:9', { x: 5, y: 6 }]]));
    expect(readPositions('app:1:1').get('app:1')).toEqual({ x: 10, y: 21 });
    expect(readPositions('env:prod').get('db:9')).toEqual({ x: 5, y: 6 });
    expect(readPositions('app:2:1').size).toBe(0);
    writePositions('app:1:1', new Map());
    expect(readPositions('app:1:1').size).toBe(0);
    for (let i = 0; i < MAX_SCOPES + 5; i += 1) {
      writePositions(`app:${String(100 + i)}:1`, new Map([['app:1', { x: i, y: i }]]));
    }
    expect(readPositions('env:prod').size).toBe(0);
    expect(readPositions(`app:${String(100 + MAX_SCOPES + 4)}:1`).size).toBe(1);
  });

  it('T-UI-030 ignores a broken or foreign value', () => {
    localStorage.setItem('argos.ui.mapPositions', '{not json');
    expect(readPositions('app:1:1').size).toBe(0);
    localStorage.setItem(
      'argos.ui.mapPositions',
      JSON.stringify({ v: 1, scopes: { 'app:1:1': { 'app:1': ['x', 2], 'app:2': [3, 4] } } }),
    );
    expect([...readPositions('app:1:1').keys()]).toEqual(['app:2']);
  });
});
