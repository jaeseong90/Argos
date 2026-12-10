// SPDX-License-Identifier: Apache-2.0
//
// The floor plan of a server room (docs/25 §3.1, §3.3, ADR-0011 C-322), kept apart from React so
// it is tested without a DOM: the room grid (one cell holds one rack), the racks and structures
// placed on it, the checks the editor applies before it asks the server (inside the room, nothing
// overlaps: the server checks again and answers 400 otherwise), moving and rotating a rack, the
// first free place for a new one, and the state of a rack from its mounted items (down > warning
// > unknown > ok; an empty rack is grey). Rack, structure and room names are operator-typed text:
// Untrusted, rendered with SafeText or SafeSvgText only (SEC-131).
import type { Untrusted } from '../../../api/untrusted';

/** Room size limits (V040 `facility_rooms`). */
export const ROOM_COLS_MIN = 4;
export const ROOM_COLS_MAX = 60;
export const ROOM_ROWS_MIN = 4;
export const ROOM_ROWS_MAX = 40;
/** A rack is one or two cells wide and deep (V040 `facility_racks`). */
export const RACK_CELLS_MIN = 1;
export const RACK_CELLS_MAX = 2;
/**
 * A structure (aisle, wall, cooling unit, ...) is 1 to 60 cells wide and 1 to 40 deep, the room
 * grid's own limits (V040 `facility_structures`, docs/26 4.3). The editor used to cap every item
 * at two cells, which made a long aisle or wall impossible to draw (ADR-0011 C-328).
 */
export const STRUCTURE_COLS_MAX = ROOM_COLS_MAX;
export const STRUCTURE_ROWS_MAX = ROOM_ROWS_MAX;

/** Where a rack's front faces on the plan. */
export const FACINGS = ['N', 'E', 'S', 'W'] as const;
export type Facing = (typeof FACINGS)[number];

/** Structure kinds (V040 `facility_structures.kind`). */
export const STRUCTURE_KINDS = [
  'aisle',
  'wall',
  'door',
  'ups',
  'cooling',
  'pillar',
  'pdu',
  'other',
] as const;
export type StructureKind = (typeof STRUCTURE_KINDS)[number];

/** The state of a rack or a mounted item (docs/25 §3.1), worst first. */
export const HEALTH_STATES = ['down', 'warning', 'unknown', 'ok', 'empty'] as const;
export type Health = (typeof HEALTH_STATES)[number];

export interface Rect {
  readonly x: number;
  readonly y: number;
  readonly w: number;
  readonly h: number;
}

export interface FloorRack extends Rect {
  readonly kind: 'rack';
  readonly id: string;
  readonly name: Untrusted;
  readonly facing: Facing;
  readonly health: Health;
  /** Mounted items down and in warning (the badges). */
  readonly down: number;
  readonly warning: number;
  readonly version: number;
}

export interface FloorStructure extends Rect {
  readonly kind: 'structure';
  readonly id: string;
  readonly structure: StructureKind;
  readonly label: Untrusted;
  readonly version: number;
}

export type FloorItem = FloorRack | FloorStructure;

export interface Room {
  readonly cols: number;
  readonly rows: number;
}

/** True when two rectangles share a cell. */
export function overlaps(a: Rect, b: Rect): boolean {
  return a.x < b.x + b.w && b.x < a.x + a.w && a.y < b.y + b.h && b.y < a.y + a.h;
}

/** What a rectangle is, for its size limits: a rack, or anything else (a structure). */
export type SizedRect = Rect & { readonly kind?: 'rack' | 'structure' };

/** The largest width and depth of a rack or a structure (cells). */
export function maxSize(kind: 'rack' | 'structure' | undefined): {
  readonly w: number;
  readonly h: number;
} {
  return kind === 'rack'
    ? { w: RACK_CELLS_MAX, h: RACK_CELLS_MAX }
    : { w: STRUCTURE_COLS_MAX, h: STRUCTURE_ROWS_MAX };
}

/** True when the size is a whole number of cells within the limits of its kind. */
export function sizeAllowed(rect: SizedRect): boolean {
  const max = maxSize(rect.kind);
  return (
    Number.isInteger(rect.w) &&
    Number.isInteger(rect.h) &&
    rect.w >= 1 &&
    rect.h >= 1 &&
    rect.w <= max.w &&
    rect.h <= max.h
  );
}

/** True when the rectangle lies on the room grid (whole cells, inside the walls). */
export function insideRoom(rect: Rect, room: Room): boolean {
  return (
    Number.isInteger(rect.x) &&
    Number.isInteger(rect.y) &&
    rect.w >= 1 &&
    rect.h >= 1 &&
    rect.x >= 0 &&
    rect.y >= 0 &&
    rect.x + rect.w <= room.cols &&
    rect.y + rect.h <= room.rows
  );
}

export type PlaceProblem = 'outside' | 'overlap' | 'size';

/**
 * Why a rectangle cannot go there (null: it can): a size outside its kind's limits (a rack 1 to 2
 * cells, a structure 1 to 60 × 1 to 40), outside the room, or on another item (the item `exceptId`
 * itself, the one being moved, does not count). A rectangle without a kind has a structure's
 * limits.
 */
export function placeProblem(
  rect: SizedRect,
  room: Room,
  items: readonly (Rect & { readonly id: string })[],
  exceptId: string | null = null,
): PlaceProblem | null {
  if (!sizeAllowed(rect)) {
    return 'size';
  }
  if (!insideRoom(rect, room)) {
    return 'outside';
  }
  return items.some((item) => item.id !== exceptId && overlaps(rect, item)) ? 'overlap' : null;
}

/** The item moved to (x, y) when it fits there, else null (the editor keeps it where it was). */
export function moveTo<T extends FloorItem>(
  item: T,
  x: number,
  y: number,
  room: Room,
  items: readonly FloorItem[],
): T | null {
  const next = { ...item, x: Math.round(x), y: Math.round(y) };
  return placeProblem(next, room, items, item.id) === null ? next : null;
}

/** The facing after a quarter turn clockwise. */
export function nextFacing(facing: Facing): Facing {
  const i = FACINGS.indexOf(facing);
  return FACINGS[(i + 1) % FACINGS.length] ?? 'N';
}

/**
 * The rack turned a quarter clockwise: the front faces the next direction and a rack deeper than
 * wide swaps its width and depth (around its top-left cell). Null when the turned rack would leave
 * the room or land on another item.
 */
export function rotateRack(
  rack: FloorRack,
  room: Room,
  items: readonly FloorItem[],
): FloorRack | null {
  const turned: FloorRack = { ...rack, facing: nextFacing(rack.facing), w: rack.h, h: rack.w };
  return placeProblem(turned, room, items, rack.id) === null ? turned : null;
}

/** The first free place of a w × h item (rows top to bottom, columns left to right), or null. */
export function firstFreeCell(
  room: Room,
  items: readonly Rect[],
  w = 1,
  h = 1,
): { readonly x: number; readonly y: number } | null {
  for (let y = 0; y + h <= room.rows; y += 1) {
    for (let x = 0; x + w <= room.cols; x += 1) {
      const rect = { x, y, w, h };
      if (!items.some((item) => overlaps(rect, item))) {
        return { x, y };
      }
    }
  }
  return null;
}

/** The item moved one cell by an arrow key (the keyboard alternative to dragging), or null. */
export function nudge<T extends FloorItem>(
  item: T,
  key: string,
  room: Room,
  items: readonly FloorItem[],
): T | null {
  const delta: Readonly<Record<string, readonly [number, number]>> = {
    ArrowLeft: [-1, 0],
    ArrowRight: [1, 0],
    ArrowUp: [0, -1],
    ArrowDown: [0, 1],
  };
  const d = delta[key];
  if (d === undefined) {
    return null;
  }
  return moveTo(item, item.x + d[0], item.y + d[1], room, items);
}

const HEALTH_RANK: Readonly<Record<Health, number>> = {
  down: 0,
  warning: 1,
  unknown: 2,
  ok: 3,
  empty: 4,
};

/** The worse of two states. */
export function worseHealth(a: Health, b: Health): Health {
  return HEALTH_RANK[a] <= HEALTH_RANK[b] ? a : b;
}

/** The state of a rack from its items' states (empty when it holds none that have a state). */
export function rackHealth(items: readonly Health[]): Health {
  return items.reduce<Health>(
    (worst, h) => (h === 'empty' ? worst : worseHealth(worst, h)),
    'empty',
  );
}

/** A state the UI does not know is unknown. */
export function healthOf(value: string | null | undefined): Health {
  return value !== null && value !== undefined && value in HEALTH_RANK
    ? (value as Health)
    : 'unknown';
}

/** The colour tone of a state (components/badges.css tones). */
export function healthTone(health: Health): 'up' | 'down' | 'warn' | 'unknown' {
  switch (health) {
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

/** The state symbol drawn next to the colour (never colour alone, docs/25 §5). */
export function healthGlyph(health: Health): string {
  switch (health) {
    case 'down':
      return '✕';
    case 'warning':
      return '!';
    case 'unknown':
      return '?';
    case 'ok':
      return '✓';
    case 'empty':
      return '';
  }
}

/** Counts of states (the floor plan header: devices by state). */
export function healthCounts(states: readonly Health[]): Record<Health, number> {
  const out: Record<Health, number> = { down: 0, warning: 0, unknown: 0, ok: 0, empty: 0 };
  for (const s of states) out[s] += 1;
  return out;
}

/**
 * The front marker of a rack on the plan: a short bar along the side its front faces, in cell
 * units relative to the rack's top-left corner (x1, y1, x2, y2).
 */
export function frontMarker(rack: Pick<Rect, 'w' | 'h'> & { readonly facing: Facing }): {
  readonly x1: number;
  readonly y1: number;
  readonly x2: number;
  readonly y2: number;
} {
  const inset = 0.18;
  switch (rack.facing) {
    case 'N':
      return { x1: inset, y1: 0.08, x2: rack.w - inset, y2: 0.08 };
    case 'S':
      return { x1: inset, y1: rack.h - 0.08, x2: rack.w - inset, y2: rack.h - 0.08 };
    case 'E':
      return { x1: rack.w - 0.08, y1: inset, x2: rack.w - 0.08, y2: rack.h - inset };
    case 'W':
      return { x1: 0.08, y1: inset, x2: 0.08, y2: rack.h - inset };
  }
}

/** Cell size in px that fits the room into a box (at least `min`, at most `max`). */
export function cellSize(room: Room, width: number, height: number, min = 14, max = 56): number {
  if (width <= 0 || height <= 0) {
    return min;
  }
  const size = Math.floor(Math.min(width / room.cols, height / room.rows));
  return Math.max(min, Math.min(max, size));
}

/** The grid cell under a point of the plan (px from the plan's top-left), clamped to the room. */
export function cellAt(
  px: number,
  py: number,
  cell: number,
  room: Room,
): { readonly x: number; readonly y: number } {
  return {
    x: Math.max(0, Math.min(room.cols - 1, Math.floor(px / cell))),
    y: Math.max(0, Math.min(room.rows - 1, Math.floor(py / cell))),
  };
}
