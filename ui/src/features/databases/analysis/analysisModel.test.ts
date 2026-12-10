// SPDX-License-Identifier: Apache-2.0
//
// T-UI-508 and T-UI-509: the analysis screens' arithmetic (docs/26 §2.1.5, §2.2, ADR-0011 C-326):
// the earlier period of a comparison has the same length, the day's hourly stacks and peak, the
// direction a ratio is marked with, the previous-period columns of a database's queries list, the
// most blocked minutes and the plans compared first.
// Requirements (test/README.md §5): { type: 'req', description: 'C-326' }
import { describe, expect, it } from 'vitest';

import type { DbmPlanRef } from '../../../api/dbm';
import type { DbmDayDatabase, DbmPreviousPeriod } from '../../../api/dbmAnalysis';

import {
  baseRangeOf,
  COMPARE_MAX,
  direction,
  hourStacks,
  loadTotal,
  maxHourTotal,
  newestOf,
  percentChange,
} from './analysisModel';
import { blockedMinutes, defaultPlanPair, previousColumns } from './DetailBlocks';

const HOUR = 3_600_000;
const DAY = 24 * HOUR;
const T0 = Date.parse('2026-12-10T00:00:00Z');

describe('T-UI-508 comparison periods, hourly stacks and change direction', () => {
  it('T-UI-508 the earlier period is a week or a day back, or starts where picked, with the same length', () => {
    const range = { from: T0, to: T0 + 3 * HOUR };
    expect(baseRangeOf(range, 'week', undefined)).toEqual({
      from: T0 - 7 * DAY,
      to: T0 + 3 * HOUR - 7 * DAY,
    });
    expect(baseRangeOf(range, 'day', undefined)).toEqual({
      from: T0 - DAY,
      to: T0 + 3 * HOUR - DAY,
    });
    expect(baseRangeOf(range, 'custom', undefined)).toBeNull();
    expect(baseRangeOf(range, 'custom', T0 - 10 * DAY)).toEqual({
      from: T0 - 10 * DAY,
      to: T0 - 10 * DAY + 3 * HOUR,
    });
    expect(COMPARE_MAX).toBe(7 * DAY);
    expect(newestOf({ from: T0 - 30 * DAY, to: T0 }, COMPARE_MAX)).toEqual({
      from: T0 - 7 * DAY,
      to: T0,
    });
    expect(newestOf(range, COMPARE_MAX)).toBe(range);
  });

  it('T-UI-508 hourly stacks sum the wait groups, keep no-snapshot hours empty and find the peak', () => {
    const series = {
      entity_id: '1',
      load: { cpu: [1, null, 0.5], lock: [0.5, null, 2] },
      blocked: [0, null, 3],
    } as unknown as DbmDayDatabase;
    const stacks = hourStacks(series, [T0, T0 + HOUR, T0 + 2 * HOUR]);
    expect(stacks.map((s) => s.total)).toEqual([1.5, null, 2.5]);
    expect(stacks[2]?.parts.map((p) => p.group)).toEqual(['cpu', 'lock']);
    expect(stacks[2]?.blocked).toBe(3);
    expect(maxHourTotal([stacks, [{ hour: T0, total: 4, parts: [], blocked: null }]])).toBe(4);
    expect(maxHourTotal([])).toBe(0);
    expect(loadTotal({ cpu: 1, io: 2.5 })).toBe(3.5);
    expect(loadTotal(null)).toBeNull();
  });

  it('T-UI-508 a ratio is marked up from 1.2, down from 1/1.2, flat between, and as a signed percent', () => {
    expect(direction(1.2)).toBe('up');
    expect(direction(1.19)).toBe('flat');
    expect(direction(1 / 1.2)).toBe('down');
    expect(direction(0.9)).toBe('flat');
    expect(direction(null)).toBeNull();
    expect(direction(Number.POSITIVE_INFINITY)).toBeNull();
    expect(percentChange(1.35)).toBeCloseTo(35, 6);
    expect(percentChange(0.8)).toBeCloseTo(-20, 6);
    expect(percentChange(undefined)).toBeNull();
  });
});

describe('T-UI-509 previous period columns, blocked minutes and plan pair', () => {
  it('T-UI-509 the share change is in points against the earlier total, the latency change a ratio, a query that did not run is new', () => {
    const previous = {
      from: T0 - HOUR,
      to: T0,
      total_time_ms: 1_000,
      calls: 20,
      queries: [
        { signature: 'aa', calls: 10, total_time_ms: 500, avg_ms: 50, rows: 10 },
        { signature: 'bb', calls: 0, total_time_ms: 0, avg_ms: null, rows: 0 },
      ],
    } as unknown as DbmPreviousPeriod;
    const cells = previousColumns(
      [
        { signature: 'aa', totalTimeMs: 3_000, calls: 30 },
        { signature: 'bb', totalTimeMs: 500, calls: 5 },
        { signature: 'cc', totalTimeMs: 500, calls: null },
      ],
      previous,
    );
    // aa: 3000/4000 = 75% now, 500/1000 = 50% then: +25 points; avg 100 against 50: ×2.
    expect(cells.get('aa')?.shareDelta).toBeCloseTo(25, 6);
    expect(cells.get('aa')?.avgRatio).toBeCloseTo(2, 6);
    expect(cells.get('aa')?.isNew).toBe(false);
    expect(cells.get('bb')?.isNew).toBe(true);
    expect(cells.get('bb')?.avgRatio).toBeNull();
    expect(cells.get('cc')?.isNew).toBe(true);
    expect(cells.get('cc')?.shareDelta).toBeCloseTo(12.5, 6);
    expect(cells.get('cc')?.avgRatio).toBeNull();
  });

  it('T-UI-509 the most blocked minutes come first (then the newest), empty minutes are left out', () => {
    const minutes = blockedMinutes(
      [T0, T0 + 60_000, T0 + 120_000, T0 + 180_000],
      [2, null, 5, 2],
      2,
    );
    expect(minutes).toEqual([
      { ts: T0 + 120_000, blocked: 5 },
      { ts: T0 + 180_000, blocked: 2 },
    ]);
    expect(blockedMinutes([T0], [0])).toEqual([]);
  });

  it('T-UI-509 the plans compared first are the newest after the one before it', () => {
    const ref = (plan: string, lastSeen: number) =>
      ({ plan_signature: plan, first_seen: lastSeen - HOUR, last_seen: lastSeen }) as DbmPlanRef;
    expect(defaultPlanPair([ref('p1', T0)])).toBeNull();
    expect(
      defaultPlanPair([ref('p1', T0), ref('p3', T0 + 2 * HOUR), ref('p2', T0 + HOUR)]),
    ).toEqual({
      before: 'p2',
      after: 'p3',
    });
  });
});
