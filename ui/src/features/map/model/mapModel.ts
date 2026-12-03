// SPDX-License-Identifier: Apache-2.0
//
// View model of the application map (docs/15 §9.15, §13.1): node sizes per type, edge thickness by
// call volume, edge colour by error-rate band, the edge curves between node boxes and the carried
// links of the side panel. Pure functions (layout.ts places the nodes).
import { carriedQuery, type CommonState } from '../../../state/urlState';
import type { AppMapEdge, AppMapNode } from '../data/mapApi';

import type { LayoutNode, Point } from './layout';

/** Box of an application card and of a database or host node. */
export const NODE_SIZE = {
  app: { width: 208, height: 92 },
  db: { width: 176, height: 56 },
  external: { width: 176, height: 56 },
} as const;

export function layoutNode(node: AppMapNode): LayoutNode {
  const size = NODE_SIZE[node.type];
  return { id: node.id, width: size.width, height: size.height };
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

/**
 * The curve of an edge between two node boxes: from the caller's right side to the callee's left
 * side when the callee is to the right; otherwise (a call back to the left or within a column) an
 * arc below both boxes; a call to itself a loop over the top right corner.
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
  // Back or sideways: leave from the bottom of the caller, enter the bottom of the callee.
  const ax = from.x + from.width / 2;
  const ay = from.y + from.height;
  const bx = to.x + to.width / 2;
  const by = to.y + to.height;
  const low = Math.max(ay, by) + 48 + Math.abs(ax - bx) / 6;
  return {
    d: `M ${round(ax)} ${round(ay)} C ${round(ax)} ${round(low)} ${round(bx)} ${round(low)} ${round(bx)} ${round(by)}`,
    label: { x: (ax + bx) / 2, y: low - 12 },
  };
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
