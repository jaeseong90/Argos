// SPDX-License-Identifier: Apache-2.0
//
// The device topology graph as the map draws it (docs/25 §2.1, ADR-0011 C-322), kept apart from
// React so it is tested without a DOM: the node and link vocabulary, the link state of a physical
// link (down > high utilisation > ok > unknown) and its look (colour class, dash pattern, glyph,
// width by speed: never colour alone, docs/25 §5), the bundle of parallel links between the same
// two devices (one drawn link with its member count and worst state), the layer of a device type
// (router and firewall, core switch, switch, wireless and the rest, unmanaged neighbours), the
// "problems only" filter and the search. The API module maps the server's answer onto these types
// (api/topology.ts), so the drawing and its tests do not depend on the wire format.
//
// Names (device names, LLDP/CDP remote names) are operator-typed or collected strings: Untrusted,
// rendered with SafeText or SafeSvgText only (SEC-131).
import type { Untrusted } from '../../../api/untrusted';

/** A device state (docs/14 §4.27); `unmanaged` is a neighbour Argos does not poll. */
export type NodeState = 'down' | 'unresponsive' | 'unknown' | 'up' | 'disabled' | 'unmanaged';

/** One node of the map. */
export interface TopoNode {
  /** Entity id of a device, or the remote chassis key of an unmanaged neighbour. */
  readonly id: string;
  readonly kind: 'device' | 'unmanaged';
  readonly name: Untrusted;
  readonly state: NodeState;
  /** The profile's device type (`router`, `switch`, ...), null when unknown. */
  readonly type: string | null;
  readonly namespace: string | null;
  readonly vendor: Untrusted | null;
  readonly address: string | null;
  /** Firing and acknowledged alerts of the device. */
  readonly openAlerts: number;
  /** Where it is mounted ("Site / Room / Rack / U"), null when it is not placed. */
  readonly location: TopoLocation | null;
  /** When the device last answered the neighbour table walk (ISO), null when never. */
  readonly neighborsAt: string | null;
  /** The neighbour data is older than three topology periods (docs/25 §2.1 freshness). */
  readonly stale: boolean;
}

export interface TopoLocation {
  readonly site: Untrusted;
  readonly room: Untrusted;
  readonly roomId: string;
  readonly rack: Untrusted;
  readonly rackId: string;
  readonly uStart: number;
}

/** The state of a physical link (docs/25 §2.1, in order of precedence). */
export const LINK_STATES = ['down', 'high_util', 'ok', 'unknown'] as const;
export type LinkState = (typeof LINK_STATES)[number];

/** One end of a link. */
export interface LinkEnd {
  readonly node: string;
  /** The interface entity of a monitored interface (its screen), null otherwise. */
  readonly interfaceId: string | null;
  readonly interfaceName: Untrusted | null;
}

/** One physical link (or a bundle of them, see bundleLinks). */
export interface TopoLink {
  readonly id: string;
  readonly a: LinkEnd;
  readonly b: LinkEnd;
  readonly state: LinkState;
  /**
   * `one_side`: only one of the two devices reports the other; `manual`: an operator drew it and
   * no LLDP or CDP observation reports it (docs/26 §3.3).
   */
  readonly observed: 'both' | 'one_side' | 'manual';
  /** Link speed in bits per second (the larger end), null when unknown. */
  readonly speedBps: number | null;
  /** Highest in/out utilisation of either end in percent, null when unknown. */
  readonly utilization: number | null;
  /** Either end's neighbour data is stale. */
  readonly stale: boolean;
  /**
   * Parallel physical links this link stands for: the server sends one link per pair of nodes
   * with its member count (GET /network/topology `members`); default 1.
   */
  readonly members?: number;
  /** Of them, the members that are down (default: 1 when the link is down, else 0). */
  readonly membersDown?: number;
  /**
   * Manual links of the pair, those an observation supersedes included (GET /network/topology
   * `manual_links`); default 0.
   */
  readonly manualLinks?: number;
}

/** A dependency drawn where no physical link exists (`from` depends on `to`). */
export interface TopoDependency {
  readonly from: string;
  readonly to: string;
}

export interface TopoGraph {
  readonly nodes: readonly TopoNode[];
  readonly links: readonly TopoLink[];
  readonly dependencies: readonly TopoDependency[];
  readonly hiddenDevices: number;
  readonly truncated: boolean;
  /** When the server built the answer (ISO). */
  readonly asOf: string | null;
}

// ---------------------------------------------------------------------------------------------
// Link state and look
// ---------------------------------------------------------------------------------------------

const LINK_RANK: Readonly<Record<LinkState, number>> = {
  down: 0,
  high_util: 1,
  ok: 2,
  unknown: 3,
};

/** The worse of two link states (down > high utilisation > ok > unknown). */
export function worseLink(a: LinkState, b: LinkState): LinkState {
  return LINK_RANK[a] <= LINK_RANK[b] ? a : b;
}

/** The worst state of several links (unknown when there are none). */
export function worstLink(states: readonly LinkState[]): LinkState {
  return states.reduce<LinkState>((worst, s) => worseLink(worst, s), 'unknown');
}

/** A link state the UI does not know is drawn as unknown. */
export function linkStateOf(value: string): LinkState {
  return (LINK_STATES as readonly string[]).includes(value) ? (value as LinkState) : 'unknown';
}

/** The dash of a manual link (dash-dot): the state stays in the colour and the mid glyph. */
export const MANUAL_DASH = '12 4 2 4';

/** How a link is drawn: colour class, dash pattern, mid glyph and width (never colour alone). */
export interface LinkLook {
  readonly className: string;
  /** SVG stroke-dasharray, null for a solid line. */
  readonly dash: string | null;
  /** The symbol drawn on the middle of the link: × down, ! high utilisation, ? unknown. */
  readonly glyph: '×' | '!' | '?' | null;
  readonly width: number;
}

/** Stroke width by speed: thicker is faster (docs/25 §0 "속도별 굵기"). */
export function linkWidth(speedBps: number | null): number {
  if (speedBps === null || !Number.isFinite(speedBps) || speedBps <= 0) {
    return 1.5;
  }
  if (speedBps >= 100e9) return 6;
  if (speedBps >= 25e9) return 5;
  if (speedBps >= 10e9) return 4;
  if (speedBps >= 1e9) return 2.75;
  return 1.75;
}

export function linkLook(
  link: Pick<TopoLink, 'state' | 'speedBps' | 'stale'> & { readonly manual?: boolean },
): LinkLook {
  const look = stateLook(link);
  // A manual link (no observation behind it) is dash-dotted whatever its state (docs/26 §3.3).
  return link.manual === true
    ? { ...look, className: `${look.className} topo-link--manual`, dash: MANUAL_DASH }
    : look;
}

function stateLook(link: Pick<TopoLink, 'state' | 'speedBps' | 'stale'>): LinkLook {
  const width = linkWidth(link.speedBps);
  const stale = link.stale ? ' topo-link--stale' : '';
  switch (link.state) {
    case 'down':
      return { className: `topo-link topo-link--down${stale}`, dash: '7 4', glyph: '×', width };
    case 'high_util':
      return { className: `topo-link topo-link--high${stale}`, dash: null, glyph: '!', width };
    case 'ok':
      return { className: `topo-link topo-link--ok${stale}`, dash: null, glyph: null, width };
    case 'unknown':
      return {
        className: `topo-link topo-link--unknown${stale}`,
        dash: '2 4',
        glyph: '?',
        width: Math.min(width, 2),
      };
  }
}

// ---------------------------------------------------------------------------------------------
// Bundles
// ---------------------------------------------------------------------------------------------

/** Parallel links between the same two nodes, drawn as one (docs/25 §2.1). */
export interface LinkBundle {
  /** Stable key: the two node ids in order. */
  readonly key: string;
  /** The two nodes, ordered (`a` < `b`). */
  readonly a: string;
  readonly b: string;
  readonly members: readonly TopoLink[];
  /** Physical links the bundle stands for (the members' counts), and how many are down. */
  readonly count: number;
  readonly countDown: number;
  readonly state: LinkState;
  /** Sum of the members' known speeds, null when none is known. */
  readonly speedBps: number | null;
  /** The highest member utilisation, null when none is known. */
  readonly utilization: number | null;
  readonly stale: boolean;
  /** Every member was seen from one side only. */
  readonly oneSide: boolean;
  /** Every member is a manual link no observation reports (drawn dash-dotted). */
  readonly manual: boolean;
  /** Manual links of the pair, those an observation supersedes included. */
  readonly manualLinks: number;
}

function compareText(a: string, b: string): number {
  return a < b ? -1 : a > b ? 1 : 0;
}

/** The unordered key of a node pair. */
export function pairKey(x: string, y: string): string {
  return x <= y ? `${x}|${y}` : `${y}|${x}`;
}

/**
 * Groups links by their two nodes (either direction): one bundle per pair, members ordered by
 * link id, bundles ordered by key. A link from a node to itself is dropped (a loop cannot be drawn
 * and means a misreported neighbour).
 */
export function bundleLinks(links: readonly TopoLink[]): LinkBundle[] {
  const groups = new Map<string, TopoLink[]>();
  for (const link of links) {
    if (link.a.node === link.b.node) {
      continue;
    }
    const key = pairKey(link.a.node, link.b.node);
    const group = groups.get(key);
    if (group === undefined) {
      groups.set(key, [link]);
    } else {
      group.push(link);
    }
  }
  const out: LinkBundle[] = [];
  for (const [key, group] of groups) {
    const members = [...group].sort((x, y) => compareText(x.id, y.id));
    const first = members[0];
    if (first === undefined) {
      continue;
    }
    const [a, b] =
      first.a.node <= first.b.node ? [first.a.node, first.b.node] : [first.b.node, first.a.node];
    let speed: number | null = null;
    let util: number | null = null;
    let count = 0;
    let countDown = 0;
    let manualLinks = 0;
    for (const m of members) {
      manualLinks += Math.max(0, m.manualLinks ?? 0);
      count += Math.max(1, m.members ?? 1);
      countDown += m.membersDown ?? (m.state === 'down' ? 1 : 0);
      if (m.speedBps !== null && Number.isFinite(m.speedBps)) {
        speed = (speed ?? 0) + m.speedBps;
      }
      if (m.utilization !== null && Number.isFinite(m.utilization)) {
        util = util === null ? m.utilization : Math.max(util, m.utilization);
      }
    }
    out.push({
      key,
      a,
      b,
      members,
      count,
      countDown,
      state: worstLink(members.map((m) => m.state)),
      speedBps: speed,
      utilization: util,
      stale: members.some((m) => m.stale),
      oneSide: members.every((m) => m.observed === 'one_side'),
      manual: members.every((m) => m.observed === 'manual'),
      manualLinks,
    });
  }
  return out.sort((x, y) => compareText(x.key, y.key));
}

// ---------------------------------------------------------------------------------------------
// Node state and look
// ---------------------------------------------------------------------------------------------

/** Node states worst first (the "problems first" order, the counts of the legend). */
export const NODE_STATE_RANK: Readonly<Record<NodeState, number>> = {
  down: 0,
  unresponsive: 1,
  unknown: 2,
  unmanaged: 3,
  up: 4,
  disabled: 5,
};

export function nodeStateOf(value: string, kind: TopoNode['kind']): NodeState {
  if (kind === 'unmanaged') {
    return 'unmanaged';
  }
  return value in NODE_STATE_RANK && value !== 'unmanaged' ? (value as NodeState) : 'unknown';
}

/** The colour tone of a node state (components/badges.css tones). */
export function nodeTone(state: NodeState): 'up' | 'down' | 'stale' | 'unknown' {
  switch (state) {
    case 'up':
      return 'up';
    case 'down':
      return 'down';
    case 'unresponsive':
      return 'stale';
    default:
      return 'unknown';
  }
}

/** The state symbol drawn on a node next to its colour: ✕ down, ! not responding, ? unknown. */
export function nodeGlyph(state: NodeState): '✕' | '!' | '?' | '✓' | '–' | null {
  switch (state) {
    case 'down':
      return '✕';
    case 'unresponsive':
      return '!';
    case 'unknown':
      return '?';
    case 'up':
      return '✓';
    case 'disabled':
      return '–';
    case 'unmanaged':
      return null;
  }
}

/** A node "has a problem": down, not responding, or open alerts. */
export function nodeHasProblem(node: TopoNode): boolean {
  return node.state === 'down' || node.state === 'unresponsive' || node.openAlerts > 0;
}

/** A link "has a problem": down or above the utilisation threshold. */
export function linkHasProblem(state: LinkState): boolean {
  return state === 'down' || state === 'high_util';
}

// ---------------------------------------------------------------------------------------------
// Layers of the automatic layout (docs/25 §2.3)
// ---------------------------------------------------------------------------------------------

/** Device types of the edge layer. */
const EDGE_TYPES: ReadonlySet<string> = new Set(['router', 'firewall', 'load_balancer']);

/**
 * The layer of each node without dependencies (docs/25 §2.3): routers, firewalls and load
 * balancers 0, core switches 1 (a switch linked to an edge device), switches 2, wireless and every
 * other or unknown type 3, unmanaged neighbours 4.
 */
export function typeLayers(
  nodes: readonly Pick<TopoNode, 'id' | 'kind' | 'type'>[],
  links: readonly { readonly a: string; readonly b: string }[],
): Map<string, number> {
  const typeOf = new Map(nodes.map((n) => [n.id, n.type] as const));
  const nearEdge = new Set<string>();
  for (const link of links) {
    const ta = typeOf.get(link.a) ?? null;
    const tb = typeOf.get(link.b) ?? null;
    if (ta !== null && EDGE_TYPES.has(ta)) nearEdge.add(link.b);
    if (tb !== null && EDGE_TYPES.has(tb)) nearEdge.add(link.a);
  }
  const out = new Map<string, number>();
  for (const n of nodes) {
    let layer: number;
    if (n.kind === 'unmanaged') {
      layer = 4;
    } else if (n.type !== null && EDGE_TYPES.has(n.type)) {
      layer = 0;
    } else if (n.type === 'switch') {
      layer = nearEdge.has(n.id) ? 1 : 2;
    } else {
      layer = 3;
    }
    out.set(n.id, layer);
  }
  return out;
}

/**
 * The layer of each node (docs/25 §2.3): the dependency depth for the nodes that have a dependency
 * (a node depends on its parents: parents above), the device type order for the others. Cycles
 * (a configuration error) are cut: a node already on the path counts as a root.
 */
export function nodeLayers(
  nodes: readonly Pick<TopoNode, 'id' | 'kind' | 'type'>[],
  links: readonly { readonly a: string; readonly b: string }[],
  dependencies: readonly TopoDependency[],
): Map<string, number> {
  const byType = typeLayers(nodes, links);
  const known = new Set(nodes.map((n) => n.id));
  const parents = new Map<string, string[]>();
  const inDeps = new Set<string>();
  for (const d of dependencies) {
    if (!known.has(d.from) || !known.has(d.to) || d.from === d.to) {
      continue;
    }
    inDeps.add(d.from);
    inDeps.add(d.to);
    const list = parents.get(d.from);
    if (list === undefined) {
      parents.set(d.from, [d.to]);
    } else {
      list.push(d.to);
    }
  }
  if (inDeps.size === 0) {
    return byType;
  }
  const depth = new Map<string, number>();
  const visit = (id: string, path: Set<string>): number => {
    const done = depth.get(id);
    if (done !== undefined) {
      return done;
    }
    path.add(id);
    let d = 0;
    for (const p of [...(parents.get(id) ?? [])].sort(compareText)) {
      if (path.has(p)) {
        continue;
      }
      d = Math.max(d, visit(p, path) + 1);
    }
    path.delete(id);
    depth.set(id, d);
    return d;
  };
  const out = new Map(byType);
  for (const id of [...inDeps].sort(compareText)) {
    out.set(id, visit(id, new Set()));
  }
  return out;
}

// ---------------------------------------------------------------------------------------------
// Filters
// ---------------------------------------------------------------------------------------------

/**
 * The graph with only what has a problem (docs/25 "문제만 보기"): nodes down, not responding or
 * with open alerts, links down or over the threshold, and the nodes at either end of such a link.
 */
export function problemsOnly(graph: TopoGraph): TopoGraph {
  const keep = new Set<string>();
  for (const n of graph.nodes) {
    if (nodeHasProblem(n)) keep.add(n.id);
  }
  const links = graph.links.filter((l) => linkHasProblem(l.state));
  for (const l of links) {
    keep.add(l.a.node);
    keep.add(l.b.node);
  }
  return {
    ...graph,
    nodes: graph.nodes.filter((n) => keep.has(n.id)),
    links,
    dependencies: graph.dependencies.filter((d) => keep.has(d.from) && keep.has(d.to)),
  };
}

/** Nodes whose name or address contains the text (case-insensitive), best match first. */
export function searchNodes(nodes: readonly TopoNode[], text: string): TopoNode[] {
  const q = text.trim().toLowerCase();
  if (q === '') {
    return [];
  }
  const scored: { readonly node: TopoNode; readonly score: number }[] = [];
  for (const node of nodes) {
    const name = String(node.name).toLowerCase();
    const address = (node.address ?? '').toLowerCase();
    let score = -1;
    if (name === q || address === q) score = 0;
    else if (name.startsWith(q) || address.startsWith(q)) score = 1;
    else if (name.includes(q) || address.includes(q)) score = 2;
    if (score >= 0) scored.push({ node, score });
  }
  return scored
    .sort(
      (x, y) =>
        x.score - y.score ||
        compareText(String(x.node.name).toLowerCase(), String(y.node.name).toLowerCase()) ||
        compareText(x.node.id, y.node.id),
    )
    .map((s) => s.node);
}

/** Counts of the map's nodes by state and of its links by state (the legend and the header). */
export function graphCounts(graph: Pick<TopoGraph, 'nodes' | 'links'>): {
  readonly nodes: Readonly<Record<NodeState, number>>;
  readonly links: Readonly<Record<LinkState, number>>;
  readonly alerts: number;
} {
  const nodes: Record<NodeState, number> = {
    down: 0,
    unresponsive: 0,
    unknown: 0,
    unmanaged: 0,
    up: 0,
    disabled: 0,
  };
  const links: Record<LinkState, number> = { down: 0, high_util: 0, ok: 0, unknown: 0 };
  let alerts = 0;
  for (const n of graph.nodes) {
    nodes[n.state] += 1;
    alerts += n.openAlerts;
  }
  for (const l of graph.links) {
    links[l.state] += 1;
  }
  return { nodes, links, alerts };
}

/** The links of one node (either end), for its side panel. */
export function linksOf(links: readonly TopoLink[], nodeId: string): TopoLink[] {
  return links.filter((l) => l.a.node === nodeId || l.b.node === nodeId);
}

/** The other end of a link as seen from `nodeId`. */
export function otherEnd(link: TopoLink, nodeId: string): { local: LinkEnd; remote: LinkEnd } {
  return link.a.node === nodeId
    ? { local: link.a, remote: link.b }
    : { local: link.b, remote: link.a };
}
