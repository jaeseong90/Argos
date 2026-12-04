// SPDX-License-Identifier: Apache-2.0
//
// Grouped view of a map (docs/15 §9.15, ADR-0010 C-271): on the environment map (and on the two-hop
// map of an application, for the applications around the centre) the databases and external hosts
// an application calls are drawn as one node per application ("3 databases · 4 hosts") with one
// edge from the application, so the picture shows the applications and the calls between them.
// A group opens on click (screen state) and shows that application's databases and hosts again;
// "Show all" draws every node of the answer. Pure functions: the server's answer is never changed,
// the side panel keeps reading it as it is.
import type { AppMapEdge, AppMapNode } from '../data/mapApi';

/** A group of one application's databases and external hosts. */
export interface GroupNode {
  readonly type: 'group';
  readonly id: string;
  /** The application node the group belongs to. */
  readonly owner: string;
  readonly dbCount: number;
  readonly externalCount: number;
  /** Sum of the grouped calls per minute (null when none of them has a rate). */
  readonly calls_per_min: number | null;
  /** Error rate of the grouped calls, weighted by calls (null without calls with a rate). */
  readonly error_rate: number | null;
}

/** A node as drawn: one of the answer, or a group. */
export type ViewNode = AppMapNode | GroupNode;

export interface MapView {
  readonly nodes: readonly ViewNode[];
  readonly edges: readonly AppMapEdge[];
  /** Groups drawn (0 when nothing is grouped). */
  readonly groups: number;
}

/** Fewer dependencies than this stay as they are (a group of one saves nothing). */
export const GROUP_MIN = 2;

const GROUP_PREFIX = 'deps:';

/** The id of the group node of an application node. */
export function groupId(owner: string): string {
  return `${GROUP_PREFIX}${owner}`;
}

/** The application node of a group id, or null for any other id. */
export function groupOwner(id: string): string | null {
  return id.startsWith(GROUP_PREFIX) ? id.slice(GROUP_PREFIX.length) : null;
}

export function isGroup(node: ViewNode): node is GroupNode {
  return node.type === 'group';
}

export interface GroupOptions {
  /** Application nodes whose databases and hosts are shown (never grouped). */
  readonly expanded: ReadonlySet<string>;
}

/**
 * The drawn nodes and edges: application→database and application→host edges of applications that
 * are not expanded and have at least GROUP_MIN of them become one edge to the application's group;
 * the databases and hosts that no drawn edge reaches any more are left out. Every other node and
 * edge is drawn as it is (application→application calls always).
 */
export function groupDependencies(
  nodes: readonly AppMapNode[],
  edges: readonly AppMapEdge[],
  options: GroupOptions,
): MapView {
  const byId = new Map(nodes.map((n) => [n.id, n]));
  const isApp = (id: string): boolean => byId.get(id)?.type === 'app';
  const isDependency = (edge: AppMapEdge): boolean =>
    isApp(edge.from) && byId.has(edge.to) && !isApp(edge.to);

  // Dependencies per application that may be grouped.
  const grouped = new Map<string, AppMapEdge[]>();
  for (const edge of edges) {
    if (isDependency(edge) && !options.expanded.has(edge.from)) {
      const list = grouped.get(edge.from) ?? [];
      list.push(edge);
      grouped.set(edge.from, list);
    }
  }
  for (const [owner, list] of [...grouped]) {
    if (list.length < GROUP_MIN) {
      grouped.delete(owner);
    }
  }
  if (grouped.size === 0) {
    return { nodes, edges, groups: 0 };
  }

  const keptEdges: AppMapEdge[] = [];
  const reached = new Set<string>();
  for (const edge of edges) {
    if (isDependency(edge) && grouped.has(edge.from)) {
      continue;
    }
    keptEdges.push(edge);
    reached.add(edge.from);
    reached.add(edge.to);
  }

  const groupNodes: GroupNode[] = [];
  const groupEdges: AppMapEdge[] = [];
  for (const [owner, list] of grouped) {
    let dbCount = 0;
    let externalCount = 0;
    let rate: number | null = null;
    let calls = 0;
    let errorCalls = 0;
    let errorBase = 0;
    for (const edge of list) {
      if (byId.get(edge.to)?.type === 'db') {
        dbCount += 1;
      } else {
        externalCount += 1;
      }
      if (edge.calls_per_min !== null && Number.isFinite(edge.calls_per_min)) {
        rate = (rate ?? 0) + edge.calls_per_min;
      }
      calls += edge.calls;
      if (edge.error_rate !== null && Number.isFinite(edge.error_rate) && edge.calls > 0) {
        errorCalls += edge.error_rate * edge.calls;
        errorBase += edge.calls;
      }
    }
    const errorRate = errorBase > 0 ? errorCalls / errorBase : null;
    const id = groupId(owner);
    groupNodes.push({
      type: 'group',
      id,
      owner,
      dbCount,
      externalCount,
      calls_per_min: rate,
      error_rate: errorRate,
    });
    groupEdges.push({
      from: owner,
      to: id,
      basis: 'client',
      calls,
      calls_per_min: rate,
      avg_ms: null,
      p95_ms: null,
      error_rate: errorRate,
      timeout_rate: null,
      time_share: null,
      estimated: false,
    });
  }

  // Applications always; databases and hosts while a drawn edge reaches them, or when they have no
  // edge at all in the answer (nobody's dependency, nothing to group them under).
  const withEdges = new Set<string>();
  for (const edge of edges) {
    withEdges.add(edge.from);
    withEdges.add(edge.to);
  }
  const keptNodes: ViewNode[] = nodes.filter(
    (n) => n.type === 'app' || reached.has(n.id) || !withEdges.has(n.id),
  );
  return {
    nodes: [...keptNodes, ...groupNodes],
    edges: [...keptEdges, ...groupEdges],
    groups: groupNodes.length,
  };
}
