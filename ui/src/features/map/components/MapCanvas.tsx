// SPDX-License-Identifier: Apache-2.0
//
// The drawing of the application map (docs/15 §9.15, §13.1): an SVG layer with the edges (stroke
// width = calls per minute, colour = error-rate band, dashed when the numbers come from traces,
// arrow at the callee) under absolutely positioned HTML node cards (collected names render through
// SafeText only, SEC-60). Pan by dragging the background, zoom with the buttons (or Ctrl/⌘ + wheel),
// fit to view. Nodes: Tab moves between them, Enter or Space opens the details, Shift + arrow keys
// move the focused node (the keyboard alternative to dragging, WCAG 2.5.7); dragging a node moves
// it and the page remembers the position. Edges are focusable too and show their numbers on hover,
// focus and selection.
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

import { formatDuration, formatPercent, formatRate } from '../../../utils/format';
import { MISSING_DASH } from '../../../utils/missing';
import type { AppMapEdge } from '../data/mapApi';
import type { ViewNode } from '../model/grouping';
import { bounds, type Point } from '../model/layout';
import {
  edgeGeometry,
  edgeStub,
  edgeWidth,
  errorBand,
  FAR_ZOOM,
  layoutNode,
  maxCallsPerMin,
  perSecond,
  type ErrorBand,
} from '../model/mapModel';

import { MapNodeCard } from './MapNodeCard';

/** What is selected on the map. */
export type MapSelection =
  { readonly kind: 'node'; readonly id: string } | { readonly kind: 'edge'; readonly key: string };

/** The key of an edge. */
export function edgeKey(edge: Pick<AppMapEdge, 'from' | 'to'>): string {
  return `${edge.from}>${edge.to}`;
}

export const ZOOM_MIN = 0.3;
export const ZOOM_MAX = 2;
/**
 * Smallest zoom "fit to view" chooses: a larger map is shown from its top left at this zoom and
 * panned, instead of shrinking it to unreadable text (below FAR_ZOOM the cards show their names
 * at 13px or more on screen, whatever the zoom: map.css `--map-k`).
 */
export const FIT_MIN = 0.4;
const ZOOM_STEP = 1.25;
/** Pixels a pointer moves before a press on a node is a drag, not a click. */
const DRAG_THRESHOLD = 4;
/** Pixels Shift + arrow moves a node. */
const KEY_STEP = 16;
/** Space above and below the fitted drawing (world px). */
const FIT_MARGIN = 32;
/** Space left and right of it: room for the arcs out of a column's side (mapModel edgeGeometry). */
const FIT_MARGIN_X = 48;

interface View {
  readonly x: number;
  readonly y: number;
  readonly k: number;
}

export interface MapCanvasProps {
  /** Drawn nodes: the answer's, or groups of an application's databases and hosts. */
  readonly nodes: readonly ViewNode[];
  readonly edges: readonly AppMapEdge[];
  /** Top-left corner of every node (layout merged with the viewer's moves). */
  readonly positions: ReadonlyMap<string, Point>;
  readonly centerId: string | null;
  readonly selection: MapSelection | null;
  readonly onSelect: (selection: MapSelection | null) => void;
  /** A node moved (drag or keys), in map coordinates. */
  readonly onMove: (id: string, point: Point) => void;
  /** A drag or key move ended: remember the positions. */
  readonly onMoveEnd: () => void;
  /** Changes when the map must fit the view again (new scope, reset layout). */
  readonly fitKey: string;
  /**
   * Band of every node of a wrapped map (layout.ts): an edge between two bands is drawn as two
   * short stubs instead of a long curve across the drawing.
   */
  readonly bandOf?: ReadonlyMap<string, number>;
  /** The size of the drawing area, reported when it changes (the layout fits its aspect). */
  readonly onViewport?: (width: number, height: number) => void;
}

/** The classes of an edge: its error band, dashed for traces, selected, dimmed, highlighted. */
function edgeClass(
  band: ErrorBand,
  trace: boolean,
  selected: boolean,
  dimmed: boolean,
  highlighted = false,
): string {
  const classes = ['map-edge', BAND_CLASS[band]];
  if (highlighted) {
    classes.push('map-edge--highlight');
  }
  if (trace) {
    classes.push('map-edge--trace');
  }
  if (selected) {
    classes.push('map-edge--selected');
  }
  if (dimmed) {
    classes.push('map-edge--dimmed');
  }
  return classes.join(' ');
}

/** Pointer capture where the browser has it (jsdom has not). */
function capture(element: Element, pointerId: number): void {
  const target = element as Partial<Pick<Element, 'setPointerCapture'>>;
  target.setPointerCapture?.call(element, pointerId);
}

function clamp(n: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, n));
}

const BANDS: readonly ErrorBand[] = ['ok', 'warn', 'critical'];

const BAND_CLASS: Record<ErrorBand, string> = {
  ok: 'map-edge--ok',
  warn: 'map-edge--warn',
  critical: 'map-edge--critical',
};

export function MapCanvas({
  nodes,
  edges,
  positions,
  centerId,
  selection,
  onSelect,
  onMove,
  onMoveEnd,
  fitKey,
  bandOf,
  onViewport,
}: MapCanvasProps) {
  const { t, i18n } = useTranslation(['map', 'common']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const viewport = useRef<HTMLDivElement>(null);
  const [view, setView] = useState<View>({ x: 0, y: 0, k: 1 });
  const [hovered, setHovered] = useState<string | null>(null);
  // The node under the pointer: its edges are highlighted (nothing else is dimmed).
  const [hoveredNode, setHoveredNode] = useState<string | null>(null);
  const [focusedEdge, setFocusedEdge] = useState<string | null>(null);
  const pan = useRef<{ x: number; y: number; vx: number; vy: number; id: number } | null>(null);
  const drag = useRef<{
    id: string;
    pointer: number;
    startX: number;
    startY: number;
    origin: Point;
    moved: boolean;
  } | null>(null);

  const boxes = useMemo(() => {
    const out = new Map<string, { x: number; y: number; width: number; height: number }>();
    for (const n of nodes) {
      const p = positions.get(n.id);
      const size = layoutNode(n);
      if (p !== undefined) {
        out.set(n.id, { x: p.x, y: p.y, width: size.width, height: size.height });
      }
    }
    return out;
  }, [nodes, positions]);

  const world = useMemo(() => {
    const box = bounds(nodes.map(layoutNode), positions);
    return box === null
      ? { width: 0, height: 0 }
      : { width: Math.max(0, box.maxX) + FIT_MARGIN * 4, height: Math.max(0, box.maxY) + 120 };
  }, [nodes, positions]);

  // The latest nodes and positions for fit(), which must not change identity on every refresh.
  const latest = useRef({ nodes, positions });
  useEffect(() => {
    latest.current = { nodes, positions };
  });
  const fit = useCallback((): void => {
    const element = viewport.current;
    const current = latest.current;
    const box = bounds(current.nodes.map(layoutNode), current.positions);
    if (element === null || box === null) {
      return;
    }
    const width = element.clientWidth || 960;
    const height = element.clientHeight || 520;
    const contentW = box.maxX - box.minX + FIT_MARGIN_X * 2;
    const contentH = box.maxY - box.minY + FIT_MARGIN * 2;
    const k = clamp(Math.min(width / contentW, height / contentH, 1), FIT_MIN, ZOOM_MAX);
    const drawnW = (box.maxX - box.minX) * k;
    const drawnH = (box.maxY - box.minY) * k;
    // Centred when it fits; otherwise from the top left with the margin, the rest by panning.
    setView({
      k,
      x:
        drawnW + FIT_MARGIN_X * 2 <= width
          ? (width - drawnW) / 2 - box.minX * k
          : FIT_MARGIN_X - box.minX * k,
      y:
        drawnH + FIT_MARGIN * 2 <= height
          ? (height - drawnH) / 2 - box.minY * k
          : FIT_MARGIN - box.minY * k,
    });
  }, []);

  // Fit when the map changes scope or the layout is reset; not on every refresh of the numbers.
  useEffect(() => {
    fit();
  }, [fitKey, fit]);

  // The drawing area's size, for the layout's aspect (bands, round 4).
  const reportViewport = useRef(onViewport);
  useEffect(() => {
    reportViewport.current = onViewport;
  });
  useEffect(() => {
    const element = viewport.current;
    if (element === null || typeof ResizeObserver !== 'function') {
      return undefined;
    }
    const observer = new ResizeObserver(() => {
      if (element.clientWidth > 0 && element.clientHeight > 0) {
        reportViewport.current?.(element.clientWidth, element.clientHeight);
      }
    });
    observer.observe(element);
    return () => {
      observer.disconnect();
    };
  }, []);

  /** An edge between two bands of a wrapped map: drawn as stubs. */
  const crossesBands = (edge: AppMapEdge): boolean => {
    const a = bandOf?.get(edge.from);
    const b = bandOf?.get(edge.to);
    return a !== undefined && b !== undefined && a !== b;
  };

  const zoomBy = (factor: number, origin?: { x: number; y: number }): void => {
    const element = viewport.current;
    const cx = origin?.x ?? (element?.clientWidth ?? 960) / 2;
    const cy = origin?.y ?? (element?.clientHeight ?? 520) / 2;
    setView((v) => {
      const k = clamp(v.k * factor, ZOOM_MIN, ZOOM_MAX);
      const ratio = k / v.k;
      return { k, x: cx - (cx - v.x) * ratio, y: cy - (cy - v.y) * ratio };
    });
  };

  // Ctrl/⌘ + wheel zooms (a plain wheel keeps scrolling the page).
  useEffect(() => {
    const element = viewport.current;
    if (element === null) {
      return undefined;
    }
    const onWheel = (event: WheelEvent): void => {
      if (!event.ctrlKey && !event.metaKey) {
        return;
      }
      event.preventDefault();
      const rect = element.getBoundingClientRect();
      zoomBy(event.deltaY < 0 ? ZOOM_STEP : 1 / ZOOM_STEP, {
        x: event.clientX - rect.left,
        y: event.clientY - rect.top,
      });
    };
    element.addEventListener('wheel', onWheel, { passive: false });
    return () => {
      element.removeEventListener('wheel', onWheel);
    };
  }, []);

  const onBackgroundDown = (event: PointerEvent<HTMLDivElement>): void => {
    const target = event.target as Element;
    if (target.closest('.map-node, .map-edge, .map-canvas__controls') !== null) {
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
    const p = pan.current;
    if (p === null || p.id !== event.pointerId) {
      return;
    }
    setView((v) => ({ ...v, x: p.vx + event.clientX - p.x, y: p.vy + event.clientY - p.y }));
  };
  const onBackgroundUp = (event: PointerEvent<HTMLDivElement>): void => {
    const p = pan.current;
    if (p === null || p.id !== event.pointerId) {
      return;
    }
    const still = Math.abs(event.clientX - p.x) + Math.abs(event.clientY - p.y) < DRAG_THRESHOLD;
    pan.current = null;
    if (still) {
      onSelect(null);
    }
  };

  const onNodeDown = (id: string) => (event: PointerEvent<HTMLDivElement>) => {
    if (event.button !== 0) {
      return;
    }
    const origin = positions.get(id);
    if (origin === undefined) {
      return;
    }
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
  const onNodeMove = (event: PointerEvent<HTMLDivElement>): void => {
    const d = drag.current;
    if (d === null || d.pointer !== event.pointerId) {
      return;
    }
    const dx = event.clientX - d.startX;
    const dy = event.clientY - d.startY;
    if (!d.moved && Math.abs(dx) + Math.abs(dy) < DRAG_THRESHOLD) {
      return;
    }
    d.moved = true;
    onMove(d.id, { x: d.origin.x + dx / view.k, y: d.origin.y + dy / view.k });
  };
  const onNodeUp = (event: PointerEvent<HTMLDivElement>): void => {
    const d = drag.current;
    if (d === null || d.pointer !== event.pointerId) {
      return;
    }
    drag.current = null;
    if (d.moved) {
      onMoveEnd();
    } else {
      onSelect({ kind: 'node', id: d.id });
    }
  };
  const onNodeKey = (id: string) => (event: KeyboardEvent<HTMLDivElement>) => {
    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault();
      onSelect({ kind: 'node', id });
      return;
    }
    if (!event.shiftKey) {
      return;
    }
    const delta: Record<string, Point> = {
      ArrowLeft: { x: -KEY_STEP, y: 0 },
      ArrowRight: { x: KEY_STEP, y: 0 },
      ArrowUp: { x: 0, y: -KEY_STEP },
      ArrowDown: { x: 0, y: KEY_STEP },
    };
    const step = delta[event.key];
    const p = positions.get(id);
    if (step === undefined || p === undefined) {
      return;
    }
    event.preventDefault();
    onMove(id, { x: p.x + step.x, y: p.y + step.y });
    onMoveEnd();
  };

  const selectedNode = selection?.kind === 'node' ? selection.id : null;
  const selectedEdge = selection?.kind === 'edge' ? selection.key : null;
  const adjacent = useMemo(() => {
    if (selectedNode === null) {
      return null;
    }
    const out = new Set<string>([selectedNode]);
    for (const e of edges) {
      if (e.from === selectedNode) {
        out.add(e.to);
      }
      if (e.to === selectedNode) {
        out.add(e.from);
      }
    }
    return out;
  }, [edges, selectedNode]);

  const busiest = maxCallsPerMin(edges);
  const labelIds = useMemo(() => {
    const out = new Map<string, string>();
    nodes.forEach((n, i) => out.set(n.id, `map-node-label-${String(i)}`));
    return out;
  }, [nodes]);
  // Tab order follows the picture: left to right, then top to bottom.
  const ordered = useMemo(
    () =>
      [...nodes].sort((a, b) => {
        const pa = positions.get(a.id);
        const pb = positions.get(b.id);
        return (pa?.x ?? 0) - (pb?.x ?? 0) || (pa?.y ?? 0) - (pb?.y ?? 0);
      }),
    [nodes, positions],
  );
  const shownLabel = focusedEdge ?? hovered ?? selectedEdge;
  const far = view.k < FAR_ZOOM;
  const nameOf = useMemo(() => {
    const out = new Map<string, ViewNode>();
    for (const n of nodes) {
      out.set(n.id, n);
    }
    return out;
  }, [nodes]);

  return (
    <div
      ref={viewport}
      className="map-canvas"
      role="group"
      aria-label={t('map:controls.canvas')}
      data-testid="map-canvas"
      onPointerDown={onBackgroundDown}
      onPointerMove={onBackgroundMove}
      onPointerUp={onBackgroundUp}
      onPointerCancel={() => {
        pan.current = null;
      }}
    >
      <div
        className={`map-canvas__world${far ? ' map-canvas__world--far' : ''}`}
        // React sets style through the CSSOM, which CSP style-src allows (docs/16 §9.9).
        style={{
          transform: `translate(${String(view.x)}px, ${String(view.y)}px) scale(${String(view.k)})`,
          // The zoom for the far-zoom text sizes (names stay at least 13px on screen).
          ['--map-k' as string]: String(view.k),
        }}
        data-zoom={view.k.toFixed(2)}
        data-far={far || undefined}
      >
        {/* Nodes first: Tab reaches them before the edges; z-index keeps them above. */}
        {ordered.map((node) => {
          const box = boxes.get(node.id);
          if (box === undefined) {
            return null;
          }
          return (
            <MapNodeCard
              key={node.id}
              node={node}
              owner={node.type === 'group' ? (nameOf.get(node.owner) ?? null) : null}
              box={box}
              labelId={labelIds.get(node.id) ?? ''}
              center={node.id === centerId}
              selected={node.id === selectedNode}
              dimmed={adjacent !== null && !adjacent.has(node.id)}
              hovered={node.id === hoveredNode}
              onHover={(on) => {
                setHoveredNode((current) => (on ? node.id : current === node.id ? null : current));
              }}
              onPointerDown={onNodeDown(node.id)}
              onPointerMove={onNodeMove}
              onPointerUp={onNodeUp}
              onKeyDown={onNodeKey(node.id)}
            />
          );
        })}
        <svg
          className="map-canvas__edges"
          width={world.width}
          height={world.height}
          aria-hidden={edges.length === 0 || undefined}
        >
          <defs>
            {BANDS.map((band) => (
              <marker
                key={band}
                id={`map-arrow-${band}`}
                className={`map-arrow ${BAND_CLASS[band]}`}
                viewBox="0 0 10 10"
                refX="9"
                refY="5"
                markerWidth="7"
                markerHeight="7"
                markerUnits="userSpaceOnUse"
                orient="auto-start-reverse"
              >
                <path d="M 0 0 L 10 5 L 0 10 z" />
              </marker>
            ))}
          </defs>
          {edges.map((edge) => {
            const from = boxes.get(edge.from);
            const to = boxes.get(edge.to);
            if (from === undefined || to === undefined) {
              return null;
            }
            const key = edgeKey(edge);
            const band = errorBand(edge.error_rate);
            const stub = crossesBands(edge) ? edgeStub(from, to) : null;
            const geometry = stub ?? edgeGeometry(from, to, edge.from === edge.to);
            const dimmed = adjacent !== null && !(adjacent.has(edge.from) && adjacent.has(edge.to));
            const highlighted =
              hoveredNode !== null && (edge.from === hoveredNode || edge.to === hoveredNode);
            const classes = edgeClass(
              band,
              edge.basis === 'trace',
              selectedEdge === key,
              dimmed,
              highlighted,
            );
            const rate =
              edge.calls_per_min === null
                ? MISSING_DASH
                : formatRate(perSecond(edge.calls_per_min) ?? 0, locale);
            const errors =
              edge.error_rate === null ? MISSING_DASH : formatPercent(edge.error_rate, locale);
            return (
              <g
                key={key}
                className={classes}
                role="button"
                tabIndex={0}
                aria-pressed={selectedEdge === key}
                aria-label={t('map:edge.aria', { rate, errors })}
                aria-describedby={`${labelIds.get(edge.from) ?? ''} ${labelIds.get(edge.to) ?? ''}`}
                data-testid="map-edge"
                data-edge={key}
                data-band={band}
                data-basis={edge.basis}
                onPointerDown={(event) => {
                  event.stopPropagation();
                }}
                onClick={() => {
                  onSelect({ kind: 'edge', key });
                }}
                onKeyDown={(event) => {
                  if (event.key === 'Enter' || event.key === ' ') {
                    event.preventDefault();
                    onSelect({ kind: 'edge', key });
                  }
                }}
                onPointerEnter={() => {
                  setHovered(key);
                }}
                onPointerLeave={() => {
                  setHovered((h) => (h === key ? null : h));
                }}
                onFocus={() => {
                  setFocusedEdge(key);
                }}
                onBlur={() => {
                  setFocusedEdge((f) => (f === key ? null : f));
                }}
              >
                <path className="map-edge__hit" d={geometry.d} />
                <path
                  className="map-edge__line"
                  d={geometry.d}
                  strokeWidth={edgeWidth(edge.calls_per_min, busiest)}
                  markerEnd={`url(#map-arrow-${band})`}
                />
                {stub === null ? null : (
                  // "Continues in another band": the direction of the callee's band.
                  <text
                    className="map-edge__more"
                    x={stub.more.x}
                    y={stub.more.y}
                    dominantBaseline="central"
                    data-testid="map-edge-stub"
                  >
                    {(bandOf?.get(edge.to) ?? 0) > (bandOf?.get(edge.from) ?? 0) ? '↓' : '↑'}
                  </text>
                )}
              </g>
            );
          })}
        </svg>
        {edges.map((edge) => {
          const key = edgeKey(edge);
          if (key !== shownLabel) {
            return null;
          }
          const from = boxes.get(edge.from);
          const to = boxes.get(edge.to);
          if (from === undefined || to === undefined) {
            return null;
          }
          const geometry = crossesBands(edge)
            ? edgeStub(from, to)
            : edgeGeometry(from, to, edge.from === edge.to);
          return (
            <div
              key={`label-${key}`}
              className="map-edge-label"
              style={{ left: geometry.label.x, top: geometry.label.y }}
              data-testid="map-edge-label"
              aria-hidden="true"
            >
              <span>
                {edge.calls_per_min === null
                  ? MISSING_DASH
                  : formatRate(perSecond(edge.calls_per_min) ?? 0, locale)}
              </span>
              <span>
                {t('map:metric.p95')}{' '}
                {edge.p95_ms === null ? MISSING_DASH : formatDuration(edge.p95_ms, locale)}
              </span>
              <span
                className={`map-edge-label__errors map-edge-label__errors--${errorBand(edge.error_rate)}`}
              >
                {t('map:metric.errorRate')}{' '}
                {edge.error_rate === null ? MISSING_DASH : formatPercent(edge.error_rate, locale)}
              </span>
            </div>
          );
        })}
      </div>
      <div className="map-canvas__controls" role="group" aria-label={t('map:controls.zoomGroup')}>
        <button
          type="button"
          className="map-canvas__control"
          aria-label={t('map:controls.zoomIn')}
          title={t('map:controls.zoomIn')}
          data-testid="map-zoom-in"
          onClick={() => {
            zoomBy(ZOOM_STEP);
          }}
        >
          <svg viewBox="0 0 16 16" width="16" height="16" aria-hidden="true">
            <path d="M8 3v10M3 8h10" />
          </svg>
        </button>
        <button
          type="button"
          className="map-canvas__control"
          aria-label={t('map:controls.zoomOut')}
          title={t('map:controls.zoomOut')}
          data-testid="map-zoom-out"
          onClick={() => {
            zoomBy(1 / ZOOM_STEP);
          }}
        >
          <svg viewBox="0 0 16 16" width="16" height="16" aria-hidden="true">
            <path d="M3 8h10" />
          </svg>
        </button>
        <button
          type="button"
          className="map-canvas__control"
          aria-label={t('map:controls.fit')}
          title={t('map:controls.fit')}
          data-testid="map-fit"
          onClick={fit}
        >
          <svg viewBox="0 0 16 16" width="16" height="16" aria-hidden="true">
            <path d="M2 6V2h4M10 2h4v4M14 10v4h-4M6 14H2v-4" />
          </svg>
        </button>
      </div>
    </div>
  );
}
