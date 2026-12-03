// SPDX-License-Identifier: Apache-2.0
//
// T-UI-030 (F-U11, docs/15 §9.15): the layered layout of the application map is deterministic (the
// same picture whatever the input order), puts every callee right of its callers, survives cycles
// and self-calls, never lets two nodes overlap, and parks nodes without edges on a grid below; the
// edge colour bands, widths and curves, and the remembered positions (bounded, per map).
// Requirements (test/README.md §5): { type: 'req', description: 'F-U11' }
import { beforeEach, describe, expect, it } from 'vitest';

import { bounds, layeredLayout, type LayoutEdge, type LayoutNode, type Point } from './layout';
import { edgeGeometry, edgeWidth, errorBand, EDGE_MAX_WIDTH, EDGE_MIN_WIDTH } from './mapModel';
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
