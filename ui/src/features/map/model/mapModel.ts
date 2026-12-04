// SPDX-License-Identifier: Apache-2.0
//
// View model of the application map (docs/15 §9.15, §13.1): node sizes per type, edge thickness by
// call volume, edge colour by error-rate band, the edge curves between node boxes and the carried
// links of the side panel. Pure functions (layout.ts places the nodes).
import { carriedQuery, type CommonState } from '../../../state/urlState';
import type { AppMapEdge } from '../data/mapApi';

import type { ViewNode } from './grouping';
import type { LayoutNode, Point } from './layout';

/**
 * Box of an application card, a database or host node and a group of one application's databases
 * and hosts. The application card is tall enough for its status row, name and environment, and the
 * TPS · p95 · errors row with space under it (8px padding, ADR-0010 C-271); a database or host node
 * is as wide as an application card so that its name and the "Not instrumented" tag fit.
 */
export const NODE_SIZE = {
  app: { width: 208, height: 104 },
  db: { width: 208, height: 56 },
  external: { width: 208, height: 56 },
  group: { width: 208, height: 56 },
  // Every application the user may not see (ADR-0010 C-276): one small card.
  restricted: { width: 208, height: 56 },
} as const;

/**
 * Below this zoom the cards show their names large and leave the numbers out (semantic zoom). At
 * this zoom a 14px card name is 12px on screen, the smallest a name may be at fit zoom (round 3).
 */
export const FAR_ZOOM = 0.86;

export function layoutNode(node: ViewNode): LayoutNode {
  const size = NODE_SIZE[node.type];
  // Databases, hosts and groups are leaves: they stack closer in a column (round 4), so a long
  // list of an application's dependencies still fits at a zoom that shows the numbers.
  return { id: node.id, width: size.width, height: size.height, compact: node.type !== 'app' };
}

/**
 * Error-rate bands of the edge colour (signal colours only, docs/15 §13.1): below 1 % neutral,
 * from 1 % warning, from 5 % critical; no rate (no calls) neutral.
 */
export type ErrorBand = 'ok' | 'warn' | 'critical';

export const ERROR_BAND_WARN = 0.01;
export const ERROR_BAND_CRITICAL = 0.05;

export function errorBand(rate: number | null | undefined): ErrorBand {
  if (rate === null || rate === undefined || !Number.isFinite(rate)) {
    return 'ok';
  }
  if (rate >= ERROR_BAND_CRITICAL) {
    return 'critical';
  }
  return rate >= ERROR_BAND_WARN ? 'warn' : 'ok';
}

/** Thinnest and thickest edge stroke (px). */
export const EDGE_MIN_WIDTH = 1.5;
export const EDGE_MAX_WIDTH = 7;

/**
 * Stroke width of an edge: square root of its calls per minute over the busiest edge's, so a
 * hundred times the volume is ten times the extra width; edges without a rate are the thinnest.
 */
export function edgeWidth(callsPerMin: number | null, maxCallsPerMin: number): number {
  if (callsPerMin === null || callsPerMin <= 0 || maxCallsPerMin <= 0) {
    return EDGE_MIN_WIDTH;
  }
  const share = Math.min(1, Math.sqrt(callsPerMin / maxCallsPerMin));
  return Math.round((EDGE_MIN_WIDTH + (EDGE_MAX_WIDTH - EDGE_MIN_WIDTH) * share) * 10) / 10;
}

export interface Box {
  readonly x: number;
  readonly y: number;
  readonly width: number;
  readonly height: number;
}

export interface EdgeGeometry {
  /** SVG path data. */
  readonly d: string;
  /** Where the hover label sits. */
  readonly label: Point;
}

/** A coordinate of the path data, 0.1 px. */
function round(n: number): string {
  return String(Math.round(n * 10) / 10);
}

/** Largest vertical gap between two boxes of one column that a straight connector spans. */
const STACKED_GAP = 48;

/**
 * The curve of an edge between two node boxes: from the caller's right side to the callee's left
 * side when the callee is to the right; a straight line between two boxes stacked in one column
 * (a group under its application, a neighbour in the column); an arc out of the left side of a
 * column for a call to a farther node of the same column; otherwise (a call back to the left) a
 * shallow arc below both boxes; a call to itself a loop over the top right corner. The arcs stay
 * close to the boxes (round 4: long calls back no longer swing far below the drawing).
 */
export function edgeGeometry(from: Box, to: Box, self: boolean): EdgeGeometry {
  if (self) {
    const x = from.x + from.width - 24;
    const y = from.y;
    return {
      d: `M ${round(x)} ${round(y)} C ${round(x)} ${round(y - 36)} ${round(x + 40)} ${round(y - 36)} ${round(x + 24)} ${round(y + 12)}`,
      label: { x: x + 18, y: y - 30 },
    };
  }
  const sx = from.x + from.width;
  const sy = from.y + from.height / 2;
  const tx = to.x;
  const ty = to.y + to.height / 2;
  if (tx > sx + 8) {
    const dx = Math.max(32, (tx - sx) / 2);
    return {
      d: `M ${round(sx)} ${round(sy)} C ${round(sx + dx)} ${round(sy)} ${round(tx - dx)} ${round(ty)} ${round(tx)} ${round(ty)}`,
      label: { x: (sx + tx) / 2, y: (sy + ty) / 2 },
    };
  }
  const overlapLeft = Math.max(from.x, to.x);
  const overlapRight = Math.min(from.x + from.width, to.x + to.width);
  if (overlapRight > overlapLeft) {
    // One column: straight between neighbours, an arc out of the left side otherwise.
    const x = (overlapLeft + overlapRight) / 2;
    if (to.y >= from.y + from.height && to.y - (from.y + from.height) <= STACKED_GAP) {
      const y1 = from.y + from.height;
      return {
        d: `M ${round(x)} ${round(y1)} L ${round(x)} ${round(to.y)}`,
        label: { x: x + 12, y: (y1 + to.y) / 2 },
      };
    }
    if (from.y >= to.y + to.height && from.y - (to.y + to.height) <= STACKED_GAP) {
      const y2 = to.y + to.height;
      return {
        d: `M ${round(x)} ${round(from.y)} L ${round(x)} ${round(y2)}`,
        label: { x: x + 12, y: (from.y + y2) / 2 },
      };
    }
    const fy = from.y + from.height / 2;
    const ty = to.y + to.height / 2;
    // Within the side margin of the fitted canvas (MapCanvas FIT_MARGIN_X), so a first column
    // keeps its arcs in view.
    const bulge = Math.min(40, 24 + Math.abs(fy - ty) / 8);
    return {
      d: `M ${round(from.x)} ${round(fy)} C ${round(from.x - bulge)} ${round(fy)} ${round(to.x - bulge)} ${round(ty)} ${round(to.x)} ${round(ty)}`,
      label: { x: Math.min(from.x, to.x) - bulge * 0.75, y: (fy + ty) / 2 },
    };
  }
  // Back to the left: leave from the bottom of the caller, enter the bottom of the callee.
  const ax = from.x + from.width / 2;
  const ay = from.y + from.height;
  const bx = to.x + to.width / 2;
  const by = to.y + to.height;
  const low = Math.max(ay, by) + 32 + Math.min(48, Math.abs(ax - bx) / 8);
  return {
    d: `M ${round(ax)} ${round(ay)} C ${round(ax)} ${round(low)} ${round(bx)} ${round(low)} ${round(bx)} ${round(by)}`,
    label: { x: (ax + bx) / 2, y: low - 12 },
  };
}

/** Length of the stubs of an edge between two bands. */
export const STUB_LENGTH = 28;

/** The stubs of an edge between two bands, and where the "continues" glyph sits. */
export interface StubGeometry extends EdgeGeometry {
  /** Next to the end of the caller's stub. */
  readonly more: Point;
}

/**
 * An edge between two bands of a wrapped map (round 4): instead of a long curve across the
 * drawing, a short stub out of the caller's right side and a short stub into the callee's left
 * side (the arrow), so the picture stays readable; the numbers stay on hover, focus and selection.
 */
export function edgeStub(from: Box, to: Box): StubGeometry {
  const sx = from.x + from.width;
  const sy = from.y + from.height / 2;
  const tx = to.x;
  const ty = to.y + to.height / 2;
  return {
    d: `M ${round(sx)} ${round(sy)} L ${round(sx + STUB_LENGTH)} ${round(sy)} M ${round(tx - STUB_LENGTH)} ${round(ty)} L ${round(tx)} ${round(ty)}`,
    label: { x: sx + STUB_LENGTH / 2, y: sy - 24 },
    more: { x: sx + STUB_LENGTH + 4, y: sy },
  };
}

/**
 * Calls per second of a per-minute rate: the map shows every rate per second, like the
 * applications' TPS (round 3, one unit on one screen).
 */
export function perSecond(callsPerMin: number | null): number | null {
  return callsPerMin === null || !Number.isFinite(callsPerMin) ? null : callsPerMin / 60;
}

/** The busiest edge's calls per minute (0 without one). */
export function maxCallsPerMin(edges: readonly AppMapEdge[]): number {
  return edges.reduce((m, e) => Math.max(m, e.calls_per_min ?? 0), 0);
}

/** The application id of an `app:<id>` node id, or null. */
export function appIdOf(nodeId: string): number | null {
  const match = /^app:(\d{1,10})$/.exec(nodeId);
  return match === null ? null : Number(match[1]);
}

function withQuery(path: string, current: Partial<CommonState>): string {
  const query = carriedQuery(current);
  return query === '' ? path : `${path}?${query}`;
}

/** Links of an application (the range, kind, environment and live carried, docs/15 §5). */
export function appLinks(appId: number, current: Partial<CommonState>) {
  const base = `/apps/${String(appId)}`;
  return {
    dashboard: withQuery(`${base}/dashboard`, current),
    services: withQuery(`${base}/stats/services`, current),
    sql: withQuery(`${base}/stats/sql`, current),
    external: withQuery(`${base}/stats/external`, current),
    map: withQuery(`${base}/map`, current),
  };
}

/** The outgoing call detail of one host for a calling application. */
export function externalHostHref(
  appId: number,
  hostId: string,
  current: Partial<CommonState>,
): string {
  return withQuery(`/apps/${String(appId)}/stats/external/${encodeURIComponent(hostId)}`, current);
}
