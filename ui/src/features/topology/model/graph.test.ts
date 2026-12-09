// SPDX-License-Identifier: Apache-2.0
//
// T-UI-400 (C-322, docs/25 §2.1): the link state of a physical link and its look (colour class,
// dash pattern, mid glyph and width by speed: never colour alone), bundles of parallel links (one
// drawn link, member count, worst state, summed speed), and the layers of the automatic layout
// (device type order, dependency depth, cycles cut).
// T-UI-401 (C-322, docs/25 §2.1, §5): "problems only" keeps what is down, not responding, alerting
// or over the threshold and the ends of such links; the search finds by name and address, best
// match first; the legend counts.
// Requirements (test/README.md §5): { type: 'req', description: 'C-322' }
import { describe, expect, it } from 'vitest';

import { campusGraph, link, node } from '../testing/fixtures';

import {
  bundleLinks,
  graphCounts,
  linkLook,
  linkStateOf,
  linkWidth,
  nodeGlyph,
  nodeLayers,
  nodeStateOf,
  problemsOnly,
  searchNodes,
  typeLayers,
  worstLink,
} from './graph';

describe('T-UI-400 link state, look, bundles and layers', () => {
  it('orders link states down > high utilisation > ok > unknown', () => {
    expect(worstLink(['ok', 'down', 'high_util'])).toBe('down');
    expect(worstLink(['ok', 'high_util'])).toBe('high_util');
    expect(worstLink(['unknown', 'ok'])).toBe('ok');
    expect(worstLink([])).toBe('unknown');
    expect(linkStateOf('flapping')).toBe('unknown');
  });

  it('draws every state with a shape or glyph besides its colour', () => {
    const down = linkLook({ state: 'down', speedBps: 1e9, stale: false });
    const high = linkLook({ state: 'high_util', speedBps: 1e9, stale: false });
    const ok = linkLook({ state: 'ok', speedBps: 1e9, stale: false });
    const unknown = linkLook({ state: 'unknown', speedBps: null, stale: true });
    expect(down).toMatchObject({ dash: '7 4', glyph: '×' });
    expect(down.className).toContain('topo-link--down');
    expect(high).toMatchObject({ dash: null, glyph: '!' });
    expect(ok).toMatchObject({ dash: null, glyph: null });
    expect(unknown).toMatchObject({ dash: '2 4', glyph: '?' });
    expect(unknown.className).toContain('topo-link--stale');
    // Four distinct (dash, glyph) pairs: a colour-blind viewer tells them apart.
    const shapes = new Set(
      [down, high, ok, unknown].map((l) => `${String(l.dash)}|${String(l.glyph)}`),
    );
    expect(shapes.size).toBe(4);
  });

  it('makes faster links thicker', () => {
    const widths = [null, 100e6, 1e9, 10e9, 40e9, 100e9].map((s) => linkWidth(s));
    for (let i = 2; i < widths.length; i += 1) {
      expect(widths[i]).toBeGreaterThan(widths[i - 1] ?? 0);
    }
    expect(linkWidth(-5)).toBe(1.5);
  });

  it('bundles parallel links between the same two nodes in either direction', () => {
    const bundles = bundleLinks([
      link('b', 'x', 'y', { state: 'ok', speedBps: 10e9, utilization: 20 }),
      link('a', 'y', 'x', { state: 'down', speedBps: 10e9, utilization: null }),
      link('c', 'x', 'z', { observed: 'one_side' }),
      link('loop', 'x', 'x'),
    ]);
    expect(bundles.map((b) => b.key)).toEqual(['x|y', 'x|z']);
    const xy = bundles[0];
    expect(xy?.members.map((m) => m.id)).toEqual(['a', 'b']);
    expect(xy?.state).toBe('down');
    expect(xy?.speedBps).toBe(20e9);
    expect(xy?.utilization).toBe(20);
    expect(xy?.oneSide).toBe(false);
    expect(bundles[1]?.oneSide).toBe(true);
    // The same links in another order give the same bundles.
    const again = bundleLinks([
      link('c', 'x', 'z', { observed: 'one_side' }),
      link('a', 'y', 'x', { state: 'down', speedBps: 10e9, utilization: null }),
      link('b', 'x', 'y', { state: 'ok', speedBps: 10e9, utilization: 20 }),
    ]);
    expect(again).toEqual(bundles);
    expect([xy?.count, xy?.countDown]).toEqual([2, 1]);
  });

  it('counts the members of a link the server already bundled', () => {
    const [lag] = bundleLinks([link('l', 'x', 'y', { state: 'down', members: 4, membersDown: 1 })]);
    expect([lag?.members.length, lag?.count, lag?.countDown]).toEqual([1, 4, 1]);
  });

  it('puts edge devices, core switches, switches, the rest and unmanaged neighbours in layers', () => {
    const g = campusGraph();
    const layers = typeLayers(
      g.nodes,
      g.links.map((l) => ({ a: l.a.node, b: l.b.node })),
    );
    expect(layers.get('rtr-1')).toBe(0);
    expect(layers.get('fw-1')).toBe(0);
    expect(layers.get('core-1')).toBe(1);
    expect(layers.get('core-2')).toBe(1);
    expect(layers.get('acc-1')).toBe(2);
    expect(layers.get('ap-1')).toBe(3);
    expect(layers.get('chassis:aa')).toBe(4);
  });

  it('uses the dependency depth where dependencies exist and survives a cycle', () => {
    const nodes = [node('a'), node('b'), node('c'), node('d', { type: 'router' })];
    const layers = nodeLayers(
      nodes,
      [],
      [
        { from: 'b', to: 'a' },
        { from: 'c', to: 'b' },
        { from: 'a', to: 'c' },
      ],
    );
    // a → c → b → a is a cycle: every node still gets a finite layer, the same on every run.
    const values = ['a', 'b', 'c'].map((id) => layers.get(id));
    expect(values.every((v) => v !== undefined && Number.isFinite(v))).toBe(true);
    expect(
      nodeLayers(
        nodes,
        [],
        [
          { from: 'b', to: 'a' },
          { from: 'c', to: 'b' },
          { from: 'a', to: 'c' },
        ],
      ),
    ).toEqual(layers);
    // A plain chain: parents above children.
    const chain = nodeLayers(
      nodes,
      [],
      [
        { from: 'b', to: 'a' },
        { from: 'c', to: 'b' },
      ],
    );
    expect(chain.get('a')).toBe(0);
    expect(chain.get('b')).toBe(1);
    expect(chain.get('c')).toBe(2);
    // d has no dependency: its type layer (router: 0).
    expect(chain.get('d')).toBe(0);
  });

  it('shows node states with a glyph and maps unknown values', () => {
    expect(nodeStateOf('down', 'device')).toBe('down');
    expect(nodeStateOf('weird', 'device')).toBe('unknown');
    expect(nodeStateOf('up', 'unmanaged')).toBe('unmanaged');
    expect(
      new Set(['down', 'unresponsive', 'unknown', 'up'].map((s) => nodeGlyph(s as 'up'))).size,
    ).toBe(4);
  });
});

describe('T-UI-401 problems only, search and counts', () => {
  it('keeps the problem nodes and links and the ends of problem links', () => {
    const filtered = problemsOnly(campusGraph());
    expect(filtered.nodes.map((n) => n.id).sort()).toEqual(
      ['acc-1', 'ap-1', 'core-1', 'fw-1'].sort(),
    );
    expect(filtered.links.map((l) => l.id).sort()).toEqual(['l2', 'l4']);
    expect(filtered.hiddenDevices).toBe(2);
  });

  it('finds by name or address, exact and prefix matches first', () => {
    const g = campusGraph();
    expect(searchNodes(g.nodes, 'core').map((n) => n.id)).toEqual(['core-1', 'core-2']);
    expect(searchNodes(g.nodes, '10.0.0.2').map((n) => n.id)).toEqual(['fw-1']);
    expect(searchNodes(g.nodes, 'access-2')[0]?.id).toBe('acc-2');
    expect(searchNodes(g.nodes, 'ss-').map((n) => n.id)).toEqual(['acc-1', 'acc-2']);
    expect(searchNodes(g.nodes, '  ')).toEqual([]);
  });

  it('counts nodes and links by state and the open alerts', () => {
    const counts = graphCounts(campusGraph());
    expect(counts.nodes).toMatchObject({ up: 5, down: 1, unresponsive: 1, unmanaged: 1 });
    expect(counts.links).toMatchObject({ ok: 5, down: 1, high_util: 1, unknown: 1 });
    expect(counts.alerts).toBe(1);
  });
});
