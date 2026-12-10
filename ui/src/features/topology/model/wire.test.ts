// SPDX-License-Identifier: Apache-2.0
//
// T-UI-423 (ADR-0011 C-322): the topology API's answers as the map draws them.
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';
import {
  campusAnswer,
  LINK_CORE_ACCESS,
  LINK_CORE_FW,
  LINK_ACCESS_NEIGHBOUR,
  linkDetailAnswer,
  MAP_ID,
  NEIGHBOUR_ID,
  NO_WIRE_ANNOTATIONS,
  wireLink,
  wireNode,
} from '../testing/wireFixtures';

import { toLinkDetail, toTopoLink, toTopoNode, toTopologyModel } from './wire';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'docs/25 §2.4' };

describe('T-UI-423 topology answers on the map', () => {
  it('maps nodes with their kind, state, type, alerts and rack place', () => {
    const model = toTopologyModel(campusAnswer());
    expect(model.graph.nodes.map((n) => n.id)).toEqual(['501', '502', '503', NEIGHBOUR_ID]);
    const [core, access, fw, neighbour] = model.graph.nodes;
    expect(core).toMatchObject({ kind: 'device', type: 'router', openAlerts: 0, location: null });
    expect(access?.location).toMatchObject({
      roomId: '7b0a0000-0000-4000-8000-000000000001',
      rackId: '7c0a0000-0000-4000-8000-000000000001',
      uStart: 40,
    });
    expect(String(access?.location?.rack)).toBe('A-01');
    expect(fw).toMatchObject({ state: 'down', openAlerts: 2, type: 'firewall' });
    expect(neighbour).toMatchObject({ kind: 'unmanaged', address: '10.9.9.9', type: null });
    expect(model.graph.truncated).toBe(false);
    expect(model.graph.hiddenDevices).toBe(0);
    expect(model.map).toBeNull();
    expect(model.utilThreshold).toBe(80);
  });

  it('maps links per pair: state, one-sided observation, members, numbers kept null', () => {
    const model = toTopologyModel(campusAnswer());
    expect(model.graph.links.map((l) => l.id)).toEqual([
      LINK_CORE_ACCESS,
      LINK_CORE_FW,
      LINK_ACCESS_NEIGHBOUR,
    ]);
    expect(model.graph.links[1]).toMatchObject({ state: 'down', membersDown: 1, members: 1 });
    expect(model.graph.links[2]?.observed).toBe('one_side');
    const bare = toTopoLink(
      wireLink('00000000000000ff', '501', '502', {
        speed_bps: null,
        utilization_percent: null,
        members: 0,
        members_down: -1,
      }),
    );
    // Missing numbers stay missing (never 0), counts never below their floor.
    expect(bare).toMatchObject({ speedBps: null, utilization: null, members: 1, membersDown: 0 });
  });

  it('keeps the state words the map knows and reads anything else as unknown', () => {
    expect(toTopoNode(wireNode('9', 'x', { state: 'unresponsive' })).state).toBe('unresponsive');
    expect(toTopoNode(wireNode('9', 'x', { state: 'disabled' })).state).toBe('disabled');
    expect(toTopoNode(wireNode('9', 'x', { state: 'sideways' as unknown as 'up' })).state).toBe(
      'unknown',
    );
    expect(toTopoLink(wireLink('1', 'a', 'b', { status: 'high_util' })).state).toBe('high_util');
    expect(toTopoLink(wireLink('1', 'a', 'b', { status: 'odd' as unknown as 'ok' })).state).toBe(
      'unknown',
    );
  });

  it('maps a saved map with its layout; malformed positions are dropped', () => {
    const model = toTopologyModel(
      campusAnswer({
        map: {
          id: MAP_ID,
          name: untrusted('Core network'),
          layout_mode: 'manual',
          layout: { '501': [10, 20], '502': [1], '503': [Number.NaN, 2] },
          version: 7,
          annotations: NO_WIRE_ANNOTATIONS,
          submaps: [],
        },
      }),
    );
    expect(model.map).not.toBeNull();
    expect(model.map?.layoutMode).toBe('manual');
    expect(model.map?.version).toBe(7);
    expect([...(model.map?.layout.keys() ?? [])]).toEqual(['501']);
    expect(model.map?.layout.get('501')).toEqual({ x: 10, y: 20 });
  });

  it('maps a link detail with both ends of each member', () => {
    const detail = toLinkDetail(linkDetailAnswer());
    expect(detail.id).toBe(LINK_CORE_ACCESS);
    expect(detail.state).toBe('ok');
    expect(detail.utilThreshold).toBe(80);
    expect(detail.members).toHaveLength(1);
    const member = detail.members[0];
    expect(member).toMatchObject({ oneSide: false, stale: false, protocols: ['lldp'] });
    expect(member?.a).toMatchObject({
      node: '501',
      ifIndex: 1,
      inUtilization: 12,
      monitored: true,
    });
    expect(String(member?.b.interfaceName)).toBe('Gi0/24');
    expect(String(member?.b.nodeName)).toBe('access-1');
  });
});
