// SPDX-License-Identifier: Apache-2.0
//
// T-UI-544 (ADR-0011 C-327, docs/26 §3.3, docs/14 §4.28 `GET /network/topology/impact`): the impact
// range as the map uses it: the affected nodes and the bundles of the answer's links that are on
// the map (links off the map are left out), the list worst state first, hidden devices only
// counted, unknown values read safely, and the map offering the impact by itself only for a device
// that is down or not responding.
// T-UI-545 (ADR-0011 C-327): manual links as the form and the panels use them: a valid draft and
// its request (interfaces and the description only when given, the version read when changed),
// problems before sending, the server's refusals by detail, and the links of a pair.
// Requirements (test/README.md §5): { type: 'req', description: 'C-327' }
import { describe, expect, it } from 'vitest';

import { ApiError } from '../../../api/errors';
import type { TopologyImpact, TopologyManualLink } from '../../../api/topology';
import { untrusted } from '../../../api/untrusted';

import { pairKey, type TopoLink } from './graph';
import { affectedInOrder, impactHighlight, offersImpact, toImpactModel } from './impact';
import {
  draftOf,
  manualLinksOfPair,
  manualProblem,
  manualRefusal,
  manualRequest,
  MAX_MANUAL_DESCRIPTION,
  toManualLink,
} from './manualLinks';

function answer(overrides: Partial<TopologyImpact> = {}): TopologyImpact {
  return {
    device: '501',
    state: 'down',
    root: { id: '500', name: untrusted('core-0') },
    root_basis: 'core',
    affected: [
      { id: '503', kind: 'device', name: untrusted('fw-1'), state: 'up', reason: 'path' },
      {
        id: 'u:9',
        kind: 'unmanaged',
        name: untrusted('printer'),
        state: 'unknown',
        reason: 'path',
      },
      {
        id: '502',
        kind: 'device',
        name: untrusted('access-1'),
        state: 'down',
        reason: 'dependency',
      },
    ],
    affected_devices: 2,
    affected_unmanaged: 1,
    hidden_affected: 3,
    links: ['l1', 'l2', 'l-off-map'],
    truncated: false,
    as_of: '2026-12-10T01:00:00Z',
    ...overrides,
  };
}

function link(id: string, a: string, b: string): TopoLink {
  return {
    id,
    a: { node: a, interfaceId: null, interfaceName: null },
    b: { node: b, interfaceId: null, interfaceName: null },
    state: 'ok',
    observed: 'both',
    speedBps: null,
    utilization: null,
    stale: false,
  };
}

describe('T-UI-544 impact range model', () => {
  it('T-UI-544a the highlight is the affected nodes and the bundles of the links on the map', () => {
    const impact = toImpactModel(answer());
    const h = impactHighlight(impact, [
      link('l1', '501', '503'),
      link('l2', '502', '501'),
      link('lx', '502', '503'),
    ]);
    expect(h.origin).toBe('501');
    expect([...h.nodes].sort()).toEqual(['502', '503', 'u:9']);
    // The link off the map and the bundle not in the answer are not highlighted.
    expect([...h.bundles].sort()).toEqual([pairKey('501', '503'), pairKey('501', '502')].sort());
  });

  it('T-UI-544b the list is worst state first, then by name; hidden devices are counted only', () => {
    const impact = toImpactModel(answer());
    expect(affectedInOrder(impact).map((a) => a.id)).toEqual(['502', '503', 'u:9']);
    expect(impact.hiddenAffected).toBe(3);
    expect(impact.affected.some((a) => a.id.startsWith('hidden'))).toBe(false);
    expect(impact.root).toEqual({ id: '500', name: 'core-0' });
  });

  it('T-UI-544c unknown bases and negative counts read safely; no root is null', () => {
    const impact = toImpactModel(
      answer({
        root: null,
        root_basis: 'later' as never,
        affected_devices: -1,
        hidden_affected: -5,
      }),
    );
    expect(impact.root).toBeNull();
    expect(impact.rootBasis).toBe('none');
    expect(impact.affectedDevices).toBe(0);
    expect(impact.hiddenAffected).toBe(0);
  });

  it('T-UI-544d the map offers the impact by itself only for a device that is down or not responding', () => {
    expect(offersImpact('down')).toBe(true);
    expect(offersImpact('unresponsive')).toBe(true);
    expect(offersImpact('up')).toBe(false);
    expect(offersImpact('unknown')).toBe(false);
  });
});

function wireManual(overrides: Partial<TopologyManualLink> = {}): TopologyManualLink {
  return {
    id: '9b0a0000-0000-4000-8000-000000000001',
    a: {
      device: '501',
      device_name: untrusted('core-1'),
      if_index: 3,
      interface: untrusted('Gi0/3'),
      interface_entity_id: '601',
      interface_status: 'up',
    },
    b: {
      device: '503',
      device_name: untrusted('fw-1'),
      if_index: null,
      interface: null,
      interface_entity_id: null,
      interface_status: null,
    },
    description: untrusted('Firewall uplink'),
    status: 'ok',
    observed: false,
    link_id: 'm-1',
    version: 4,
    created_at: '2026-12-10T01:00:00Z',
    created_by: untrusted('operator'),
    updated_at: '2026-12-10T01:00:00Z',
    updated_by: null,
    ...overrides,
  };
}

describe('T-UI-545 manual link model', () => {
  const core = { id: '501', name: untrusted('core-1') };
  const fw = { id: '503', name: untrusted('fw-1') };

  it('T-UI-545a a draft needs two different devices and a description of at most 128 characters', () => {
    const draft = { a: core, aIfIndex: null, b: fw, bIfIndex: null, description: '' };
    expect(manualProblem({ ...draft, a: null })).toBe('aDevice');
    expect(manualProblem({ ...draft, b: null })).toBe('bDevice');
    expect(manualProblem({ ...draft, b: core })).toBe('sameDevice');
    expect(manualProblem({ ...draft, description: 'x'.repeat(MAX_MANUAL_DESCRIPTION) })).toBeNull();
    expect(manualProblem({ ...draft, description: 'x'.repeat(MAX_MANUAL_DESCRIPTION + 1) })).toBe(
      'descriptionLength',
    );
    expect(manualProblem({ ...draft, description: 'two\nlines' })).toBe('descriptionControl');
    expect(manualProblem(draft)).toBeNull();
  });

  it('T-UI-545b the request carries interfaces and the description only when given, and the version read', () => {
    expect(
      manualRequest({ a: core, aIfIndex: null, b: fw, bIfIndex: null, description: '  ' }),
    ).toEqual({ a_device: '501', b_device: '503' });
    expect(
      manualRequest({ a: core, aIfIndex: 3, b: fw, bIfIndex: 0, description: ' Uplink ' }, 4),
    ).toEqual({
      a_device: '501',
      a_if_index: 3,
      b_device: '503',
      b_if_index: 0,
      description: 'Uplink',
      version: 4,
    });
  });

  it('T-UI-545c a link reads with its pair key, observation and the draft to change it', () => {
    const m = toManualLink(wireManual({ observed: true }));
    expect(m.key).toBe(pairKey('503', '501'));
    expect(m.observed).toBe(true);
    expect(m.state).toBe('ok');
    expect(draftOf(m)).toEqual({
      a: { id: '501', name: 'core-1' },
      aIfIndex: 3,
      b: { id: '503', name: 'fw-1' },
      bIfIndex: null,
      description: 'Firewall uplink',
    });
    const other = toManualLink(wireManual({ id: 'x', b: { ...wireManual().b, device: '502' } }));
    expect(manualLinksOfPair([m, other], pairKey('501', '503')).map((l) => l.id)).toEqual([m.id]);
  });

  it('T-UI-545d the refusals of the server say what to fix', () => {
    const err = (status: number, code: string, details: { field: string; reason: string }[] = []) =>
      new ApiError({ kind: 'http', status, code, message: code, details });
    expect(
      manualRefusal(
        err(400, 'invalid_request', [{ field: 'b_device', reason: 'entity_not_found' }]),
      ),
    ).toBe('deviceGone');
    expect(
      manualRefusal(err(400, 'invalid_request', [{ field: 'b_device', reason: 'same_device' }])),
    ).toBe('sameDevice');
    expect(
      manualRefusal(
        err(400, 'invalid_request', [{ field: 'a_if_index', reason: 'interface_not_found' }]),
      ),
    ).toBe('interfaceGone');
    expect(
      manualRefusal(
        err(400, 'invalid_request', [{ field: 'description', reason: 'control_character' }]),
      ),
    ).toBe('descriptionControl');
    expect(manualRefusal(err(409, 'already_exists'))).toBe('duplicate');
    expect(manualRefusal(err(409, 'version_conflict'))).toBe('versionConflict');
    expect(manualRefusal(err(409, 'limit_exceeded'))).toBe('tooMany');
    expect(manualRefusal(err(403, 'forbidden'))).toBe('forbidden');
    expect(manualRefusal(err(404, 'not_found'))).toBe('notFound');
    expect(manualRefusal(new Error('network'))).toBe('failed');
  });
});
