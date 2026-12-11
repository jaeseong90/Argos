// SPDX-License-Identifier: Apache-2.0
//
// T-UI-574: the time zoom of the XLog screen (ADR-0011 C-331 (4)): every zoom pushes the view
// before it, Back returns one step, Reset returns to the view before the first zoom, only the
// current range is URL state, and the stack stops applying once the range changes another way.
// Requirements (test/README.md §5): { type: 'req', description: 'F-U02' }
import { afterEach, describe, expect, it } from 'vitest';

import type { TimeRange } from '../../../state/urlState';

import { toggleXLogDragMode, useXLogDragMode } from './dragMode';
import {
  currentZoomStack,
  EMPTY_ZOOM_STACK,
  popZoom,
  pushZoom,
  resetZoom,
  restoreActions,
  restoredRange,
  zoomRange,
  ZOOM_MIN_RANGE_MS,
  ZOOM_STACK_MAX,
  type ZoomEntry,
} from './zoomStack';

const T0 = 1_700_000_000_000;
const PRESET: TimeRange = { kind: 'relative', range: '1h' };

function abs(from: number, to: number): Extract<TimeRange, { kind: 'absolute' }> {
  return { kind: 'absolute', from, to };
}

function entry(time: TimeRange, live = false, from = T0, to = T0 + 3_600_000): ZoomEntry {
  return { time, live, from, to };
}

afterEach(() => {
  useXLogDragMode.setState({ mode: 'select' });
});

describe('T-UI-574 zoom stack (C-331 (4))', () => {
  it('T-UI-574 a dragged band becomes whole milliseconds, at least one second wide', () => {
    expect(zoomRange(T0 + 10.4, T0 + 5_000.2)).toEqual({ from: T0 + 10, to: T0 + 5_001 });
    // Reversed bands are normalised.
    expect(zoomRange(T0 + 5_000, T0)).toEqual({ from: T0, to: T0 + 5_000 });
    // A 200 ms band is widened around its centre.
    expect(zoomRange(T0, T0 + 200)).toEqual({
      from: T0 + 100 - ZOOM_MIN_RANGE_MS / 2,
      to: T0 + 100 + ZOOM_MIN_RANGE_MS / 2,
    });
    expect(zoomRange(T0, T0)).toBeNull();
    expect(zoomRange(Number.NaN, T0)).toBeNull();
  });

  it('T-UI-574 Back walks the zooms in reverse and Reset returns to the first view', () => {
    // 1 h preset (live) -> zoom A -> zoom B.
    const a = abs(T0 + 600_000, T0 + 1_200_000);
    let stack = pushZoom(EMPTY_ZOOM_STACK, entry(PRESET, true), { from: a.from, to: a.to });
    expect(stack.top).toEqual(a);
    const b = abs(T0 + 700_000, T0 + 800_000);
    stack = pushZoom(stack, entry(a, false, a.from, a.to), { from: b.from, to: b.to });
    expect(stack.entries).toHaveLength(2);
    expect(currentZoomStack(stack, b).entries).toHaveLength(2);

    // Reset (from B) goes to the first view: the live preset.
    expect(resetZoom(stack, b)?.time).toEqual(PRESET);

    // Back from B gives A; the stack then applies to A.
    const back1 = popZoom(stack, b);
    expect(back1?.view.time).toEqual(a);
    expect(back1?.stack.top).toEqual(a);
    expect(back1?.stack.entries).toHaveLength(1);
    // Back from A gives the live preset and an empty stack.
    const back2 = back1 === null ? null : popZoom(back1.stack, a);
    expect(back2?.view).toEqual(entry(PRESET, true));
    expect(back2?.stack).toEqual(EMPTY_ZOOM_STACK);
    expect(back2 === null ? 'x' : popZoom(back2.stack, PRESET)).toBeNull();
  });

  it('T-UI-574 the stack no longer applies once the range changed another way', () => {
    const a = abs(T0 + 600_000, T0 + 1_200_000);
    const stack = pushZoom(EMPTY_ZOOM_STACK, entry(PRESET), { from: a.from, to: a.to });
    // The time picker chose another range: Back and Reset are gone.
    const other: TimeRange = { kind: 'relative', range: '6h' };
    expect(currentZoomStack(stack, other)).toBe(EMPTY_ZOOM_STACK);
    expect(popZoom(stack, other)).toBeNull();
    expect(resetZoom(stack, other)).toBeNull();
    // A zoom from there starts a new stack.
    const fresh = pushZoom(stack, entry(other), { from: T0, to: T0 + 60_000 });
    expect(fresh.entries.map((e) => e.time)).toEqual([other]);
  });

  it('T-UI-574 keeps at most ZOOM_STACK_MAX views, dropping the oldest', () => {
    let stack = EMPTY_ZOOM_STACK;
    let current: TimeRange = PRESET;
    for (let i = 0; i < ZOOM_STACK_MAX + 5; i += 1) {
      const next = { from: T0 + i * 1_000, to: T0 + i * 1_000 + 10_000 };
      stack = pushZoom(stack, entry(current), next);
      current = abs(next.from, next.to);
    }
    expect(stack.entries).toHaveLength(ZOOM_STACK_MAX);
    expect(stack.entries[0]?.time).toEqual(abs(T0 + 4_000, T0 + 14_000));
  });

  it('T-UI-574 a view comes back as its preset (live again) or as the bounds it showed', () => {
    expect(restoreActions(entry(PRESET, true))).toEqual([
      { type: 'preset', range: '1h' },
      { type: 'setLive', live: true },
    ]);
    expect(restoreActions(entry(PRESET, false))).toEqual([{ type: 'preset', range: '1h' }]);
    const a = abs(T0, T0 + 60_000);
    expect(restoreActions(entry(a))).toEqual([{ type: 'absolute', from: T0, to: T0 + 60_000 }]);
    // A relative length that is not a preset (`90m`) comes back as the bounds it showed.
    const odd: TimeRange = { kind: 'relative', range: '90m' };
    expect(restoreActions(entry(odd, false, T0, T0 + 5_400_000))).toEqual([
      { type: 'absolute', from: T0, to: T0 + 5_400_000 },
    ]);
    expect(restoredRange(entry(odd, false, T0, T0 + 5_400_000))).toEqual(abs(T0, T0 + 5_400_000));
  });

  it('T-UI-574 the drag mode is select by default and the shortcut toggles it', () => {
    expect(useXLogDragMode.getState().mode).toBe('select');
    toggleXLogDragMode();
    expect(useXLogDragMode.getState().mode).toBe('zoom');
    toggleXLogDragMode();
    expect(useXLogDragMode.getState().mode).toBe('select');
  });
});
