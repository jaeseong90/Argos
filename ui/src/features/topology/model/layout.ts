// SPDX-License-Identifier: Apache-2.0
//
// The automatic layout of the device topology map (docs/25 §2.3, ADR-0011 C-322): a deterministic
// layered drawing computed in the browser (the server gives the graph and the saved positions).
//   1. layers: the dependency depth, else the device type order (graph.ts nodeLayers); empty
//      layers are dropped, so the drawing has no gaps;
//   2. order inside a layer: name order first, then two barycentre sweeps (down, then up) over
//      the links and dependencies to cut crossings; ties keep the previous order, then the name,
//      then the id, so the same input always gives the same picture;
//   3. coordinates: a row per layer, centred; a layer wider than MAX_PER_ROW wraps into several
//      rows of that layer;
//   4. more than GROUP_THRESHOLD nodes: one block per namespace, each laid out as above, blocks
//      packed left to right in rows (namespace order) so a large estate stays readable.
// Manual positions (a saved map): the saved point wins; a node without one takes its automatic
// point, nudged down the grid until it does not sit on a saved node, and is marked new.
import { nodeLayers, type TopoDependency, type TopoNode } from './graph';

export interface Point {
  readonly x: number;
  readonly y: number;
}

/** Horizontal distance between node centres of a row. */
export const NODE_GAP_X = 150;
/** Vertical distance between layers. */
export const LAYER_GAP_Y = 140;
/** Vertical distance between the wrapped rows of one layer. */
export const ROW_GAP_Y = 110;
/** Nodes of one row before the layer wraps. */
export const MAX_PER_ROW = 14;
/** Above this many nodes the map is laid out in namespace blocks (docs/25 §2.3). */
export const GROUP_THRESHOLD = 200;
/** Space between namespace blocks. */
export const BLOCK_GAP = 120;
/** Space above a block for its namespace title. */
export const BLOCK_TITLE = 40;
/** The grid that dragged nodes snap to (docs/25 "격자 맞춤"). */
export const GRID = 20;
/** Distance under which a new node is considered on top of a saved one. */
export const OVERLAP_DISTANCE = 60;
/** Space around the drawing. */
export const PADDING = 80;

export type LayoutInputNode = Pick<TopoNode, 'id' | 'kind' | 'type' | 'name' | 'namespace'>;

export interface LayoutInput {
  readonly nodes: readonly LayoutInputNode[];
  /** Link pairs (bundles or single links; direction does not matter). */
  readonly links: readonly { readonly a: string; readonly b: string }[];
  readonly dependencies: readonly TopoDependency[];
}

/** A namespace block of a grouped layout (its title and frame). */
export interface LayoutBlock {
  readonly namespace: string;
  readonly x: number;
  readonly y: number;
  readonly width: number;
  readonly height: number;
}

export interface LayoutResult {
  /** Centre of every node. */
  readonly positions: Map<string, Point>;
  /** Namespace blocks (empty when the map is not grouped). */
  readonly blocks: readonly LayoutBlock[];
}

function compareText(a: string, b: string): number {
  return a < b ? -1 : a > b ? 1 : 0;
}

function nameKey(node: LayoutInputNode): string {
  return String(node.name).toLowerCase();
}

function byName(a: LayoutInputNode, b: LayoutInputNode): number {
  return compareText(nameKey(a), nameKey(b)) || compareText(a.id, b.id);
}

/** Neighbours of every node over links and dependencies (both directions, no duplicates). */
function adjacency(input: LayoutInput, known: ReadonlySet<string>): Map<string, string[]> {
  const out = new Map<string, Set<string>>();
  const add = (x: string, y: string): void => {
    if (x === y || !known.has(x) || !known.has(y)) return;
    let set = out.get(x);
    if (set === undefined) {
      set = new Set();
      out.set(x, set);
    }
    set.add(y);
  };
  for (const l of input.links) {
    add(l.a, l.b);
    add(l.b, l.a);
  }
  for (const d of input.dependencies) {
    add(d.from, d.to);
    add(d.to, d.from);
  }
  const sorted = new Map<string, string[]>();
  for (const [id, set] of out) {
    sorted.set(id, [...set].sort(compareText));
  }
  return sorted;
}

/**
 * Reorders `layer` by the mean index of each node's neighbours in `fixed` (barycentre). Nodes
 * without a neighbour there keep their index as their weight; ties keep the current order.
 */
function barycentreSweep(
  layer: readonly LayoutInputNode[],
  fixedIndex: ReadonlyMap<string, number>,
  neighbours: ReadonlyMap<string, readonly string[]>,
): LayoutInputNode[] {
  const weighted = layer.map((node, index) => {
    let sum = 0;
    let count = 0;
    for (const n of neighbours.get(node.id) ?? []) {
      const at = fixedIndex.get(n);
      if (at !== undefined) {
        sum += at;
        count += 1;
      }
    }
    return { node, index, weight: count === 0 ? null : sum / count };
  });
  // Nodes without neighbours in the fixed layer stay in their slot relative to the others: they
  // take the weight of their current index scaled to the fixed layer's span.
  const span = Math.max(1, fixedIndex.size - 1);
  const scale = layer.length <= 1 ? 0 : span / (layer.length - 1);
  return weighted
    .map((w) => ({ ...w, weight: w.weight ?? w.index * scale }))
    .sort((x, y) => x.weight - y.weight || x.index - y.index)
    .map((w) => w.node);
}

/** Layers of one block, ordered and with barycentre sweeps applied. */
function orderedLayers(input: LayoutInput): LayoutInputNode[][] {
  const layerOf = nodeLayers(
    input.nodes.map((n) => ({ id: n.id, kind: n.kind, type: n.type })),
    input.links,
    input.dependencies,
  );
  const byLayer = new Map<number, LayoutInputNode[]>();
  for (const node of input.nodes) {
    const layer = layerOf.get(node.id) ?? 3;
    const list = byLayer.get(layer);
    if (list === undefined) {
      byLayer.set(layer, [node]);
    } else {
      list.push(node);
    }
  }
  const layers = [...byLayer.keys()]
    .sort((a, b) => a - b)
    .map((k) => [...(byLayer.get(k) ?? [])].sort(byName));
  const known = new Set(input.nodes.map((n) => n.id));
  const neighbours = adjacency(input, known);
  const indexOf = (layer: readonly LayoutInputNode[]): Map<string, number> =>
    new Map(layer.map((n, i) => [n.id, i] as const));
  // Sweep 1: top to bottom, each layer by the one above.
  for (let i = 1; i < layers.length; i += 1) {
    layers[i] = barycentreSweep(layers[i] ?? [], indexOf(layers[i - 1] ?? []), neighbours);
  }
  // Sweep 2: bottom to top, each layer by the one below.
  for (let i = layers.length - 2; i >= 0; i -= 1) {
    layers[i] = barycentreSweep(layers[i] ?? [], indexOf(layers[i + 1] ?? []), neighbours);
  }
  return layers;
}

/** Lays out one block with its top-left drawing corner at (0, 0); returns its size. */
function layoutBlock(input: LayoutInput): {
  positions: Map<string, Point>;
  width: number;
  height: number;
} {
  const layers = orderedLayers(input);
  const widest = layers.reduce((m, l) => Math.max(m, Math.min(l.length, MAX_PER_ROW)), 1);
  const width = (widest - 1) * NODE_GAP_X;
  const positions = new Map<string, Point>();
  let y = 0;
  layers.forEach((layer, li) => {
    if (li > 0) {
      y += LAYER_GAP_Y;
    }
    const rows = Math.max(1, Math.ceil(layer.length / MAX_PER_ROW));
    for (let r = 0; r < rows; r += 1) {
      const row = layer.slice(r * MAX_PER_ROW, (r + 1) * MAX_PER_ROW);
      const rowWidth = (row.length - 1) * NODE_GAP_X;
      // Wrapped rows are offset by half a gap so links between them do not run through nodes.
      const offset = r % 2 === 1 ? NODE_GAP_X / 2 : 0;
      const start = (width - rowWidth) / 2 + (row.length < MAX_PER_ROW ? 0 : offset);
      row.forEach((node, i) => {
        positions.set(node.id, { x: start + i * NODE_GAP_X, y });
      });
      if (r < rows - 1) {
        y += ROW_GAP_Y;
      }
    }
  });
  return { positions, width, height: y };
}

/** The automatic layout (pure: the same input gives the same positions). */
export function autoLayout(input: LayoutInput): LayoutResult {
  if (input.nodes.length === 0) {
    return { positions: new Map(), blocks: [] };
  }
  if (input.nodes.length <= GROUP_THRESHOLD) {
    const block = layoutBlock(input);
    const positions = new Map<string, Point>();
    for (const [id, p] of block.positions) {
      positions.set(id, { x: p.x + PADDING, y: p.y + PADDING });
    }
    return { positions, blocks: [] };
  }
  // Namespace blocks (unmanaged neighbours join the block of the device that sees them most).
  const groups = namespaceGroups(input);
  const laid = groups.map((g) => {
    const ids = new Set(g.nodes.map((n) => n.id));
    const block = layoutBlock({
      nodes: g.nodes,
      links: input.links.filter((l) => ids.has(l.a) && ids.has(l.b)),
      dependencies: input.dependencies.filter((d) => ids.has(d.from) && ids.has(d.to)),
    });
    return { namespace: g.namespace, ...block };
  });
  // Rows of blocks no wider than about the square root of the total area (a roughly square map).
  const area = laid.reduce(
    (sum, b) => sum + (b.width + NODE_GAP_X + BLOCK_GAP) * (b.height + BLOCK_TITLE + BLOCK_GAP),
    0,
  );
  const target = Math.max(Math.sqrt(area) * 1.4, ...laid.map((b) => b.width + NODE_GAP_X));
  const positions = new Map<string, Point>();
  const blocks: LayoutBlock[] = [];
  let x = PADDING;
  let y = PADDING;
  let rowHeight = 0;
  for (const b of laid) {
    const blockWidth = b.width + NODE_GAP_X;
    const blockHeight = b.height + BLOCK_TITLE + ROW_GAP_Y;
    if (x > PADDING && x - PADDING + blockWidth > target) {
      x = PADDING;
      y += rowHeight + BLOCK_GAP;
      rowHeight = 0;
    }
    for (const [id, p] of b.positions) {
      positions.set(id, { x: x + NODE_GAP_X / 2 + p.x, y: y + BLOCK_TITLE + ROW_GAP_Y / 2 + p.y });
    }
    blocks.push({ namespace: b.namespace, x, y, width: blockWidth, height: blockHeight });
    x += blockWidth + BLOCK_GAP;
    rowHeight = Math.max(rowHeight, blockHeight);
  }
  return { positions, blocks };
}

/** The namespace of each node for the grouped layout, groups in namespace order. */
export function namespaceGroups(
  input: LayoutInput,
): { readonly namespace: string; readonly nodes: LayoutInputNode[] }[] {
  const nsOf = new Map<string, string>();
  for (const n of input.nodes) {
    if (n.kind === 'device') {
      nsOf.set(n.id, n.namespace ?? 'default');
    }
  }
  // An unmanaged neighbour goes with the namespace of its first linked device (by id order).
  for (const n of [...input.nodes].sort((a, b) => compareText(a.id, b.id))) {
    if (n.kind !== 'unmanaged') continue;
    const linked = input.links
      .flatMap((l) => (l.a === n.id ? [l.b] : l.b === n.id ? [l.a] : []))
      .map((id) => nsOf.get(id))
      .filter((ns): ns is string => ns !== undefined)
      .sort(compareText);
    nsOf.set(n.id, linked[0] ?? 'default');
  }
  const groups = new Map<string, LayoutInputNode[]>();
  for (const n of input.nodes) {
    const ns = nsOf.get(n.id) ?? 'default';
    const list = groups.get(ns);
    if (list === undefined) groups.set(ns, [n]);
    else list.push(n);
  }
  return [...groups.keys()]
    .sort(compareText)
    .map((namespace) => ({ namespace, nodes: groups.get(namespace) ?? [] }));
}

/** A point on the drag grid. */
export function snapToGrid(point: Point, grid = GRID): Point {
  return { x: Math.round(point.x / grid) * grid, y: Math.round(point.y / grid) * grid };
}

/**
 * The positions of a map: saved points where there are some (snapped to the grid), the automatic
 * point for the others, nudged down the grid until it is clear of every saved node; `fresh` holds
 * the nodes without a saved point (marked "new device" on a manual map).
 */
export function mergePositions(
  auto: ReadonlyMap<string, Point>,
  saved: ReadonlyMap<string, Point>,
): { readonly positions: Map<string, Point>; readonly fresh: Set<string> } {
  const positions = new Map<string, Point>();
  const fresh = new Set<string>();
  const taken: Point[] = [];
  for (const [id] of auto) {
    const s = saved.get(id);
    if (s !== undefined && Number.isFinite(s.x) && Number.isFinite(s.y)) {
      const p = snapToGrid(s);
      positions.set(id, p);
      taken.push(p);
    }
  }
  if (taken.length === 0) {
    return { positions: new Map(auto), fresh };
  }
  const near = (p: Point): boolean =>
    taken.some(
      (q) => Math.abs(q.x - p.x) < OVERLAP_DISTANCE && Math.abs(q.y - p.y) < OVERLAP_DISTANCE,
    );
  for (const [id, a] of [...auto].sort((x, y) => compareText(x[0], y[0]))) {
    if (positions.has(id)) continue;
    fresh.add(id);
    let p = snapToGrid(a);
    for (let step = 0; step < 200 && near(p); step += 1) {
      p = { x: p.x, y: p.y + GRID * 2 };
    }
    positions.set(id, p);
    taken.push(p);
  }
  // Keep the automatic layout's key order (the drawing order).
  const ordered = new Map<string, Point>();
  for (const [id] of auto) {
    const p = positions.get(id);
    if (p !== undefined) ordered.set(id, p);
  }
  return { positions: ordered, fresh };
}

/** The bounding box of the positions (null when there are none). */
export function boundsOf(
  positions: ReadonlyMap<string, Point>,
): { minX: number; minY: number; maxX: number; maxY: number } | null {
  let box: { minX: number; minY: number; maxX: number; maxY: number } | null = null;
  for (const p of positions.values()) {
    box =
      box === null
        ? { minX: p.x, minY: p.y, maxX: p.x, maxY: p.y }
        : {
            minX: Math.min(box.minX, p.x),
            minY: Math.min(box.minY, p.y),
            maxX: Math.max(box.maxX, p.x),
            maxY: Math.max(box.maxY, p.y),
          };
  }
  return box;
}

/** A saved layout as the API stores it (node id to [x, y], at most `max` entries). */
export function layoutToSave(
  positions: ReadonlyMap<string, Point>,
  max = 600,
): Record<string, [number, number]> {
  const out: Record<string, [number, number]> = {};
  let n = 0;
  for (const [id, p] of positions) {
    if (n >= max) break;
    const s = snapToGrid(p);
    out[id] = [s.x, s.y];
    n += 1;
  }
  return out;
}

/** The saved layout of a map answer as points (entries that are not two finite numbers dropped). */
export function savedPositions(layout: unknown): Map<string, Point> {
  const out = new Map<string, Point>();
  if (typeof layout !== 'object' || layout === null) {
    return out;
  }
  for (const [id, value] of Object.entries(layout as Record<string, unknown>)) {
    if (
      Array.isArray(value) &&
      typeof value[0] === 'number' &&
      typeof value[1] === 'number' &&
      Number.isFinite(value[0]) &&
      Number.isFinite(value[1])
    ) {
      out.set(id, { x: value[0], y: value[1] });
    }
  }
  return out;
}

/** The view transform that fits the box into a viewport (zoom clamped), centred. */
export function fitView(
  box: { minX: number; minY: number; maxX: number; maxY: number } | null,
  width: number,
  height: number,
  options: { readonly margin?: number; readonly min?: number; readonly max?: number } = {},
): { x: number; y: number; k: number } {
  const margin = options.margin ?? 60;
  const min = options.min ?? 0.15;
  const max = options.max ?? 1.5;
  if (box === null || width <= 0 || height <= 0) {
    return { x: 0, y: 0, k: 1 };
  }
  const w = box.maxX - box.minX + margin * 2;
  const h = box.maxY - box.minY + margin * 2;
  const k = Math.min(max, Math.max(min, Math.min(width / w, height / h)));
  const cx = (box.minX + box.maxX) / 2;
  const cy = (box.minY + box.maxY) / 2;
  return { k, x: width / 2 - cx * k, y: height / 2 - cy * k };
}

/** The view transform that puts a point at the centre of the viewport at zoom `k`. */
export function focusView(
  point: Point,
  width: number,
  height: number,
  k: number,
): {
  x: number;
  y: number;
  k: number;
} {
  return { k, x: width / 2 - point.x * k, y: height / 2 - point.y * k };
}
