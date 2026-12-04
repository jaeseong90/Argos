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
//      each column centred on the tallest one; nodes without any edge go on a grid below;
//   5. bands (ADR-0010 C-271 round 3): a long chain of layers that would be far wider than the
//      view (`aspect`) wraps into bands of consecutive layers stacked top to bottom, so the whole
//      map fits at a readable zoom instead of a thin strip.
// Attached nodes (round 4: the group of an application's databases and hosts) take no layer of
// their own: they sit right under their owner in the owner's column, which halves the layers of an
// environment map. Small leaf nodes (databases, hosts) stack closer than the other nodes.
// The result is a pure function of the input sets (ids sorted first), so the same map always gets
// the same picture, and nodes never overlap (columns are disjoint, a column is a stack).

export interface LayoutNode {
  readonly id: string;
  readonly width: number;
  readonly height: number;
  /** A small leaf (database, host): stacks `gapCompact` from another compact node of its column. */
  readonly compact?: boolean;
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
  /**
   * Width to height ratio of the view the map is drawn in. With it, layers wrap into bands when
   * that lets the whole drawing fit at a larger zoom; without it, one band.
   */
  readonly aspect?: number;
  /** Vertical gap between bands. */
  readonly gapBand?: number;
  /** Vertical gap between two compact nodes of a column. */
  readonly gapCompact?: number;
  /**
   * Nodes drawn under another node in its column instead of in a layer of their own: child id to
   * owner id. An owner that is itself attached, or an unknown id, is ignored.
   */
  readonly attach?: ReadonlyMap<string, string>;
  /** Vertical gap between an owner and the nodes attached under it. */
  readonly gapAttach?: number;
}

export interface LayoutResult {
  /** Top-left corner of every node. */
  readonly positions: ReadonlyMap<string, Point>;
  /** Layer (column) of every connected node; isolated nodes are not in a layer. */
  readonly layerOf: ReadonlyMap<string, number>;
  /** Node ids per layer, top to bottom. */
  readonly layers: readonly (readonly string[])[];
  /** Band (0 = top) of every connected node and of the nodes attached to it. */
  readonly bandOf: ReadonlyMap<string, number>;
  /** Size of the drawing, padding included. */
  readonly width: number;
  readonly height: number;
}

const DEFAULTS = {
  gapX: 96,
  gapY: 24,
  padding: 24,
  rounds: 4,
  gapBand: 72,
  gapCompact: 8,
  gapAttach: 16,
} as const;

/** Fewest layers in a band (a band of one or two layers says nothing about the flow). */
const MIN_BAND_LAYERS = 3;

/**
 * How many consecutive layers each band holds: the split whose drawing fits a view of the given
 * aspect at the largest zoom (the scale of a view one unit high), the fewest bands on a tie.
 */
export function bandLayers(
  columnWidth: readonly number[],
  columnHeight: readonly number[],
  gapX: number,
  gapBand: number,
  aspect: number | undefined,
): number {
  const count = columnWidth.length;
  if (aspect === undefined || !(aspect > 0) || count < MIN_BAND_LAYERS * 2) {
    return Math.max(1, count);
  }
  let best = count;
  let bestScale = 0;
  for (let per = count; per >= MIN_BAND_LAYERS; per -= 1) {
    const bands = Math.ceil(count / per);
    let width = 0;
    let height = 0;
    for (let b = 0; b < bands; b += 1) {
      const widths = columnWidth.slice(b * per, (b + 1) * per);
      const heights = columnHeight.slice(b * per, (b + 1) * per);
      width = Math.max(width, widths.reduce((sum, w) => sum + w, 0) + gapX * (widths.length - 1));
      height += heights.reduce((m, h) => Math.max(m, h), 0) + (b > 0 ? gapBand : 0);
    }
    const scale = Math.min(aspect / width, 1 / height);
    // A clearly better zoom only (5 %): equal splits keep the fewer bands.
    if (scale > bestScale * 1.05) {
      best = per;
      bestScale = scale;
    }
  }
  return best;
}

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
  const gapCompact = options.gapCompact ?? DEFAULTS.gapCompact;
  const gapAttach = options.gapAttach ?? DEFAULTS.gapAttach;
  const real = new Map<string, LayoutNode>();
  for (const n of nodes) {
    real.set(n.id, n);
  }
  // Attached nodes: child to owner, and the children of every owner in id order.
  const ownerOf = new Map<string, string>();
  const childrenOf = new Map<string, string[]>();
  for (const [child, owner] of [...(options.attach ?? new Map<string, string>())].sort((a, b) =>
    byId(a[0], b[0]),
  )) {
    if (
      child !== owner &&
      real.has(child) &&
      real.has(owner) &&
      options.attach?.has(owner) !== true
    ) {
      ownerOf.set(child, owner);
      childrenOf.set(owner, [...(childrenOf.get(owner) ?? []), child]);
    }
  }
  // The boxes the layering places: an owner with its attached nodes is one tall box.
  const size = new Map<string, LayoutNode>();
  for (const n of real.values()) {
    if (ownerOf.has(n.id)) {
      continue;
    }
    const children = (childrenOf.get(n.id) ?? []).map((id) => real.get(id) ?? n);
    size.set(
      n.id,
      children.length === 0
        ? n
        : {
            id: n.id,
            width: children.reduce((w, c) => Math.max(w, c.width), n.width),
            height: children.reduce((h, c) => h + gapAttach + c.height, n.height),
          },
    );
  }
  /** The box an edge end is drawn in: an attached node counts as its owner. */
  const placed = (id: string): string => ownerOf.get(id) ?? id;
  const ids = [...size.keys()].sort(byId);
  const neighbours = new Map<string, string[]>(ids.map((id) => [id, []]));
  const layeringEdges: LayoutEdge[] = [];
  for (const e of edges) {
    const from = placed(e.from);
    const to = placed(e.to);
    if (from !== to && size.has(from) && size.has(to)) {
      neighbours.get(from)?.push(to);
      neighbours.get(to)?.push(from);
      layeringEdges.push({ from, to });
    }
  }
  for (const list of neighbours.values()) {
    list.sort(byId);
  }
  const connected = ids.filter((id) => (neighbours.get(id) ?? []).length > 0);
  const isolated = ids.filter((id) => (neighbours.get(id) ?? []).length === 0);

  const layer = longestPathLayers(connected, acyclicEdges(connected, layeringEdges));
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
  const bandOf = new Map<string, number>();
  /** The gap above the node at `index` of a column: closer between two compact leaves. */
  const gapAbove = (col: readonly string[], index: number): number =>
    index === 0
      ? 0
      : size.get(col[index - 1] ?? '')?.compact === true &&
          size.get(col[index] ?? '')?.compact === true
        ? gapCompact
        : gapY;
  const columnWidth = layers.map((col) =>
    col.reduce((w, id) => Math.max(w, size.get(id)?.width ?? 0), 0),
  );
  const columnHeight = layers.map((col) =>
    col.reduce((h, id, i) => h + (size.get(id)?.height ?? 0) + gapAbove(col, i), 0),
  );
  const gapBand = options.gapBand ?? DEFAULTS.gapBand;
  const per = bandLayers(columnWidth, columnHeight, gapX, gapBand, options.aspect);
  let top = padding;
  let width = padding;
  for (let first = 0; first < layers.length; first += per) {
    const band = layers.slice(first, first + per);
    const tallest = columnHeight.slice(first, first + per).reduce((m, h) => Math.max(m, h), 0);
    let x = padding;
    band.forEach((col, i) => {
      const l = first + i;
      const columnW = columnWidth[l] ?? 0;
      let y = top + (tallest - (columnHeight[l] ?? 0)) / 2;
      col.forEach((id, index) => {
        const n = size.get(id);
        if (n === undefined) {
          return;
        }
        y += gapAbove(col, index);
        // Centred in the column, so narrow nodes line up with wide ones.
        positions.set(id, { x: x + (columnW - n.width) / 2, y });
        bandOf.set(id, first / per);
        y += n.height;
      });
      x += columnW + gapX;
    });
    width = Math.max(width, x - gapX);
    top += tallest + gapBand;
  }
  let height = layers.length === 0 ? padding : top - gapBand;

  if (isolated.length > 0) {
    const cell = isolated.reduce(
      (m, id) => ({
        w: Math.max(m.w, size.get(id)?.width ?? 0),
        h: Math.max(m.h, size.get(id)?.height ?? 0),
      }),
      { w: 0, h: 0 },
    );
    const columns = Math.max(3, layers.length, Math.ceil(Math.sqrt(isolated.length)));
    const gridTop = layers.length === 0 ? padding : height + gapY * 2;
    isolated.forEach((id, i) => {
      const n = size.get(id);
      if (n === undefined) {
        return;
      }
      const c = i % columns;
      const r = Math.floor(i / columns);
      positions.set(id, {
        x: padding + c * (cell.w + gapX / 2) + (cell.w - n.width) / 2,
        y: gridTop + r * (cell.h + gapY),
      });
    });
    const rows = Math.ceil(isolated.length / columns);
    width = Math.max(
      width,
      padding + Math.min(columns, isolated.length) * (cell.w + gapX / 2) - gapX / 2,
    );
    height = gridTop + rows * (cell.h + gapY) - gapY;
  }
  // Unfold the owners: the owner at the top of its box, the attached nodes under it, centred.
  const layerOf = new Map(layer);
  for (const [owner, children] of childrenOf) {
    const box = size.get(owner);
    const own = real.get(owner);
    const p = positions.get(owner);
    if (box === undefined || own === undefined || p === undefined) {
      continue;
    }
    positions.set(owner, { x: p.x + (box.width - own.width) / 2, y: p.y });
    let y = p.y + own.height;
    for (const id of children) {
      const child = real.get(id);
      if (child === undefined) {
        continue;
      }
      y += gapAttach;
      positions.set(id, { x: p.x + (box.width - child.width) / 2, y });
      y += child.height;
      const l = layer.get(owner);
      if (l !== undefined) {
        layerOf.set(id, l);
      }
      const b = bandOf.get(owner);
      if (b !== undefined) {
        bandOf.set(id, b);
      }
    }
  }
  return {
    positions,
    layerOf,
    layers,
    bandOf,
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
