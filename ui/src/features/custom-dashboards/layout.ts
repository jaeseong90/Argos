// SPDX-License-Identifier: Apache-2.0
//
// The layout grid of a user-defined dashboard (docs/15 §9.14): 12 columns, widgets 2 to 12 columns
// wide and 1 to 4 rows high (the view widgets of docs/25 §4.1 have their own smallest size and up to
// 8 rows, definition.ts sizeLimits). Pure functions shared by the pointer and keyboard editing: a move or
// resize is clamped into the grid and the widgets it now overlaps are pushed down (recursively), so
// widgets never overlap. There is no automatic upward compaction: a widget stays where the user put
// it, and an arrow key moves it exactly one cell.
import {
  DEFAULT_LIMITS,
  GRID_COLUMNS,
  MAX_ROW,
  sizeLimits,
  type Rect,
  type SizeLimits,
} from './definition';

/** A placed item: an id and its rectangle (and the widget type, for its size limits). */
export interface Placed extends Rect {
  readonly id: string;
  readonly type?: string;
}

function clampNumber(value: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, Math.round(value)));
}

/** The rectangle clamped into the grid (size first, then position). */
export function clampRect(rect: Rect, limits: SizeLimits = DEFAULT_LIMITS): Rect {
  const w = clampNumber(rect.w, limits.minW, GRID_COLUMNS);
  const h = clampNumber(rect.h, limits.minH, limits.maxH);
  return {
    x: clampNumber(rect.x, 0, GRID_COLUMNS - w),
    y: clampNumber(rect.y, 0, MAX_ROW),
    w,
    h,
  };
}

/** True when two rectangles share a cell. */
export function overlaps(a: Rect, b: Rect): boolean {
  return a.x < b.x + b.w && b.x < a.x + a.w && a.y < b.y + b.h && b.y < a.y + a.h;
}

/**
 * The items with `fixedId` kept where it is and every other item pushed down until nothing
 * overlaps. Items are settled top to bottom (then left to right); an item only ever moves down.
 */
export function resolveOverlaps<T extends Placed>(items: readonly T[], fixedId: string): T[] {
  const fixed = items.find((item) => item.id === fixedId);
  const others = items
    .filter((item) => item.id !== fixedId)
    .sort((a, b) => a.y - b.y || a.x - b.x || a.id.localeCompare(b.id));
  const settled: T[] = fixed === undefined ? [] : [fixed];
  for (const item of others) {
    let y = item.y;
    for (;;) {
      const candidate = { ...item, y };
      const blocker = settled.find((other) => overlaps(candidate, other));
      if (blocker === undefined) {
        break;
      }
      y = blocker.y + blocker.h;
    }
    settled.push(y === item.y ? item : { ...item, y });
  }
  // Keep the caller's order (the definition's widget order).
  const byId = new Map(settled.map((item) => [item.id, item] as const));
  return items.map((item) => byId.get(item.id) ?? item);
}

/** Moves item `id` to (x, y), clamped, pushing the items it lands on down. */
export function moveItem<T extends Placed>(
  items: readonly T[],
  id: string,
  x: number,
  y: number,
): T[] {
  return place(items, id, (item) => clampRect({ ...item, x, y }, sizeLimits(item.type)));
}

/** Resizes item `id` to w × h, clamped (the left edge stays), pushing the items below down. */
export function resizeItem<T extends Placed>(
  items: readonly T[],
  id: string,
  w: number,
  h: number,
): T[] {
  return place(items, id, (item) => {
    const limits = sizeLimits(item.type);
    const width = clampNumber(w, limits.minW, GRID_COLUMNS - item.x);
    return clampRect({ ...item, w: Math.max(limits.minW, width), h }, limits);
  });
}

function place<T extends Placed>(items: readonly T[], id: string, next: (item: T) => Rect): T[] {
  const target = items.find((item) => item.id === id);
  if (target === undefined) {
    return [...items];
  }
  const rect = next(target);
  if (rect.x === target.x && rect.y === target.y && rect.w === target.w && rect.h === target.h) {
    return [...items];
  }
  const moved = items.map((item) => (item.id === id ? { ...item, ...rect } : item));
  return resolveOverlaps(moved, id);
}

/**
 * The top-left free position of a w × h rectangle (rows top to bottom, columns left to right), or
 * below everything when no gap fits.
 */
export function firstFreeSlot(
  items: readonly Rect[],
  w: number,
  h: number,
  limits: SizeLimits = DEFAULT_LIMITS,
): Rect {
  const size = clampRect({ x: 0, y: 0, w, h }, limits);
  const bottom = layoutRows(items);
  for (let y = 0; y <= bottom; y += 1) {
    for (let x = 0; x + size.w <= GRID_COLUMNS; x += 1) {
      const candidate = { x, y, w: size.w, h: size.h };
      if (!items.some((item) => overlaps(candidate, item))) {
        return candidate;
      }
    }
  }
  return { x: 0, y: Math.min(bottom, MAX_ROW), w: size.w, h: size.h };
}

/** Rows the layout uses (the lowest bottom edge). */
export function layoutRows(items: readonly Rect[]): number {
  return items.reduce((rows, item) => Math.max(rows, item.y + item.h), 0);
}

/** Keyboard editing of a focused widget (docs/15 §9.14 keyboard alternative of drag and resize). */
export type KeyAction =
  | { readonly kind: 'move'; readonly dx: number; readonly dy: number }
  | { readonly kind: 'resize'; readonly dw: number; readonly dh: number }
  | { readonly kind: 'remove' };

/** The action of a key on a focused widget in edit mode, or null for other keys. */
export function keyAction(key: string, shift: boolean): KeyAction | null {
  const delta: Readonly<Record<string, readonly [number, number]>> = {
    ArrowLeft: [-1, 0],
    ArrowRight: [1, 0],
    ArrowUp: [0, -1],
    ArrowDown: [0, 1],
  };
  if (key === 'Delete' || key === 'Backspace') {
    return { kind: 'remove' };
  }
  const d = delta[key];
  if (d === undefined) {
    return null;
  }
  return shift ? { kind: 'resize', dw: d[0], dh: d[1] } : { kind: 'move', dx: d[0], dy: d[1] };
}

/** Applies a move or resize action to item `id`. */
export function applyKeyAction<T extends Placed>(
  items: readonly T[],
  id: string,
  action: Exclude<KeyAction, { kind: 'remove' }>,
): T[] {
  const item = items.find((one) => one.id === id);
  if (item === undefined) {
    return [...items];
  }
  return action.kind === 'move'
    ? moveItem(items, id, item.x + action.dx, item.y + action.dy)
    : resizeItem(items, id, item.w + action.dw, item.h + action.dh);
}

/**
 * Grid cells of a pointer offset: the grid's column pitch (column width + gap) and row pitch
 * (row height + gap) turn pixels into whole cells.
 */
export function cellsOf(pixels: number, pitch: number): number {
  return pitch <= 0 ? 0 : Math.round(pixels / pitch);
}
