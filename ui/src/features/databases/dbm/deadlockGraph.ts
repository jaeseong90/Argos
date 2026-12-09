// SPDX-License-Identifier: Apache-2.0
//
// The layout of a SQL Server deadlock graph (docs/21 §1 "데드락(SQL Server: 희생자·생존자, 그래프)",
// ADR-0011 C-323): the server reads the masked system_health report into processes, resources and
// wait-for edges (waiter process → resource → owner process); this module places them for one SVG:
// processes in the left column (victims marked), resources in the right one, a dashed "waits for"
// arrow from a waiting process to the resource and a solid "held by" arrow from the resource back
// to the process that holds it, so a cycle reads as arrows going round. Pure geometry: the
// component draws it with text nodes only (SafeSvgText).
import type { DbmDeadlockGraph } from '../../../api/dbm';

/** The drawing's coordinate width (the SVG scales to its box: no horizontal scroll). */
export const GRAPH_WIDTH = 720;
const MARGIN = 16;
const NODE_WIDTH = 250;
const NODE_HEIGHT = 62;
const ROW = 84;
const RESOURCE_X = GRAPH_WIDTH - MARGIN - NODE_WIDTH;

export interface PlacedNode {
  readonly id: string;
  readonly x: number;
  readonly y: number;
  readonly width: number;
  readonly height: number;
}

export interface PlacedEdge {
  /** waits: process → resource; holds: resource → process. */
  readonly kind: 'waits' | 'holds';
  readonly from: string;
  readonly to: string;
  /** The lock mode asked for (waits) or held (holds), as reported; null when absent. */
  readonly mode: string | null;
  /** SVG path data of the arrow. */
  readonly path: string;
  /** Where the mode label sits. */
  readonly labelX: number;
  readonly labelY: number;
}

export interface DeadlockLayout {
  readonly width: number;
  readonly height: number;
  readonly processes: readonly PlacedNode[];
  readonly resources: readonly PlacedNode[];
  readonly edges: readonly PlacedEdge[];
}

function curve(x1: number, y1: number, x2: number, y2: number): string {
  const dx = (x2 - x1) / 2;
  return `M${String(x1)},${String(y1)} C${String(x1 + dx)},${String(y1)} ${String(x2 - dx)},${String(y2)} ${String(x2)},${String(y2)}`;
}

/** Places the graph's nodes and arrows (duplicate arrows drawn once). */
export function layoutDeadlock(graph: DbmDeadlockGraph): DeadlockLayout {
  const processes = graph.processes.map((p, i): PlacedNode => ({
    id: p.id,
    x: MARGIN,
    y: MARGIN + i * ROW,
    width: NODE_WIDTH,
    height: NODE_HEIGHT,
  }));
  const resources = graph.resources.map((r, i): PlacedNode => ({
    id: r.id,
    x: RESOURCE_X,
    y: MARGIN + i * ROW,
    width: NODE_WIDTH,
    height: NODE_HEIGHT,
  }));
  const processAt = new Map(processes.map((n) => [n.id, n]));
  const resourceAt = new Map(resources.map((n) => [n.id, n]));
  const seen = new Set<string>();
  const edges: PlacedEdge[] = [];
  const add = (kind: 'waits' | 'holds', process: string, resource: string, mode: string | null) => {
    const key = `${kind}|${process}|${resource}`;
    const p = processAt.get(process);
    const r = resourceAt.get(resource);
    if (seen.has(key) || p === undefined || r === undefined) {
      return;
    }
    seen.add(key);
    // Waits leave the process a third down its box; holds come back two thirds down, so the two
    // directions between the same pair never overlap.
    if (kind === 'waits') {
      const x1 = p.x + p.width;
      const y1 = p.y + p.height / 3;
      const x2 = r.x;
      const y2 = r.y + r.height / 3;
      edges.push({
        kind,
        from: process,
        to: resource,
        mode,
        path: curve(x1, y1, x2, y2),
        labelX: (x1 + x2) / 2,
        labelY: (y1 + y2) / 2 - 4,
      });
    } else {
      const x1 = r.x;
      const y1 = r.y + (2 * r.height) / 3;
      const x2 = p.x + p.width;
      const y2 = p.y + (2 * p.height) / 3;
      edges.push({
        kind,
        from: resource,
        to: process,
        mode,
        path: curve(x1, y1, x2, y2),
        labelX: (x1 + x2) / 2,
        labelY: (y1 + y2) / 2 + 12,
      });
    }
  };
  for (const e of graph.edges) {
    add('waits', e.waiter, e.resource, e.waiter_mode);
    add('holds', e.owner, e.resource, e.owner_mode);
  }
  // Holders and waiters the report lists outside the cycle's edges.
  for (const r of graph.resources) {
    for (const w of r.waiters) add('waits', w.process, r.id, w.mode);
    for (const o of r.owners) add('holds', o.process, r.id, o.mode);
  }
  const rows = Math.max(1, processes.length, resources.length);
  return {
    width: GRAPH_WIDTH,
    height: MARGIN * 2 + (rows - 1) * ROW + NODE_HEIGHT,
    processes,
    resources,
    edges,
  };
}

/** The processes in a cycle: each waits for a resource another holds (the deadlock itself). */
export function cycleProcesses(graph: DbmDeadlockGraph): Set<string> {
  const waitsFor = new Map<string, Set<string>>();
  for (const e of graph.edges) {
    const set = waitsFor.get(e.waiter) ?? new Set<string>();
    set.add(e.owner);
    waitsFor.set(e.waiter, set);
  }
  const inCycle = new Set<string>();
  for (const start of waitsFor.keys()) {
    const stack = [...(waitsFor.get(start) ?? [])];
    const visited = new Set<string>();
    while (stack.length > 0) {
      const next = stack.pop();
      if (next === undefined || visited.has(next)) continue;
      if (next === start) {
        inCycle.add(start);
        break;
      }
      visited.add(next);
      stack.push(...(waitsFor.get(next) ?? []));
    }
  }
  return inCycle;
}
