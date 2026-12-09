// SPDX-License-Identifier: Apache-2.0
//
// The status board widget `status_grid` (docs/25 §4.1, ADR-0011 C-322): one tile per network
// device, database or host with its state in one vocabulary (down, warning, unknown, ok,
// disabled), a header with the count of each state, problems first or by name, at most MAX_TILES
// tiles ("+n" for the rest). Pure functions, tested without a DOM; the widget maps each list API's
// rows onto StatusTile. Names are Untrusted (SafeText only).
import type { Untrusted } from '../../../api/untrusted';

/** Most tiles one board draws (docs/25 §4.1). */
export const MAX_TILES = 500;

export const STATUS_KINDS = ['network_device', 'database', 'host'] as const;
export type StatusKind = (typeof STATUS_KINDS)[number];

export const STATUS_SORTS = ['problems_first', 'name'] as const;
export type StatusSort = (typeof STATUS_SORTS)[number];

/** The board's state vocabulary, worst first. */
export const TILE_STATES = ['down', 'warning', 'unknown', 'ok', 'disabled'] as const;
export type TileState = (typeof TILE_STATES)[number];

export interface StatusTile {
  readonly id: string;
  readonly name: Untrusted;
  readonly state: TileState;
  /** The entity's screen (null: the kind has no screen, e.g. a host). */
  readonly href: string | null;
  /** A short secondary line (address, type), plain text the UI built. */
  readonly detail?: string | null;
}

const RANK: Readonly<Record<TileState, number>> = {
  down: 0,
  warning: 1,
  unknown: 2,
  ok: 3,
  disabled: 4,
};

/** A network device state on the board: SNMP not responding is a warning. */
export function deviceTileState(state: string): TileState {
  switch (state) {
    case 'down':
      return 'down';
    case 'unresponsive':
      return 'warning';
    case 'up':
      return 'ok';
    case 'disabled':
      return 'disabled';
    default:
      return 'unknown';
  }
}

/**
 * A database or host state on the board (entity health: `ok`/`up`/`healthy` ok, `warning`/`warn`
 * /`degraded`/`stale` warning, `critical`/`down`/`error` down, `disabled`/`paused` disabled).
 */
export function healthTileState(state: string | null | undefined): TileState {
  switch ((state ?? '').toLowerCase()) {
    case 'ok':
    case 'up':
    case 'healthy':
      return 'ok';
    case 'warning':
    case 'warn':
    case 'degraded':
    case 'stale':
      return 'warning';
    case 'critical':
    case 'down':
    case 'error':
    case 'failing':
      return 'down';
    case 'disabled':
    case 'paused':
      return 'disabled';
    default:
      return 'unknown';
  }
}

function compareName(a: StatusTile, b: StatusTile): number {
  const x = String(a.name).toLowerCase();
  const y = String(b.name).toLowerCase();
  return x < y ? -1 : x > y ? 1 : a.id < b.id ? -1 : a.id > b.id ? 1 : 0;
}

/** The tiles in the board's order. */
export function sortTiles(tiles: readonly StatusTile[], sort: StatusSort): StatusTile[] {
  return [...tiles].sort((a, b) =>
    sort === 'problems_first'
      ? RANK[a.state] - RANK[b.state] || compareName(a, b)
      : compareName(a, b),
  );
}

/** Counts by state (the header). */
export function tileCounts(tiles: readonly StatusTile[]): Record<TileState, number> {
  const out: Record<TileState, number> = { down: 0, warning: 0, unknown: 0, ok: 0, disabled: 0 };
  for (const t of tiles) out[t.state] += 1;
  return out;
}

/** The board: sorted tiles capped at MAX_TILES, the overflow and the counts of all tiles. */
export function statusBoard(
  tiles: readonly StatusTile[],
  sort: StatusSort,
  max = MAX_TILES,
): {
  readonly shown: StatusTile[];
  readonly overflow: number;
  readonly counts: Record<TileState, number>;
} {
  const sorted = sortTiles(tiles, sort);
  return {
    shown: sorted.slice(0, max),
    overflow: Math.max(0, sorted.length - max),
    counts: tileCounts(tiles),
  };
}

/** The colour tone of a tile state (components/badges.css tones). */
export function tileTone(state: TileState): 'up' | 'down' | 'warn' | 'unknown' {
  switch (state) {
    case 'ok':
      return 'up';
    case 'down':
      return 'down';
    case 'warning':
      return 'warn';
    default:
      return 'unknown';
  }
}

/** The state glyph next to the colour (never colour alone). */
export function tileGlyph(state: TileState): string {
  switch (state) {
    case 'down':
      return '✕';
    case 'warning':
      return '!';
    case 'unknown':
      return '?';
    case 'ok':
      return '✓';
    case 'disabled':
      return '–';
  }
}

/** Tags a tile must carry (`key` or `key:value`), case-insensitive. */
export function matchesTag(
  tags: Readonly<Record<string, string>> | null | undefined,
  tag: string,
): boolean {
  if (tag === '') return true;
  const [key = '', value] = tag.split(':', 2);
  const k = key.toLowerCase();
  for (const [tk, tv] of Object.entries(tags ?? {})) {
    if (
      tk.toLowerCase() === k &&
      (value === undefined || tv.toLowerCase() === value.toLowerCase())
    ) {
      return true;
    }
  }
  return false;
}
