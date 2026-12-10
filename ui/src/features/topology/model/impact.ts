// SPDX-License-Identifier: Apache-2.0
//
// The impact range of a device on the topology map (docs/26 §3.3, docs/14 §4.28 `GET
// /network/topology/impact`, ADR-0011 C-327): "if this device stops", what the network loses —
// the nodes the root no longer reaches without it and its dependents, the root it was computed
// from (the top of the administrator dependencies, else the core: the device with the most links)
// and the links between it and the affected nodes. Kept apart from React and from the wire
// format; the map highlights the affected nodes and links (outline pattern, not colour alone) and
// dims the rest. The device screen's connection tab and the network overview's small map use the
// same answer (lane NET-AREA).
//
// Devices the viewer may not see are only counted (`hiddenAffected`, SEC-135); names are
// collected or typed strings (Untrusted: SafeText or SafeSvgText only, SEC-131).
import type { TopologyImpact } from '../../../api/topology';
import type { Untrusted } from '../../../api/untrusted';

import { NODE_STATE_RANK, nodeStateOf, pairKey, type NodeState, type TopoLink } from './graph';

export type ImpactRootBasis = 'dependency' | 'core' | 'self' | 'none';

export interface ImpactAffected {
  readonly id: string;
  readonly kind: 'device' | 'unmanaged';
  readonly name: Untrusted;
  readonly state: NodeState;
  /** dependency: it depends on the device; path: every path from the root goes through it. */
  readonly reason: 'dependency' | 'path';
}

export interface ImpactModel {
  readonly device: string;
  readonly state: NodeState;
  readonly root: { readonly id: string; readonly name: Untrusted } | null;
  readonly rootBasis: ImpactRootBasis;
  /** Worst state first, then by name (the server's order), at most 2,000. */
  readonly affected: readonly ImpactAffected[];
  readonly affectedDevices: number;
  readonly affectedUnmanaged: number;
  /** Affected devices the viewer may not see (and neighbours only they report): counted only. */
  readonly hiddenAffected: number;
  /** Ids of the links between the device and the affected nodes (= GET /network/topology). */
  readonly links: readonly string[];
  readonly truncated: boolean;
  readonly asOf: string | null;
}

const BASES: readonly ImpactRootBasis[] = ['dependency', 'core', 'self', 'none'];

/** The answer as the map and the panels use it (unknown states and bases become unknown/none). */
export function toImpactModel(answer: TopologyImpact): ImpactModel {
  const basis = BASES.find((b) => b === answer.root_basis) ?? 'none';
  const root = answer.root ?? null;
  return {
    device: answer.device,
    state: nodeStateOf(answer.state, 'device'),
    root: root === null ? null : { id: root.id, name: root.name },
    rootBasis: basis,
    affected: answer.affected.map((a) => {
      const kind = a.kind === 'unmanaged' ? 'unmanaged' : 'device';
      return {
        id: a.id,
        kind,
        name: a.name,
        state: nodeStateOf(a.state, kind),
        reason: a.reason === 'dependency' ? 'dependency' : 'path',
      };
    }),
    affectedDevices: Math.max(0, answer.affected_devices),
    affectedUnmanaged: Math.max(0, answer.affected_unmanaged),
    hiddenAffected: Math.max(0, answer.hidden_affected),
    links: [...answer.links],
    truncated: answer.truncated,
    asOf: answer.as_of,
  };
}

/** What the map highlights: the device that stops, the affected nodes and link bundles. */
export interface TopoHighlight {
  /** The device that stops. */
  readonly origin: string;
  readonly nodes: ReadonlySet<string>;
  /** Bundle keys (pairKey of the two nodes) of the impact's links that are on the map. */
  readonly bundles: ReadonlySet<string>;
}

/** The highlight of an impact over the links the map has (links off the map are left out). */
export function impactHighlight(impact: ImpactModel, links: readonly TopoLink[]): TopoHighlight {
  const byId = new Map(links.map((l) => [l.id, l]));
  const bundles = new Set<string>();
  for (const id of impact.links) {
    const link = byId.get(id);
    if (link !== undefined) bundles.add(pairKey(link.a.node, link.b.node));
  }
  return {
    origin: impact.device,
    nodes: new Set(impact.affected.map((a) => a.id)),
    bundles,
  };
}

/** After every state of a monitored device. */
const UNMANAGED_LAST = Number.MAX_SAFE_INTEGER;

/**
 * The affected nodes in the order a panel lists them: the monitored devices worst state first, then
 * the unmanaged neighbours behind them (no state of their own); by name within each.
 */
export function affectedInOrder(impact: ImpactModel): ImpactAffected[] {
  const rank = (a: ImpactAffected): number =>
    a.kind === 'unmanaged' ? UNMANAGED_LAST : NODE_STATE_RANK[a.state];
  return [...impact.affected].sort(
    (a, b) =>
      rank(a) - rank(b) ||
      String(a.name).toLowerCase().localeCompare(String(b.name).toLowerCase()) ||
      a.id.localeCompare(b.id),
  );
}

/** A device whose impact the map offers by itself when it is selected: down or not responding. */
export function offersImpact(state: NodeState): boolean {
  return state === 'down' || state === 'unresponsive';
}
