// SPDX-License-Identifier: Apache-2.0
//
// Test graphs of the device topology map (docs/25 §2): a small campus (router, firewall, core and
// access switches, an access point, an unmanaged neighbour), parallel links, a dependency and a
// node whose name is an XSS payload, built with the model types (graph.ts).
import { untrusted } from '../../../api/untrusted';
import type { LinkState, TopoGraph, TopoLink, TopoNode } from '../model/graph';

export const XSS_NAME = '<img src=x onerror=alert(1)>';

export function node(
  id: string,
  overrides: Partial<Omit<TopoNode, 'name'>> & { readonly name?: string } = {},
): TopoNode {
  const { name, ...rest } = overrides;
  return {
    id,
    kind: 'device',
    name: untrusted(name ?? id),
    state: 'up',
    type: 'switch',
    namespace: 'default',
    vendor: untrusted('Synthetic'),
    address: null,
    openAlerts: 0,
    location: null,
    neighborsAt: '2026-12-09T09:00:00Z',
    stale: false,
    ...rest,
  };
}

export function link(
  id: string,
  a: string,
  b: string,
  overrides: Partial<Omit<TopoLink, 'a' | 'b'>> & {
    readonly aIf?: string;
    readonly bIf?: string;
    readonly state?: LinkState;
  } = {},
): TopoLink {
  const { aIf, bIf, ...rest } = overrides;
  return {
    id,
    a: { node: a, interfaceId: `${a}-if`, interfaceName: untrusted(aIf ?? 'Gi1/0/1') },
    b: { node: b, interfaceId: `${b}-if`, interfaceName: untrusted(bIf ?? 'Gi1/0/1') },
    state: 'ok',
    observed: 'both',
    speedBps: 1e9,
    utilization: 12,
    stale: false,
    ...rest,
  };
}

/** A campus: edge, core, access, wireless and one unmanaged neighbour. */
export function campusGraph(): TopoGraph {
  return {
    nodes: [
      node('rtr-1', { name: 'edge-router', type: 'router', address: '10.0.0.1' }),
      node('fw-1', { name: 'edge-firewall', type: 'firewall', address: '10.0.0.2', openAlerts: 1 }),
      node('core-1', { name: 'core-a', type: 'switch', address: '10.0.1.1' }),
      node('core-2', { name: 'core-b', type: 'switch', address: '10.0.1.2' }),
      node('acc-1', { name: 'access-1', type: 'switch', state: 'down', address: '10.0.2.1' }),
      node('acc-2', { name: 'access-2', type: 'switch', address: '10.0.2.2' }),
      node('ap-1', { name: 'ap-lobby', type: 'wireless', state: 'unresponsive' }),
      node('chassis:aa', {
        kind: 'unmanaged',
        name: 'printer-floor-3',
        state: 'unmanaged',
        type: null,
        vendor: null,
      }),
    ],
    links: [
      link('l1', 'rtr-1', 'fw-1', { speedBps: 10e9 }),
      link('l2', 'fw-1', 'core-1', { speedBps: 10e9, state: 'high_util', utilization: 91 }),
      link('l3', 'fw-1', 'core-2', { speedBps: 10e9 }),
      link('l4', 'core-1', 'acc-1', { state: 'down', utilization: null }),
      link('l5', 'core-2', 'acc-2'),
      link('l6', 'core-2', 'acc-2', { aIf: 'Gi1/0/2', bIf: 'Gi1/0/2' }),
      link('l7', 'acc-2', 'ap-1', { observed: 'one_side' }),
      link('l8', 'acc-1', 'chassis:aa', { state: 'unknown', observed: 'one_side', speedBps: null }),
    ],
    dependencies: [],
    hiddenDevices: 2,
    truncated: false,
    asOf: '2026-12-09T09:00:00Z',
  };
}

/** A larger estate: `count` switches over namespaces, chained per namespace. */
export function estateGraph(count: number, namespaces = 4): TopoGraph {
  const nodes: TopoNode[] = [];
  const links: TopoLink[] = [];
  for (let i = 0; i < count; i += 1) {
    const ns = `ns-${String(i % namespaces)}`;
    nodes.push(node(`n${String(i)}`, { name: `sw-${String(i).padStart(4, '0')}`, namespace: ns }));
    if (i >= namespaces) {
      links.push(link(`l${String(i)}`, `n${String(i - namespaces)}`, `n${String(i)}`));
    }
  }
  return {
    nodes,
    links,
    dependencies: [],
    hiddenDevices: 0,
    truncated: false,
    asOf: '2026-12-09T09:00:00Z',
  };
}
