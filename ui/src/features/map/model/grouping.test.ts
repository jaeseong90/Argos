// SPDX-License-Identifier: Apache-2.0
//
// The grouped view of a map (docs/15 §9.15, ADR-0010 C-271): an application's databases and hosts
// become one group node and one edge (calls summed, error rate weighted by calls), application
// calls stay, an expanded application keeps its own nodes, fewer than two dependencies are not
// grouped, and the answer itself is never changed.
import { describe, expect, it } from 'vitest';

import type { AppMapNode } from '../data/mapApi';
import { appMap, DB_ID, HOST_ID, mapEdge, mapNode } from '../testing/fixtures';

import { GROUP_MIN, groupDependencies, groupId, groupOwner, isGroup } from './grouping';

export const REQ = { type: 'req', description: 'F-U11' };

const NONE: ReadonlySet<string> = new Set();

describe('grouping of databases and hosts (docs/15 §9.15)', () => {
  it('groups the dependencies of an application into one node and one edge', () => {
    const map = appMap({ center_app_id: null });
    const view = groupDependencies(map.nodes, map.edges, { expanded: NONE });
    expect(view.groups).toBe(1);
    expect(view.nodes.map((n) => n.id).sort()).toEqual(['app:1', 'app:3', 'app:5', 'deps:app:1']);
    const group = view.nodes.find(isGroup);
    expect(group).toMatchObject({
      owner: 'app:1',
      dbCount: 1,
      externalCount: 1,
      calls_per_min: 42,
    });
    // Weighted by calls: 8% of 120 calls among 2,520.
    expect(group?.error_rate).toBeCloseTo((0.08 * 120) / 2520, 10);
    const edge = view.edges.find((e) => e.to === 'deps:app:1');
    expect(edge).toMatchObject({ from: 'app:1', calls: 2520, calls_per_min: 42, basis: 'client' });
    expect(view.edges.map((e) => `${e.from}>${e.to}`).sort()).toEqual([
      'app:1>app:3',
      'app:1>deps:app:1',
      'app:5>app:1',
    ]);
    // The answer is unchanged.
    expect(map.nodes).toHaveLength(5);
    expect(map.edges).toHaveLength(4);
  });

  it('keeps the dependencies of an expanded application', () => {
    const map = appMap({ center_app_id: null });
    const view = groupDependencies(map.nodes, map.edges, { expanded: new Set(['app:1']) });
    expect(view.groups).toBe(0);
    expect(view.nodes).toHaveLength(5);
    expect(view.edges).toHaveLength(4);
  });

  it(`does not group fewer than ${String(GROUP_MIN)} dependencies`, () => {
    const map = appMap({ center_app_id: null });
    const edges = map.edges.filter((e) => e.to !== `ext:${HOST_ID}`);
    const nodes = map.nodes.filter((n) => n.id !== `ext:${HOST_ID}`);
    const view = groupDependencies(nodes, edges, { expanded: NONE });
    expect(view.groups).toBe(0);
    expect(view.nodes.map((n) => n.id)).toContain(`db:${DB_ID}`);
  });

  it('keeps a database another, expanded application still calls, and counts it in both', () => {
    const map = appMap({ center_app_id: null });
    const shared = mapEdge({ from: 'app:3', to: `db:${DB_ID}`, calls: 60, calls_per_min: 1 });
    const second = mapNode({ id: 'db:7', type: 'db', name: 'jdbc:h2:mem:x' as AppMapNode['name'] });
    const view = groupDependencies(
      [...map.nodes, second],
      [...map.edges, shared, mapEdge({ from: 'app:3', to: 'db:7', calls: 1 })],
      { expanded: new Set(['app:3']) },
    );
    expect(view.nodes.map((n) => n.id)).toContain(`db:${DB_ID}`);
    expect(view.nodes.map((n) => n.id)).toContain('deps:app:1');
    expect(view.edges.map((e) => `${e.from}>${e.to}`)).toContain(`app:3>db:${DB_ID}`);
    expect(view.edges.map((e) => `${e.from}>${e.to}`)).not.toContain(`app:1>db:${DB_ID}`);
  });

  it('names group ids after their application', () => {
    expect(groupId('app:12')).toBe('deps:app:12');
    expect(groupOwner('deps:app:12')).toBe('app:12');
    expect(groupOwner('app:12')).toBeNull();
  });
});
