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

import { SafeSvgText } from '../../components/SafeSvgText';

import {
  linkLook,
  nodeGlyph,
  nodeHasProblem,
  type LinkBundle,
  type TopoDependency,
  type TopoNode,
} from './model/graph';
import {
  boundsOf,
  fitView,
  focusView,
  GRID,
  snapToGrid,
  type LayoutBlock,
  type Point,
} from './model/layout';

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
  readonly 'data-testid'?: string;
}

/** Pointer capture where the browser has it (jsdom has not). */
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
  'data-testid': testId = 'topo-canvas',
}: TopologyCanvasProps) {
  const { t } = useTranslation(['common', 'topology']);
  const viewport = useRef<HTMLDivElement>(null);
  const [view, setView] = useState<View>({ x: 0, y: 0, k: 1 });
  const [hovered, setHovered] = useState<string | null>(null);
  const pan = useRef<{ x: number; y: number; vx: number; vy: number; id: number } | null>(null);
  const drag = useRef<{
    id: string;
    pointer: number;
    startX: number;
    startY: number;
    origin: Point;
    moved: boolean;
  } | null>(null);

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

  const onBackgroundDown = (event: PointerEvent<HTMLDivElement>): void => {
    const target = event.target as Element;
    if (target.closest('.topo-node, .topo-bundle, .topo-canvas__controls') !== null) return;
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
    const p = pan.current;
    if (p === null || p.id !== event.pointerId) return;
    setView((v) => ({ ...v, x: p.vx + event.clientX - p.x, y: p.vy + event.clientY - p.y }));
  };
  const onBackgroundUp = (event: PointerEvent<HTMLDivElement>): void => {
    const p = pan.current;
    if (p === null || p.id !== event.pointerId) return;
    pan.current = null;
    if (Math.abs(event.clientX - p.x) + Math.abs(event.clientY - p.y) < DRAG_THRESHOLD) {
      onSelect(null);
    }
  };

  const onNodeDown = (id: string) => (event: PointerEvent<SVGGElement>) => {
    if (event.button !== 0) return;
    const origin = positions.get(id);
    if (origin === undefined) return;
    drag.current = {
      id,
      pointer: event.pointerId,
      startX: event.clientX,
      startY: event.clientY,
      origin,
      moved: false,
    };
    capture(event.currentTarget, event.pointerId);
    event.stopPropagation();
  };
  const onNodeMove = (event: PointerEvent<SVGGElement>): void => {
    const d = drag.current;
    if (d === null || d.pointer !== event.pointerId || !editable) return;
    const dx = event.clientX - d.startX;
    const dy = event.clientY - d.startY;
    if (!d.moved && Math.abs(dx) + Math.abs(dy) < DRAG_THRESHOLD) return;
    d.moved = true;
    onMove?.(d.id, { x: d.origin.x + dx / view.k, y: d.origin.y + dy / view.k });
  };
  const onNodeUp = (event: PointerEvent<SVGGElement>): void => {
    const d = drag.current;
    if (d === null || d.pointer !== event.pointerId) return;
    drag.current = null;
    if (d.moved) {
      const at = positions.get(d.id);
      if (at !== undefined) onMove?.(d.id, snapToGrid(at));
    } else {
      onSelect({ kind: 'node', id: d.id });
    }
  };
  const onNodeKey = (id: string) => (event: KeyboardEvent<SVGGElement>) => {
    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault();
      onSelect({ kind: 'node', id });
      return;
    }
    if (!editable || !event.shiftKey) return;
    const delta: Readonly<Record<string, Point>> = {
      ArrowLeft: { x: -GRID, y: 0 },
      ArrowRight: { x: GRID, y: 0 },
      ArrowUp: { x: 0, y: -GRID },
      ArrowDown: { x: 0, y: GRID },
    };
    const step = delta[event.key];
    const p = positions.get(id);
    if (step === undefined || p === undefined) return;
    event.preventDefault();
    onMove?.(id, snapToGrid({ x: p.x + step.x, y: p.y + step.y }));
  };

  const selectedNode = selection?.kind === 'node' ? selection.id : null;
  const selectedBundle = selection?.kind === 'link' ? selection.key : null;
  const neighbours = useMemo(() => {
    if (selectedNode === null) return null;
    const out = new Set<string>([selectedNode]);
    for (const b of bundles) {
      if (b.a === selectedNode) out.add(b.b);
      if (b.b === selectedNode) out.add(b.a);
    }
    return out;
  }, [bundles, selectedNode]);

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
      className={`topo-canvas${compact ? ' topo-canvas--compact' : ''}${editable ? ' topo-canvas--editing' : ''}`}
      role="group"
      aria-label={label}
      data-testid={testId}
      onPointerDown={onBackgroundDown}
      onPointerMove={onBackgroundMove}
      onPointerUp={onBackgroundUp}
      onPointerCancel={() => {
        pan.current = null;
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
          {editable ? (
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
            const dimmed =
              neighbours !== null && !(neighbours.has(bundle.a) && neighbours.has(bundle.b));
            const extra = bundle.count > 1;
            const mark = `${look.glyph ?? ''}${extra ? `×${String(bundle.count)}` : ''}`;
            const markWidth = 10 + 8 * Array.from(mark).length;
            return (
              <g
                key={bundle.key}
                className={`topo-bundle${selected ? ' topo-bundle--selected' : ''}${dimmed ? ' topo-bundle--dimmed' : ''}${bundle.oneSide ? ' topo-bundle--one-side' : ''}`}
                role="button"
                tabIndex={0}
                aria-label={describeBundle(bundle)}
                aria-pressed={selected}
                data-testid="topo-link"
                data-key={bundle.key}
                data-state={bundle.state}
                data-members={bundle.count}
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
              </g>
            );
          })}
          {ordered.map(({ node, index, p }) => {
            const shape = nodeShape(node);
            const selected = node.id === selectedNode;
            const dimmed = neighbours !== null && !neighbours.has(node.id);
            const glyph = nodeGlyph(node.state);
            const { name: nameId, state: stateId } = nodeIds(testId, index);
            const isFresh = fresh?.has(node.id) ?? false;
            return (
              <g
                key={node.id}
                className={`topo-node topo-node--${node.state}${selected ? ' topo-node--selected' : ''}${dimmed ? ' topo-node--dimmed' : ''}${node.stale ? ' topo-node--stale' : ''}${node.id === focusId ? ' topo-node--focus' : ''}`}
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
                onPointerDown={onNodeDown(node.id)}
                onPointerMove={onNodeMove}
                onPointerUp={onNodeUp}
                onPointerEnter={() => {
                  setHovered(node.id);
                }}
                onPointerLeave={() => {
                  setHovered((h) => (h === node.id ? null : h));
                }}
                onKeyDown={onNodeKey(node.id)}
              >
                {selected || node.id === focusId ? (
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
                </text>
              </g>
            );
          })}
        </g>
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
