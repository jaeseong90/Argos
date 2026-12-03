// SPDX-License-Identifier: Apache-2.0
//
// Layered layout of the application map (docs/15 §9.15 "계층형 고정 배치"): callers on the left,
// callees on the right. A small Sugiyama-style pass written here (no graph library, docs/15 §2.1):
//   1. cycles are broken by a depth-first search in id order (an edge back to a node on the stack
//      is reversed for the layering only);
//   2. layers by the longest path from the sources, so every callee sits right of its callers;
//   3. order inside a layer by barycentre sweeps (down then up, a fixed number of rounds, stable
//      ties), which keeps edges short and crossings few;
//   4. coordinates: one column per layer as wide as its widest node, nodes stacked with a gap and
//      each column centred on the tallest one; nodes without any edge go on a grid below.
// The result is a pure function of the input sets (ids sorted first), so the same map always gets
// the same picture, and nodes never overlap (columns are disjoint, a column is a stack).

export interface LayoutNode {
  readonly id: string;
  readonly width: number;
  readonly height: number;
}

export interface LayoutEdge {
  readonly from: string;
  readonly to: string;
}

export interface Point {
  readonly x: number;
  readonly y: number;
}

export interface LayoutOptions {
  /** Horizontal gap between columns. */
  readonly gapX?: number;
  /** Vertical gap between nodes of a column. */
  readonly gapY?: number;
  /** Space around the drawing. */
  readonly padding?: number;
  /** Barycentre rounds (one round = one down and one up sweep). */
  readonly rounds?: number;
}

export interface LayoutResult {
  /** Top-left corner of every node. */
  readonly positions: ReadonlyMap<string, Point>;
  /** Layer (column) of every connected node; isolated nodes are not in a layer. */
  readonly layerOf: ReadonlyMap<string, number>;
  /** Node ids per layer, top to bottom. */
  readonly layers: readonly (readonly string[])[];
  /** Size of the drawing, padding included. */
  readonly width: number;
  readonly height: number;
}

const DEFAULTS = { gapX: 96, gapY: 24, padding: 24, rounds: 4 } as const;

function byId(a: string, b: string): number {
  return a < b ? -1 : a > b ? 1 : 0;
}

/** The directed edges used for the layering: no self-loops, back edges of the DFS reversed. */
function acyclicEdges(ids: readonly string[], edges: readonly LayoutEdge[]): [string, string][] {
  const known = new Set(ids);
  const out = new Map<string, string[]>();
  for (const id of ids) {
    out.set(id, []);
  }
  const unique = new Set<string>();
  for (const e of edges) {
    if (e.from === e.to || !known.has(e.from) || !known.has(e.to)) {
      continue;
    }
    const key = `${e.from}\u0000${e.to}`;
    if (!unique.has(key)) {
      unique.add(key);
      out.get(e.from)?.push(e.to);
    }
  }
  for (const list of out.values()) {
    list.sort(byId);
  }
  const state = new Map<string, 1 | 2>(); // 1 on the stack, 2 done
  const result: [string, string][] = [];
  for (const root of ids) {
    if (state.has(root)) {
      continue;
    }
    // Iterative DFS: [node, next child index].
    const stack: [string, number][] = [[root, 0]];
    state.set(root, 1);
    while (stack.length > 0) {
      const top = stack[stack.length - 1];
      if (top === undefined) {
        break;
      }
      const [node, index] = top;
      const children = out.get(node) ?? [];
      if (index >= children.length) {
        state.set(node, 2);
        stack.pop();
        continue;
      }
      top[1] = index + 1;
      const child = children[index] ?? node;
      const s = state.get(child);
      if (s === 1) {
        result.push([child, node]); // back edge: reversed
      } else {
        result.push([node, child]);
        if (s === undefined) {
          state.set(child, 1);
          stack.push([child, 0]);
        }
      }
    }
  }
  return result;
}

/** Longest-path layers of a DAG (sources 0), in a deterministic topological order. */
function longestPathLayers(ids: readonly string[], dag: readonly [string, string][]) {
  const indegree = new Map<string, number>(ids.map((id) => [id, 0]));
  const next = new Map<string, string[]>(ids.map((id) => [id, []]));
  for (const [from, to] of dag) {
    next.get(from)?.push(to);
    indegree.set(to, (indegree.get(to) ?? 0) + 1);
  }
  const layer = new Map<string, number>(ids.map((id) => [id, 0]));
  const queue = ids.filter((id) => indegree.get(id) === 0);
  for (let i = 0; i < queue.length; i += 1) {
    const node = queue[i] ?? '';
    const l = layer.get(node) ?? 0;
    for (const to of next.get(node) ?? []) {
      layer.set(to, Math.max(layer.get(to) ?? 0, l + 1));
      const d = (indegree.get(to) ?? 0) - 1;
      indegree.set(to, d);
      if (d === 0) {
        queue.push(to);
      }
    }
  }
  return layer;
}

/** Orders each layer by the barycentre of its neighbours in the layers before (or after). */
function sweep(
  layers: string[][],
  neighbours: ReadonlyMap<string, readonly string[]>,
  layerOf: ReadonlyMap<string, number>,
  rounds: number,
): void {
  const index = new Map<string, number>();
  const reindex = (): void => {
    for (const layer of layers) {
      layer.forEach((id, i) => index.set(id, i));
    }
  };
  reindex();
  const order = (l: number, before: boolean): void => {
    const layer = layers[l];
    if (layer === undefined) {
      return;
    }
    const keyed = layer.map((id, i) => {
      const ns = (neighbours.get(id) ?? []).filter((n) => {
        const nl = layerOf.get(n);
        return nl !== undefined && (before ? nl < l : nl > l);
      });
      const centre =
        ns.length === 0 ? i : ns.reduce((sum, n) => sum + (index.get(n) ?? 0), 0) / ns.length;
      return { id, centre, i };
    });
    keyed.sort((a, b) => a.centre - b.centre || a.i - b.i);
    const sorted = keyed.map((k) => k.id);
    layers[l] = sorted;
    sorted.forEach((id, i) => index.set(id, i));
  };
  for (let r = 0; r < rounds; r += 1) {
    for (let l = 1; l < layers.length; l += 1) {
      order(l, true);
    }
    for (let l = layers.length - 2; l >= 0; l -= 1) {
      order(l, false);
    }
  }
}

/**
 * Lays out the map: callers left, callees right, no overlaps. `nodes` and `edges` may come in any
 * order; edges naming unknown nodes are ignored.
 */
export function layeredLayout(
  nodes: readonly LayoutNode[],
  edges: readonly LayoutEdge[],
  options: LayoutOptions = {},
): LayoutResult {
  const gapX = options.gapX ?? DEFAULTS.gapX;
  const gapY = options.gapY ?? DEFAULTS.gapY;
  const padding = options.padding ?? DEFAULTS.padding;
  const rounds = options.rounds ?? DEFAULTS.rounds;
  const size = new Map<string, LayoutNode>();
  for (const n of nodes) {
    size.set(n.id, n);
  }
  const ids = [...size.keys()].sort(byId);
  const neighbours = new Map<string, string[]>(ids.map((id) => [id, []]));
  for (const e of edges) {
    if (e.from !== e.to && size.has(e.from) && size.has(e.to)) {
      neighbours.get(e.from)?.push(e.to);
      neighbours.get(e.to)?.push(e.from);
    }
  }
  for (const list of neighbours.values()) {
    list.sort(byId);
  }
  const connected = ids.filter((id) => (neighbours.get(id) ?? []).length > 0);
  const isolated = ids.filter((id) => (neighbours.get(id) ?? []).length === 0);

  const layer = longestPathLayers(connected, acyclicEdges(connected, edges));
  const layers: string[][] = [];
  for (const id of connected) {
    const l = layer.get(id) ?? 0;
    while (layers.length <= l) {
      layers.push([]);
    }
    layers[l]?.push(id);
  }
  sweep(layers, neighbours, layer, rounds);

  const positions = new Map<string, Point>();
  const columnWidth = layers.map((col) =>
    col.reduce((w, id) => Math.max(w, size.get(id)?.width ?? 0), 0),
  );
  const columnHeight = layers.map((col) =>
    col.reduce((h, id, i) => h + (size.get(id)?.height ?? 0) + (i > 0 ? gapY : 0), 0),
  );
  const tallest = columnHeight.reduce((m, h) => Math.max(m, h), 0);
  let x = padding;
  layers.forEach((col, l) => {
    const width = columnWidth[l] ?? 0;
    let y = padding + (tallest - (columnHeight[l] ?? 0)) / 2;
    for (const id of col) {
      const n = size.get(id);
      if (n === undefined) {
        continue;
      }
      // Centred in the column, so narrow nodes line up with wide ones.
      positions.set(id, { x: x + (width - n.width) / 2, y });
      y += n.height + gapY;
    }
    x += width + gapX;
  });
  let width = layers.length === 0 ? padding : x - gapX;
  let height = layers.length === 0 ? padding : padding + tallest;

  if (isolated.length > 0) {
    const cell = isolated.reduce(
      (m, id) => ({
        w: Math.max(m.w, size.get(id)?.width ?? 0),
        h: Math.max(m.h, size.get(id)?.height ?? 0),
      }),
      { w: 0, h: 0 },
    );
    const columns = Math.max(3, layers.length, Math.ceil(Math.sqrt(isolated.length)));
    const top = layers.length === 0 ? padding : height + gapY * 2;
    isolated.forEach((id, i) => {
      const n = size.get(id);
      if (n === undefined) {
        return;
      }
      const c = i % columns;
      const r = Math.floor(i / columns);
      positions.set(id, {
        x: padding + c * (cell.w + gapX / 2) + (cell.w - n.width) / 2,
        y: top + r * (cell.h + gapY),
      });
    });
    const rows = Math.ceil(isolated.length / columns);
    width = Math.max(
      width,
      padding + Math.min(columns, isolated.length) * (cell.w + gapX / 2) - gapX / 2,
    );
    height = top + rows * (cell.h + gapY) - gapY;
  }
  return {
    positions,
    layerOf: layer,
    layers,
    width: width + padding,
    height: height + padding,
  };
}

/** The bounding box of positioned nodes (null without nodes). */
export function bounds(
  nodes: readonly LayoutNode[],
  positions: ReadonlyMap<string, Point>,
): { minX: number; minY: number; maxX: number; maxY: number } | null {
  let box: { minX: number; minY: number; maxX: number; maxY: number } | null = null;
  for (const n of nodes) {
    const p = positions.get(n.id);
    if (p === undefined) {
      continue;
    }
    box =
      box === null
        ? { minX: p.x, minY: p.y, maxX: p.x + n.width, maxY: p.y + n.height }
        : {
            minX: Math.min(box.minX, p.x),
            minY: Math.min(box.minY, p.y),
            maxX: Math.max(box.maxX, p.x + n.width),
            maxY: Math.max(box.maxY, p.y + n.height),
          };
  }
  return box;
}
