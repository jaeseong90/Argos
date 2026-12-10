// SPDX-License-Identifier: Apache-2.0
//
// The drawing of the device topology map (docs/25 §2, §5, ADR-0011 C-322): one SVG with the links
// under the nodes. A node is a shape by device type (own vendor-neutral drawing: circle router,
// octagon firewall, rounded rectangle switch, diamond load balancer, hexagon wireless, square
// other, dashed circle unmanaged neighbour) filled with its state colour and marked with the state
// glyph (✓ ✕ ! ? –), an open-alert count and a "new" mark for a device without a saved place.
// A link is one line per bundle of parallel links: colour, dash and a mid glyph by state, width by
// speed, "×n" for a bundle, faded when the neighbour data is stale; dependencies are dashed arrows.
// Names are drawn with SafeSvgText (one text node, SEC-131).
//
// Pan by dragging the background, zoom with the buttons or Ctrl/⌘ + wheel, fit to view. Nodes and
// links are focusable: Tab moves between them (left to right, top to bottom), Enter or Space opens
// the side panel. In edit mode a node is dragged (snapped to the grid on drop) or moved with Shift
// + arrow keys (the keyboard alternative to dragging, WCAG 2.5.7).
//
// Since docs/26 §3.3 (ADR-0011 C-327), all optional so the network overview's small map and the
// device screen draw as before:
//   - `highlight`: the impact range of a device. The device that stops gets a double ring, the
//     affected nodes a dashed ring, the links between them a dashed halo; the rest is dimmed. The
//     rings and the halo are patterns, not colours alone (the legend has both entries).
//   - `annotations`: area boxes behind the links, text notes over them, sub-map nodes beside the
//     devices (clicking one opens its map); `utilizationLabels` writes the utilisation on links.
//   - `editor`: the map editor. Click selects (Shift or Ctrl/⌘ adds and removes), a drag on the
//     background draws a marquee (Alt + drag or the middle button pans), dragging a selected item
//     moves the whole selection (snapped on drop, Esc puts it back), Shift + arrows move the
//     selection one grid step, a selected area is resized by its corner handle.
//   - `picking`: drawing a manual link, a click on a device picks it (`picked` are ringed).
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type KeyboardEvent,
  type PointerEvent,
} from 'react';
import { useTranslation } from 'react-i18next';

import type { Untrusted } from '../../api/untrusted';
import { SafeSvgText } from '../../components/SafeSvgText';
import { useFormat } from '../../i18n/format';
import { formatPercent } from '../../utils/format';

import { NO_ANNOTATIONS, type MapAnnotations, type SubmapState } from './model/annotations';
import { nodeKey, type SelectMode } from './model/editor';
import {
  linkLook,
  nodeGlyph,
  nodeHasProblem,
  type LinkBundle,
  type TopoDependency,
  type TopoNode,
} from './model/graph';
import type { TopoHighlight } from './model/impact';
import {
  boundsOf,
  fitView,
  focusView,
  GRID,
  snapToGrid,
  type LayoutBlock,
  type Point,
} from './model/layout';
import { AreaLayer, NoteLayer, SubmapLayer, type ItemProps } from './TopologyAnnotationLayer';

/** What the side panel shows. */
export type TopoSelection =
  { readonly kind: 'node'; readonly id: string } | { readonly kind: 'link'; readonly key: string };

export type LabelMode = 'always' | 'auto' | 'never';

export const ZOOM_MIN = 0.12;
export const ZOOM_MAX = 2.5;
const ZOOM_STEP = 1.25;
/** Below this zoom `auto` labels show only for problem and selected nodes. */
export const LABEL_ZOOM = 0.55;
/** Node radius (world px). */
export const NODE_R = 18;
const DRAG_THRESHOLD = 4;

interface View {
  readonly x: number;
  readonly y: number;
  readonly k: number;
}

/** A rectangle of the map (world px). */
export interface WorldRect {
  readonly x: number;
  readonly y: number;
  readonly w: number;
  readonly h: number;
}

/** The map editor as the canvas drives it (model/editor.ts holds the state). */
export interface CanvasEditor {
  /** Selected item keys: `node:<id>`, `area:<id>`, `note:<id>`, `submap:<id>`. */
  readonly selected: ReadonlySet<string>;
  readonly onSelectItems: (keys: readonly string[], mode: SelectMode) => void;
  /** A drag preview: the keys moved by (dx, dy) world px from the drag's start. */
  readonly onDrag: (keys: readonly string[], dx: number, dy: number) => void;
  /** A resize preview of an area box from the drag's start. */
  readonly onResize: (id: string, w: number, h: number) => void;
  readonly onDragEnd: () => void;
  readonly onDragCancel: () => void;
  /** One keyboard step of the keys (recorded). */
  readonly onNudge: (keys: readonly string[], dx: number, dy: number) => void;
  /** The item keys a marquee covers. */
  readonly keysIn: (rect: WorldRect) => readonly string[];
}

/** The part of the map the canvas shows (world px), for placing new annotations. */
export interface VisibleArea {
  readonly center: Point;
  readonly k: number;
}

interface DragBase {
  readonly pointer: number;
  readonly startX: number;
  readonly startY: number;
  moved: boolean;
}

type DragState =
  | (DragBase & { readonly mode: 'legacy'; readonly id: string; readonly origin: Point })
  | (DragBase & {
      readonly mode: 'items';
      readonly key: string;
      readonly keys: readonly string[];
      readonly nodeId: string | null;
      /** A click without a move: 'toggle' takes the item out, 'replace' keeps only it. */
      readonly onClick: SelectMode | null;
      readonly modifier: boolean;
    })
  | (DragBase & {
      readonly mode: 'resize';
      readonly id: string;
      readonly w: number;
      readonly h: number;
    })
  | (DragBase & {
      readonly mode: 'click';
      readonly nodeId: string | null;
      readonly mapId: string | null;
    });

interface Marquee {
  readonly pointer: number;
  readonly x0: number;
  readonly y0: number;
  readonly x1: number;
  readonly y1: number;
  readonly additive: boolean;
}

const ARROWS: Readonly<Record<string, Point>> = {
  ArrowLeft: { x: -GRID, y: 0 },
  ArrowRight: { x: GRID, y: 0 },
  ArrowUp: { x: 0, y: -GRID },
  ArrowDown: { x: 0, y: GRID },
};

const EMPTY_SET: ReadonlySet<string> = new Set();
const EMPTY_STATES: ReadonlyMap<string, SubmapState> = new Map();
const EMPTY_NAMES: ReadonlyMap<string, Untrusted> = new Map();

export interface TopologyCanvasProps {
  readonly nodes: readonly TopoNode[];
  readonly bundles: readonly LinkBundle[];
  readonly dependencies: readonly TopoDependency[];
  readonly positions: ReadonlyMap<string, Point>;
  readonly blocks?: readonly LayoutBlock[];
  /** Nodes without a saved place on a manual map ("new device"). */
  readonly fresh?: ReadonlySet<string>;
  readonly selection: TopoSelection | null;
  readonly onSelect: (selection: TopoSelection | null) => void;
  readonly labels?: LabelMode;
  /** Edit mode: nodes can be dragged and moved with Shift + arrows. */
  readonly editable?: boolean;
  readonly onMove?: (id: string, point: Point) => void;
  /** Changes when the drawing must fit the view again (another map, a reset layout). */
  readonly fitKey: string;
  /** A node to centre on (search); `focusKey` changes each time it is asked for. */
  readonly focusId?: string | null;
  readonly focusKey?: number;
  /** Compact drawing for a dashboard widget: no zoom buttons, fit on resize. */
  readonly compact?: boolean;
  /** The accessible name of the drawing. */
  readonly label: string;
  /** Words of a node state and type for the accessible names (trusted texts only). */
  readonly describeNode: (node: TopoNode) => string;
  readonly describeBundle: (bundle: LinkBundle) => string;
  /** The impact range to highlight (the rest is dimmed). */
  readonly highlight?: TopoHighlight | null;
  /** The saved map's annotations (area boxes, notes, sub-map nodes). */
  readonly annotations?: MapAnnotations;
  /** The state of each sub-map node's map, by sub-map node id. */
  readonly submaps?: ReadonlyMap<string, SubmapState>;
  /** Names of the saved maps (sub-map nodes without a state yet). */
  readonly mapNames?: ReadonlyMap<string, Untrusted>;
  /** Opens the map of a sub-map node (outside the editor). */
  readonly onOpenSubmap?: (mapId: string) => void;
  /** Write the utilisation on the links. */
  readonly utilizationLabels?: boolean;
  /** The map editor (selection, moves, marquee); replaces `editable` and `onMove`. */
  readonly editor?: CanvasEditor | null;
  /** Drawing a manual link: a click on a device picks it. */
  readonly picking?: boolean;
  /** Devices picked for a manual link. */
  readonly picked?: readonly string[];
  /** Told where the view is when it moves (to place new annotations in sight). */
  readonly onVisibleArea?: (area: VisibleArea) => void;
  readonly 'data-testid'?: string;
}

/** Pointer capture where the browser has it (jsdom has not). */
/** A node's part in the impact range: the device that stops, one it takes down, or neither. */
function impactRole(highlight: TopoHighlight | null, id: string): 'origin' | 'affected' | null {
  if (highlight === null) return null;
  if (id === highlight.origin) return 'origin';
  return highlight.nodes.has(id) ? 'affected' : null;
}

function capture(element: Element, pointerId: number): void {
  const target = element as Partial<Pick<Element, 'setPointerCapture'>>;
  target.setPointerCapture?.call(element, pointerId);
}

function clamp(n: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, n));
}

/** SVG path data from commands and numbers. */
function pathData(...parts: readonly (string | number)[]): string {
  return parts.map((part) => (typeof part === 'number' ? String(part) : part)).join(' ');
}

/** Element ids of a node's name and state words (its accessible name). */
function nodeIds(testId: string, index: number): { readonly name: string; readonly state: string } {
  return { name: `${testId}-name-${String(index)}`, state: `${testId}-state-${String(index)}` };
}

/** The outline of a node by device type (centred on 0, 0). */
export function nodeShape(node: Pick<TopoNode, 'kind' | 'type'>): {
  readonly kind: 'circle' | 'path';
  readonly d?: string;
  readonly name: string;
} {
  const r = NODE_R;
  if (node.kind === 'unmanaged') return { kind: 'circle', name: 'unmanaged' };
  switch (node.type) {
    case 'router':
      return { kind: 'circle', name: 'router' };
    case 'firewall': {
      const a = r * 0.414;
      return {
        kind: 'path',
        name: 'firewall',
        d: pathData(
          'M',
          -a,
          -r,
          'H',
          a,
          'L',
          r,
          -a,
          'V',
          a,
          'L',
          a,
          r,
          'H',
          -a,
          'L',
          -r,
          a,
          'V',
          -a,
          'Z',
        ),
      };
    }
    case 'switch':
      return {
        kind: 'path',
        name: 'switch',
        d: pathData('M', -r - 4, -r + 5, 'h', 2 * r + 8, 'v', 2 * r - 10, 'h', -(2 * r + 8), 'Z'),
      };
    case 'load_balancer':
      return {
        kind: 'path',
        name: 'load_balancer',
        d: pathData('M', 0, -r - 2, 'L', r + 2, 0, 'L', 0, r + 2, 'L', -r - 2, 0, 'Z'),
      };
    case 'wireless': {
      const h = r * 0.866;
      return {
        kind: 'path',
        name: 'wireless',
        d: pathData(
          'M',
          -r,
          0,
          'L',
          -r / 2,
          -h,
          'H',
          r / 2,
          'L',
          r,
          0,
          'L',
          r / 2,
          h,
          'H',
          -r / 2,
          'Z',
        ),
      };
    }
    default:
      return {
        kind: 'path',
        name: 'other',
        d: pathData('M', -r + 2, -r + 2, 'h', 2 * r - 4, 'v', 2 * r - 4, 'h', -(2 * r - 4), 'Z'),
      };
  }
}

export function TopologyCanvas({
  nodes,
  bundles,
  dependencies,
  positions,
  blocks = [],
  fresh,
  selection,
  onSelect,
  labels = 'auto',
  editable = false,
  onMove,
  fitKey,
  focusId = null,
  focusKey = 0,
  compact = false,
  label,
  describeNode,
  describeBundle,
  highlight = null,
  annotations = NO_ANNOTATIONS,
  submaps,
  mapNames,
  onOpenSubmap,
  utilizationLabels = false,
  editor = null,
  picking = false,
  picked,
  onVisibleArea,
  'data-testid': testId = 'topo-canvas',
}: TopologyCanvasProps) {
  const { t } = useTranslation(['common', 'topology']);
  const format = useFormat();
  const viewport = useRef<HTMLDivElement>(null);
  const [view, setView] = useState<View>({ x: 0, y: 0, k: 1 });
  const [hovered, setHovered] = useState<string | null>(null);
  const pan = useRef<{ x: number; y: number; vx: number; vy: number; id: number } | null>(null);
  const drag = useRef<DragState | null>(null);
  const [dragging, setDragging] = useState(false);
  const [marquee, setMarquee] = useState<Marquee | null>(null);
  // The editor while it is not picking (picking a device never moves anything).
  const active = picking ? null : editor;

  const latest = useRef(positions);
  useEffect(() => {
    latest.current = positions;
  });
  const size = (): { width: number; height: number } => {
    const element = viewport.current;
    return {
      width: element?.clientWidth || 960,
      height: element?.clientHeight || 540,
    };
  };
  const fit = useCallback((): void => {
    const { width, height } = size();
    setView(fitView(boundsOf(latest.current), width, height, { max: compact ? 1.2 : 1.5 }));
  }, [compact]);

  useEffect(() => {
    fit();
  }, [fitKey, fit]);

  // Tell the screen where the view is (new annotations are placed in sight).
  useEffect(() => {
    if (onVisibleArea === undefined) return;
    const { width, height } = size();
    onVisibleArea({
      center: { x: (width / 2 - view.x) / view.k, y: (height / 2 - view.y) / view.k },
      k: view.k,
    });
  }, [view, onVisibleArea]);

  // Esc puts a running drag back where it began.
  useEffect(() => {
    if (!dragging) return undefined;
    const onKey = (event: globalThis.KeyboardEvent): void => {
      if (event.key !== 'Escape') return;
      event.preventDefault();
      const d = drag.current;
      drag.current = null;
      setDragging(false);
      if (d !== null && d.moved) editor?.onDragCancel();
    };
    window.addEventListener('keydown', onKey);
    return () => {
      window.removeEventListener('keydown', onKey);
    };
  }, [dragging, editor]);

  // A dashboard widget refits when its card is resized.
  useEffect(() => {
    const element = viewport.current;
    if (!compact || element === null || typeof ResizeObserver !== 'function') {
      return undefined;
    }
    const observer = new ResizeObserver(() => {
      fit();
    });
    observer.observe(element);
    return () => {
      observer.disconnect();
    };
  }, [compact, fit]);

  // Centre on a searched node.
  useEffect(() => {
    if (focusId === null) return;
    const p = latest.current.get(focusId);
    if (p === undefined) return;
    const { width, height } = size();
    setView((v) => focusView(p, width, height, Math.max(v.k, 0.9)));
  }, [focusId, focusKey]);

  const zoomBy = (factor: number, origin?: { x: number; y: number }): void => {
    const { width, height } = size();
    const cx = origin?.x ?? width / 2;
    const cy = origin?.y ?? height / 2;
    setView((v) => {
      const k = clamp(v.k * factor, ZOOM_MIN, ZOOM_MAX);
      const ratio = k / v.k;
      return { k, x: cx - (cx - v.x) * ratio, y: cy - (cy - v.y) * ratio };
    });
  };

  useEffect(() => {
    const element = viewport.current;
    if (element === null) return undefined;
    const onWheel = (event: WheelEvent): void => {
      if (!event.ctrlKey && !event.metaKey) return;
      event.preventDefault();
      const rect = element.getBoundingClientRect();
      const factor = event.deltaY < 0 ? ZOOM_STEP : 1 / ZOOM_STEP;
      const cx = event.clientX - rect.left;
      const cy = event.clientY - rect.top;
      setView((v) => {
        const k = clamp(v.k * factor, ZOOM_MIN, ZOOM_MAX);
        const ratio = k / v.k;
        return { k, x: cx - (cx - v.x) * ratio, y: cy - (cy - v.y) * ratio };
      });
    };
    element.addEventListener('wheel', onWheel, { passive: false });
    return () => {
      element.removeEventListener('wheel', onWheel);
    };
  }, []);

  const local = (event: PointerEvent<HTMLDivElement>): Point => {
    const rect = event.currentTarget.getBoundingClientRect();
    return { x: event.clientX - rect.left, y: event.clientY - rect.top };
  };
  const onBackgroundDown = (event: PointerEvent<HTMLDivElement>): void => {
    const target = event.target as Element;
    if (target.closest('.topo-node, .topo-bundle, .topo-item, .topo-canvas__controls') !== null) {
      return;
    }
    if (active !== null && event.button === 0 && !event.altKey) {
      // The editor: a drag on the background draws a marquee.
      const p = local(event);
      setMarquee({
        pointer: event.pointerId,
        x0: p.x,
        y0: p.y,
        x1: p.x,
        y1: p.y,
        additive: event.shiftKey || event.ctrlKey || event.metaKey,
      });
      capture(event.currentTarget, event.pointerId);
      return;
    }
    pan.current = {
      x: event.clientX,
      y: event.clientY,
      vx: view.x,
      vy: view.y,
      id: event.pointerId,
    };
    capture(event.currentTarget, event.pointerId);
  };
  const onBackgroundMove = (event: PointerEvent<HTMLDivElement>): void => {
    if (marquee !== null && marquee.pointer === event.pointerId) {
      const at = local(event);
      setMarquee({ ...marquee, x1: at.x, y1: at.y });
      return;
    }
    const p = pan.current;
    if (p === null || p.id !== event.pointerId) return;
    setView((v) => ({ ...v, x: p.vx + event.clientX - p.x, y: p.vy + event.clientY - p.y }));
  };
  const onBackgroundUp = (event: PointerEvent<HTMLDivElement>): void => {
    if (marquee !== null && marquee.pointer === event.pointerId) {
      setMarquee(null);
      const at = local(event);
      const w = Math.abs(at.x - marquee.x0);
      const h = Math.abs(at.y - marquee.y0);
      if (active === null) return;
      if (w + h < DRAG_THRESHOLD) {
        // A click on the background: nothing selected (Shift keeps the selection).
        if (!marquee.additive) active.onSelectItems([], 'replace');
        onSelect(null);
        return;
      }
      const rect: WorldRect = {
        x: (Math.min(at.x, marquee.x0) - view.x) / view.k,
        y: (Math.min(at.y, marquee.y0) - view.y) / view.k,
        w: w / view.k,
        h: h / view.k,
      };
      active.onSelectItems(active.keysIn(rect), marquee.additive ? 'add' : 'replace');
      return;
    }
    const p = pan.current;
    if (p === null || p.id !== event.pointerId) return;
    pan.current = null;
    if (Math.abs(event.clientX - p.x) + Math.abs(event.clientY - p.y) < DRAG_THRESHOLD) {
      onSelect(null);
    }
  };

  const modifierOf = (event: {
    readonly shiftKey: boolean;
    readonly ctrlKey: boolean;
    readonly metaKey: boolean;
  }): boolean => event.shiftKey || event.ctrlKey || event.metaKey;

  /** Pointer down on a node or an annotation. */
  const onItemDown =
    (key: string, nodeId: string | null, mapId: string | null) =>
    (event: PointerEvent<SVGGElement>): void => {
      if (event.button !== 0) return;
      const base = {
        pointer: event.pointerId,
        startX: event.clientX,
        startY: event.clientY,
        moved: false,
      };
      if (active !== null) {
        const modifier = modifierOf(event);
        let keys: readonly string[];
        let onClick: SelectMode | null;
        if (active.selected.has(key)) {
          keys = [...active.selected];
          onClick = modifier ? 'toggle' : 'replace';
        } else {
          active.onSelectItems([key], modifier ? 'add' : 'replace');
          keys = modifier ? [...active.selected, key] : [key];
          onClick = null;
        }
        drag.current = { mode: 'items', key, keys, nodeId, onClick, modifier, ...base };
        setDragging(true);
      } else if (nodeId !== null && editable && !picking) {
        const origin = positions.get(nodeId);
        if (origin === undefined) return;
        drag.current = { mode: 'legacy', id: nodeId, origin, ...base };
      } else {
        drag.current = { mode: 'click', nodeId, mapId, ...base };
      }
      capture(event.currentTarget, event.pointerId);
      event.stopPropagation();
    };
  const onResizeDown =
    (id: string) =>
    (event: PointerEvent<SVGRectElement>): void => {
      const area = annotations.areas.find((a) => a.id === id);
      if (event.button !== 0 || active === null || area === undefined) return;
      drag.current = {
        mode: 'resize',
        id,
        pointer: event.pointerId,
        startX: event.clientX,
        startY: event.clientY,
        w: area.w,
        h: area.h,
        moved: false,
      };
      setDragging(true);
      capture(event.currentTarget, event.pointerId);
      event.stopPropagation();
    };
  const onItemMove = (event: PointerEvent<SVGElement>): void => {
    const d = drag.current;
    if (d === null || d.pointer !== event.pointerId) return;
    const dx = event.clientX - d.startX;
    const dy = event.clientY - d.startY;
    if (!d.moved && Math.abs(dx) + Math.abs(dy) < DRAG_THRESHOLD) return;
    d.moved = true;
    if (d.mode === 'legacy') {
      onMove?.(d.id, { x: d.origin.x + dx / view.k, y: d.origin.y + dy / view.k });
    } else if (d.mode === 'items') {
      active?.onDrag(d.keys, dx / view.k, dy / view.k);
    } else if (d.mode === 'resize') {
      active?.onResize(d.id, d.w + dx / view.k, d.h + dy / view.k);
    }
  };
  const onItemUp = (event: PointerEvent<SVGElement>): void => {
    const d = drag.current;
    if (d === null || d.pointer !== event.pointerId) return;
    drag.current = null;
    setDragging(false);
    switch (d.mode) {
      case 'legacy':
        if (d.moved) {
          const at = positions.get(d.id);
          if (at !== undefined) onMove?.(d.id, snapToGrid(at));
        } else {
          onSelect({ kind: 'node', id: d.id });
        }
        return;
      case 'items':
        if (d.moved) {
          active?.onDragEnd();
          return;
        }
        if (d.onClick !== null) active?.onSelectItems([d.key], d.onClick);
        // A plain click on a device also opens its panel; on an annotation it closes the panel.
        if (!d.modifier) onSelect(d.nodeId === null ? null : { kind: 'node', id: d.nodeId });
        return;
      case 'resize':
        if (d.moved) active?.onDragEnd();
        return;
      case 'click':
        if (d.moved) return;
        if (d.nodeId !== null) onSelect({ kind: 'node', id: d.nodeId });
        else if (d.mapId !== null) onOpenSubmap?.(d.mapId);
        return;
    }
  };
  const onItemCancel = (): void => {
    const d = drag.current;
    drag.current = null;
    setDragging(false);
    if (d !== null && d.moved && (d.mode === 'items' || d.mode === 'resize')) {
      active?.onDragCancel();
    }
  };
  const onItemKey =
    (key: string, nodeId: string | null, mapId: string | null) =>
    (event: KeyboardEvent<SVGGElement>): void => {
      if (event.key === 'Enter' || event.key === ' ') {
        event.preventDefault();
        if (active !== null) {
          const modifier = modifierOf(event);
          active.onSelectItems([key], modifier ? 'toggle' : 'replace');
          if (!modifier) onSelect(nodeId === null ? null : { kind: 'node', id: nodeId });
        } else if (nodeId !== null) {
          onSelect({ kind: 'node', id: nodeId });
        } else if (mapId !== null) {
          onOpenSubmap?.(mapId);
        }
        return;
      }
      const step = ARROWS[event.key];
      if (!event.shiftKey || step === undefined) return;
      if (active !== null) {
        event.preventDefault();
        active.onNudge(active.selected.has(key) ? [...active.selected] : [key], step.x, step.y);
        return;
      }
      if (!editable || picking || nodeId === null) return;
      const p = positions.get(nodeId);
      if (p === undefined) return;
      event.preventDefault();
      onMove?.(nodeId, snapToGrid({ x: p.x + step.x, y: p.y + step.y }));
    };
  /** Role, focus and handlers of an interactive annotation. */
  const bindItem = (key: string, target: { readonly mapId?: string }): ItemProps => {
    const mapId = target.mapId ?? null;
    return {
      role: active === null && mapId !== null ? 'link' : 'button',
      tabIndex: 0,
      'aria-pressed': active === null ? undefined : active.selected.has(key),
      onPointerDown: onItemDown(key, null, mapId),
      onPointerMove: onItemMove,
      onPointerUp: onItemUp,
      onPointerCancel: onItemCancel,
      onKeyDown: onItemKey(key, null, mapId),
    };
  };

  const selectedNode = selection?.kind === 'node' ? selection.id : null;
  const selectedBundle = selection?.kind === 'link' ? selection.key : null;
  const neighbours = useMemo(() => {
    if (selectedNode === null || highlight !== null) return null;
    const out = new Set<string>([selectedNode]);
    for (const b of bundles) {
      if (b.a === selectedNode) out.add(b.b);
      if (b.b === selectedNode) out.add(b.a);
    }
    return out;
  }, [bundles, selectedNode, highlight]);
  const pickedSet = useMemo(() => new Set(picked ?? []), [picked]);
  const selectedItems = editor?.selected ?? EMPTY_SET;

  // Tab order follows the picture: left to right, then top to bottom.
  const ordered = useMemo(
    () =>
      nodes
        .filter((n) => positions.has(n.id))
        .map((n, index) => ({ node: n, index, p: positions.get(n.id) ?? { x: 0, y: 0 } }))
        .sort((a, b) => a.p.y - b.p.y || a.p.x - b.p.x),
    [nodes, positions],
  );
  const showLabel = (node: TopoNode): boolean =>
    labels === 'always' ||
    (labels === 'auto' &&
      (view.k >= LABEL_ZOOM ||
        nodeHasProblem(node) ||
        node.id === selectedNode ||
        node.id === hovered ||
        node.id === focusId));

  return (
    <div
      ref={viewport}
      className={`topo-canvas${compact ? ' topo-canvas--compact' : ''}${editable || editor !== null ? ' topo-canvas--editing' : ''}${picking ? ' topo-canvas--picking' : ''}${highlight === null ? '' : ' topo-canvas--impact'}`}
      role="group"
      aria-label={label}
      data-testid={testId}
      onPointerDown={onBackgroundDown}
      onPointerMove={onBackgroundMove}
      onPointerUp={onBackgroundUp}
      onPointerCancel={() => {
        pan.current = null;
        setMarquee(null);
      }}
    >
      <svg className="topo-canvas__svg" width="100%" height="100%" data-zoom={view.k.toFixed(2)}>
        <defs>
          <marker
            id="topo-arrow"
            viewBox="0 0 10 10"
            refX="10"
            refY="5"
            markerWidth="8"
            markerHeight="8"
            orient="auto-start-reverse"
          >
            <path d="M0 0L10 5L0 10Z" className="topo-dep__head" />
          </marker>
          <pattern id="topo-grid" width={GRID} height={GRID} patternUnits="userSpaceOnUse">
            <path d={`M${String(GRID)} 0L0 0 0 ${String(GRID)}`} className="topo-grid__line" />
          </pattern>
        </defs>
        <g transform={`translate(${String(view.x)} ${String(view.y)}) scale(${String(view.k)})`}>
          {editable || editor !== null ? (
            <rect
              className="topo-grid"
              x={-4000}
              y={-4000}
              width={12000}
              height={12000}
              fill="url(#topo-grid)"
            />
          ) : null}
          {blocks.map((block) => (
            <g key={block.namespace} className="topo-block" data-testid="topo-block">
              <rect x={block.x} y={block.y} width={block.width} height={block.height} rx={10} />
              <SafeSvgText
                className="topo-block__title"
                x={block.x + 12}
                y={block.y + 24}
                value={block.namespace}
                maxChars={40}
              />
            </g>
          ))}
          <AreaLayer
            areas={annotations.areas}
            editing={active !== null}
            selected={selectedItems}
            bind={bindItem}
            onResizeDown={onResizeDown}
            idPrefix={testId}
          />
          {dependencies.map((dep) => {
            const from = positions.get(dep.from);
            const to = positions.get(dep.to);
            if (from === undefined || to === undefined) return null;
            const dx = to.x - from.x;
            const dy = to.y - from.y;
            const len = Math.hypot(dx, dy) || 1;
            const ux = dx / len;
            const uy = dy / len;
            return (
              <line
                key={`${dep.from}>${dep.to}`}
                className="topo-dep"
                x1={from.x + ux * NODE_R}
                y1={from.y + uy * NODE_R}
                x2={to.x - ux * (NODE_R + 4)}
                y2={to.y - uy * (NODE_R + 4)}
                strokeDasharray="4 4"
                markerEnd="url(#topo-arrow)"
                data-testid="topo-dependency"
              />
            );
          })}
          {bundles.map((bundle) => {
            const a = positions.get(bundle.a);
            const b = positions.get(bundle.b);
            if (a === undefined || b === undefined) return null;
            const look = linkLook(bundle);
            const mx = (a.x + b.x) / 2;
            const my = (a.y + b.y) / 2;
            const selected = bundle.key === selectedBundle;
            const inImpact = highlight?.bundles.has(bundle.key) ?? false;
            const dimmed =
              highlight !== null
                ? !inImpact
                : neighbours !== null && !(neighbours.has(bundle.a) && neighbours.has(bundle.b));
            const extra = bundle.count > 1;
            const mark = `${look.glyph ?? ''}${extra ? `×${String(bundle.count)}` : ''}`;
            const markWidth = 10 + 8 * Array.from(mark).length;
            const util =
              utilizationLabels && bundle.utilization !== null
                ? formatPercent(bundle.utilization / 100, format.locale, 0)
                : null;
            const utilY = my + (mark === '' ? 0 : 20);
            const utilWidth = 12 + 7 * (util?.length ?? 0);
            return (
              <g
                key={bundle.key}
                className={`topo-bundle${selected ? ' topo-bundle--selected' : ''}${dimmed ? ' topo-bundle--dimmed' : ''}${bundle.oneSide ? ' topo-bundle--one-side' : ''}${bundle.manual ? ' topo-bundle--manual' : ''}${inImpact ? ' topo-bundle--impact' : ''}`}
                role="button"
                tabIndex={0}
                aria-label={describeBundle(bundle)}
                aria-pressed={selected}
                data-testid="topo-link"
                data-key={bundle.key}
                data-state={bundle.state}
                data-members={bundle.count}
                data-observed={bundle.manual ? 'manual' : bundle.oneSide ? 'one_side' : 'both'}
                data-impact={inImpact ? 'affected' : undefined}
                onClick={(event) => {
                  event.stopPropagation();
                  onSelect({ kind: 'link', key: bundle.key });
                }}
                onPointerDown={(event) => {
                  event.stopPropagation();
                }}
                onKeyDown={(event) => {
                  if (event.key === 'Enter' || event.key === ' ') {
                    event.preventDefault();
                    onSelect({ kind: 'link', key: bundle.key });
                  }
                }}
              >
                <line className="topo-link__hit" x1={a.x} y1={a.y} x2={b.x} y2={b.y} />
                {inImpact ? (
                  <line
                    className="topo-link__impact"
                    x1={a.x}
                    y1={a.y}
                    x2={b.x}
                    y2={b.y}
                    strokeDasharray="2 5"
                    data-testid="topo-link-impact"
                  />
                ) : null}
                <line
                  className={look.className}
                  x1={a.x}
                  y1={a.y}
                  x2={b.x}
                  y2={b.y}
                  strokeWidth={look.width}
                  strokeDasharray={look.dash ?? undefined}
                />
                {mark === '' ? null : (
                  <g
                    className="topo-link__mark"
                    transform={`translate(${String(mx)} ${String(my)})`}
                    data-testid="topo-link-mark"
                  >
                    <rect x={-markWidth / 2} y={-9} width={markWidth} height={18} rx={9} />
                    <text textAnchor="middle" dominantBaseline="central">
                      {mark}
                    </text>
                  </g>
                )}
                {util === null ? null : (
                  <g
                    className="topo-link__util"
                    transform={`translate(${String(mx)} ${String(utilY)})`}
                    data-testid="topo-link-util"
                  >
                    <rect x={-utilWidth / 2} y={-8} width={utilWidth} height={16} rx={4} />
                    <text textAnchor="middle" dominantBaseline="central">
                      {util}
                    </text>
                  </g>
                )}
              </g>
            );
          })}
          <NoteLayer
            notes={annotations.notes}
            editing={active !== null}
            selected={selectedItems}
            bind={bindItem}
            idPrefix={testId}
          />
          {ordered.map(({ node, index, p }) => {
            const shape = nodeShape(node);
            const itemKey = nodeKey(node.id);
            const selected = node.id === selectedNode || selectedItems.has(itemKey);
            const impact = impactRole(highlight, node.id);
            const dimmed =
              highlight !== null
                ? impact === null
                : (neighbours !== null && !neighbours.has(node.id)) ||
                  (picking && node.kind === 'unmanaged');
            const glyph = nodeGlyph(node.state);
            const { name: nameId, state: stateId } = nodeIds(testId, index);
            const isFresh = fresh?.has(node.id) ?? false;
            const isPicked = pickedSet.has(node.id);
            return (
              <g
                key={node.id}
                className={`topo-node topo-node--${node.state}${selected ? ' topo-node--selected' : ''}${dimmed ? ' topo-node--dimmed' : ''}${node.stale ? ' topo-node--stale' : ''}${node.id === focusId ? ' topo-node--focus' : ''}${impact === null ? '' : ` topo-node--impact-${impact}`}${isPicked ? ' topo-node--picked' : ''}`}
                transform={`translate(${String(p.x)} ${String(p.y)})`}
                role="button"
                tabIndex={0}
                aria-labelledby={`${nameId} ${stateId}`}
                aria-pressed={selected}
                data-testid="topo-node"
                data-id={node.id}
                data-state={node.state}
                data-kind={node.kind}
                data-shape={shape.name}
                data-impact={impact ?? undefined}
                data-picked={isPicked ? 'true' : undefined}
                data-selected={selectedItems.has(itemKey) ? 'true' : undefined}
                onPointerDown={onItemDown(itemKey, node.id, null)}
                onPointerMove={onItemMove}
                onPointerUp={onItemUp}
                onPointerCancel={onItemCancel}
                onPointerEnter={() => {
                  setHovered(node.id);
                }}
                onPointerLeave={() => {
                  setHovered((h) => (h === node.id ? null : h));
                }}
                onKeyDown={onItemKey(itemKey, node.id, null)}
              >
                {impact === 'origin' ? (
                  <>
                    <circle
                      className="topo-node__impact topo-node__impact--origin"
                      r={NODE_R + 12}
                      data-testid="topo-node-impact"
                    />
                    <circle
                      className="topo-node__impact topo-node__impact--origin"
                      r={NODE_R + 7}
                    />
                  </>
                ) : impact === 'affected' ? (
                  <circle
                    className="topo-node__impact"
                    r={NODE_R + 9}
                    strokeDasharray="5 3"
                    data-testid="topo-node-impact"
                  />
                ) : null}
                {isPicked ? (
                  <circle
                    className="topo-node__pick"
                    r={NODE_R + 8}
                    strokeDasharray="3 3"
                    data-testid="topo-node-picked"
                  />
                ) : null}
                {(selected || node.id === focusId) && impact === null && !isPicked ? (
                  <circle className="topo-node__ring" r={NODE_R + 7} />
                ) : null}
                {shape.kind === 'circle' ? (
                  <circle className="topo-node__shape" r={NODE_R} />
                ) : (
                  <path className="topo-node__shape" d={shape.d} />
                )}
                {glyph === null ? null : (
                  <text className="topo-node__glyph" textAnchor="middle" dominantBaseline="central">
                    {glyph}
                  </text>
                )}
                {node.openAlerts > 0 ? (
                  <g
                    className="topo-node__alerts"
                    transform={`translate(${String(NODE_R)} ${String(-NODE_R)})`}
                    data-testid="topo-node-alerts"
                  >
                    <circle r={9} />
                    <text textAnchor="middle" dominantBaseline="central">
                      {node.openAlerts > 99 ? '99+' : String(node.openAlerts)}
                    </text>
                  </g>
                ) : null}
                {isFresh ? (
                  <text
                    className="topo-node__new"
                    x={-NODE_R - 4}
                    y={-NODE_R - 4}
                    data-testid="topo-node-new"
                  >
                    {t('topology:map.newDevice')}
                  </text>
                ) : null}
                <SafeSvgText
                  id={nameId}
                  className={`topo-node__label${showLabel(node) ? '' : ' topo-node__label--hidden'}`}
                  y={NODE_R + 16}
                  textAnchor="middle"
                  value={node.name}
                  maxChars={22}
                />
                <text id={stateId} className="topo-node__sr" display="none">
                  {describeNode(node)}
                  {impact === 'origin'
                    ? `, ${t('topology:topologyEditor.impact.originWord')}`
                    : impact === 'affected'
                      ? `, ${t('topology:topologyEditor.impact.affectedWord')}`
                      : ''}
                </text>
              </g>
            );
          })}
          <SubmapLayer
            submaps={annotations.submaps}
            states={submaps ?? EMPTY_STATES}
            mapNames={mapNames ?? EMPTY_NAMES}
            editing={active !== null}
            canOpen={onOpenSubmap !== undefined && !picking}
            selected={selectedItems}
            bind={bindItem}
            idPrefix={testId}
          />
        </g>
        {marquee === null ? null : (
          <rect
            className="topo-marquee"
            x={Math.min(marquee.x0, marquee.x1)}
            y={Math.min(marquee.y0, marquee.y1)}
            width={Math.abs(marquee.x1 - marquee.x0)}
            height={Math.abs(marquee.y1 - marquee.y0)}
            data-testid="topo-marquee"
          />
        )}
      </svg>
      {compact ? null : (
        <div
          className="topo-canvas__controls"
          role="toolbar"
          aria-label={t('topology:map.zoomControls')}
        >
          <button
            type="button"
            className="control-button"
            aria-label={t('topology:map.zoomIn')}
            onClick={() => {
              zoomBy(ZOOM_STEP);
            }}
            data-testid="topo-zoom-in"
          >
            +
          </button>
          <button
            type="button"
            className="control-button"
            aria-label={t('topology:map.zoomOut')}
            onClick={() => {
              zoomBy(1 / ZOOM_STEP);
            }}
            data-testid="topo-zoom-out"
          >
            −
          </button>
          <button type="button" className="control-button" onClick={fit} data-testid="topo-fit">
            {t('topology:map.fit')}
          </button>
        </div>
      )}
    </div>
  );
}
