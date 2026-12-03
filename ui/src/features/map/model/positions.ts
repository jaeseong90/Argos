// SPDX-License-Identifier: Apache-2.0
//
// Node positions the viewer dragged (docs/15 §9.15 "드래그로 노드 위치 조정(뷰어 localStorage)"): a
// per-browser preference under argos.ui.* (docs/15 §4.1), one entry per map (an application map
// at a depth, or an environment map). Bounded: the most recent MAX_SCOPES maps, MAX_NODES nodes
// each. Reads and writes never throw: storage may be disabled, full or missing; the layout is the
// fallback.
import type { Point } from './layout';

/** Maps remembered. */
export const MAX_SCOPES = 20;

/** Nodes remembered per map (the server lists at most 200). */
export const MAX_NODES = 200;

/** A map's remembered positions: node id to top-left corner. */
export type Positions = ReadonlyMap<string, Point>;

interface Stored {
  readonly v: 1;
  /** Scope key to node id to [x, y]; insertion order = least recently written first. */
  readonly scopes: Record<string, Record<string, [number, number]>>;
}

function isFiniteNumber(value: unknown): value is number {
  return typeof value === 'number' && Number.isFinite(value);
}

function read(): Stored {
  try {
    const raw = localStorage.getItem('argos.ui.mapPositions');
    if (raw === null || raw.length > 512 * 1024) {
      return { v: 1, scopes: {} };
    }
    const parsed: unknown = JSON.parse(raw);
    if (typeof parsed !== 'object' || parsed === null || (parsed as { v?: unknown }).v !== 1) {
      return { v: 1, scopes: {} };
    }
    const scopes = (parsed as { scopes?: unknown }).scopes;
    if (typeof scopes !== 'object' || scopes === null) {
      return { v: 1, scopes: {} };
    }
    return { v: 1, scopes: scopes as Stored['scopes'] };
  } catch {
    return { v: 1, scopes: {} };
  }
}

/** The remembered positions of a map (empty when nothing valid is stored). */
export function readPositions(scope: string): Positions {
  const out = new Map<string, Point>();
  const entry: unknown = read().scopes[scope];
  if (typeof entry !== 'object' || entry === null) {
    return out;
  }
  for (const [id, value] of Object.entries(entry as Record<string, unknown>)) {
    if (Array.isArray(value) && isFiniteNumber(value[0]) && isFiniteNumber(value[1])) {
      out.set(id, { x: value[0], y: value[1] });
    }
    if (out.size >= MAX_NODES) {
      break;
    }
  }
  return out;
}

/** Remembers the positions of a map (an empty map forgets it); failures only mean not saved. */
export function writePositions(scope: string, positions: Positions): void {
  const stored = read();
  const scopes: Stored['scopes'] = {};
  for (const [key, value] of Object.entries(stored.scopes)) {
    if (key !== scope) {
      scopes[key] = value;
    }
  }
  if (positions.size > 0) {
    const entry: Record<string, [number, number]> = {};
    let n = 0;
    for (const [id, p] of positions) {
      if (n >= MAX_NODES) {
        break;
      }
      entry[id] = [Math.round(p.x), Math.round(p.y)];
      n += 1;
    }
    scopes[scope] = entry;
  }
  // The most recently written maps only (insertion order: oldest first).
  const kept: Stored['scopes'] = {};
  for (const key of Object.keys(scopes).slice(-MAX_SCOPES)) {
    const value = scopes[key];
    if (value !== undefined) {
      kept[key] = value;
    }
  }
  try {
    localStorage.setItem('argos.ui.mapPositions', JSON.stringify({ v: 1, scopes: kept }));
  } catch {
    // Not remembered: the dragged positions still apply on this page.
  }
}
