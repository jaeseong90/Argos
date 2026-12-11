// SPDX-License-Identifier: Apache-2.0
//
// Time zoom of the XLog screen (ADR-0011 C-331 (4), docs/15 §9.3): in zoom mode a drag chooses a
// time range; the range before it is pushed on a stack, so "Back" returns to it and "Reset" to the
// range before the first zoom. Only the current range is URL state (`from`/`to`); the stack lives
// in the page. The stack belongs to the range its last zoom produced: once the range changes in
// another way (time picker, shortcut, a link) it no longer applies and reads as empty.
import type { TimeAction } from '../../../state/timeRange';
import { PRESETS, type RelativeRange, type TimeRange } from '../../../state/urlState';

/** Most ranges kept (older ones are dropped from the bottom; Reset then goes to the oldest kept). */
export const ZOOM_STACK_MAX = 20;
/** Shortest zoomed range: a narrower drag is widened around its centre. */
export const ZOOM_MIN_RANGE_MS = 1_000;

/** A view to return to: its range, whether it was live, and the bounds it showed. */
export interface ZoomEntry {
  readonly time: TimeRange;
  readonly live: boolean;
  /** The resolved bounds when the zoom happened (restored for a relative length that is no preset). */
  readonly from: number;
  readonly to: number;
}

export interface ZoomStack {
  /** Views before each zoom, oldest first. */
  readonly entries: readonly ZoomEntry[];
  /** The range the last zoom produced (the stack applies while the URL shows it). */
  readonly top: TimeRange | null;
}

export const EMPTY_ZOOM_STACK: ZoomStack = { entries: [], top: null };

function sameRange(a: TimeRange, b: TimeRange): boolean {
  if (a.kind === 'relative') {
    return b.kind === 'relative' && a.range === b.range;
  }
  return b.kind === 'absolute' && a.from === b.from && a.to === b.to;
}

/** The stack as it applies to the current range: empty once the range changed in another way. */
export function currentZoomStack(stack: ZoomStack, current: TimeRange): ZoomStack {
  return stack.top !== null && sameRange(stack.top, current) ? stack : EMPTY_ZOOM_STACK;
}

/**
 * The absolute range of a dragged band (whole milliseconds, at least ZOOM_MIN_RANGE_MS, widened
 * around its centre); null for an empty band.
 */
export function zoomRange(t1: number, t2: number): { from: number; to: number } | null {
  const from = Math.floor(Math.min(t1, t2));
  const to = Math.ceil(Math.max(t1, t2));
  if (!Number.isFinite(from) || !Number.isFinite(to) || !(to > from)) {
    return null;
  }
  if (to - from >= ZOOM_MIN_RANGE_MS) {
    return { from, to };
  }
  const centre = (from + to) / 2;
  const start = Math.round(centre - ZOOM_MIN_RANGE_MS / 2);
  return { from: start, to: start + ZOOM_MIN_RANGE_MS };
}

/** The stack after zooming from `current` to `next`. */
export function pushZoom(
  stack: ZoomStack,
  current: ZoomEntry,
  next: { readonly from: number; readonly to: number },
): ZoomStack {
  const applying = currentZoomStack(stack, current.time);
  const entries = [...applying.entries, current];
  return {
    entries: entries.length > ZOOM_STACK_MAX ? entries.slice(-ZOOM_STACK_MAX) : entries,
    top: { kind: 'absolute', from: next.from, to: next.to },
  };
}

/** "Back": the view before the last zoom and the stack without it; null when there is none. */
export function popZoom(
  stack: ZoomStack,
  current: TimeRange,
): { readonly view: ZoomEntry; readonly stack: ZoomStack } | null {
  const applying = currentZoomStack(stack, current);
  const view = applying.entries[applying.entries.length - 1];
  if (view === undefined) {
    return null;
  }
  const entries = applying.entries.slice(0, -1);
  return {
    view,
    // The restored view is the new top while earlier zooms remain.
    stack: entries.length === 0 ? EMPTY_ZOOM_STACK : { entries, top: restoredRange(view) },
  };
}

/** "Reset": the view before the first zoom; null when there was no zoom. */
export function resetZoom(stack: ZoomStack, current: TimeRange): ZoomEntry | null {
  return currentZoomStack(stack, current).entries[0] ?? null;
}

function isPreset(range: string): range is RelativeRange {
  return (PRESETS as readonly string[]).includes(range);
}

/** The URL range a view comes back as (see restoreActions). */
export function restoredRange(view: ZoomEntry): TimeRange {
  if (view.time.kind === 'relative' && !isPreset(view.time.range)) {
    return { kind: 'absolute', from: view.from, to: view.to };
  }
  return view.time;
}

/**
 * The time actions that bring a view back: a preset range as the preset (then live again when it
 * was live), an absolute range or another relative length as the bounds it showed.
 */
export function restoreActions(view: ZoomEntry): TimeAction[] {
  if (view.time.kind === 'relative' && isPreset(view.time.range)) {
    const actions: TimeAction[] = [{ type: 'preset', range: view.time.range }];
    if (view.live) {
      actions.push({ type: 'setLive', live: true });
    }
    return actions;
  }
  const from = view.time.kind === 'absolute' ? view.time.from : view.from;
  const to = view.time.kind === 'absolute' ? view.time.to : view.to;
  return [{ type: 'absolute', from, to }];
}
