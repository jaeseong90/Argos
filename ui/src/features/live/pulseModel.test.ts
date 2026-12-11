// SPDX-License-Identifier: Apache-2.0
//
// Pure model of the live console (docs/15 §9.24, ADR-0011 C-329): the 600-second ring of one-second
// windows (T-UI-550), gaps in the lines and their right edge on the browser clock (T-UI-551), lines
// per application or one total (T-UI-552), the equalizer's elapsed bands from the pulse's elapsed
// times including `active_truncated` (T-UI-553), the 30-second running average, the scale and the
// stale badge (T-UI-554).
import { describe, expect, it } from 'vitest';

import type { PulseApp, PulseInstance, PulseWindow } from '../../api/live';
import { parsePulseWindow, parsePulseWindows } from '../../api/live';

import {
  addWindows,
  EMPTY_RING,
  equalizerBands,
  equalizerBars,
  equalizerScale,
  lineEnd,
  liveLines,
  pulseStaleSeconds,
  runningAverage,
  stateRank,
  totalMetric,
  type PulseRing,
} from './pulseModel';
import { joinRings } from './usePulse';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-329' };

const T0 = Date.parse('2026-12-11T10:00:00.000Z') / 1000;

function instance(id: number, overrides: Partial<PulseInstance> = {}): PulseInstance {
  return {
    instance_id: id,
    count: 10,
    avg_ms: 100,
    error_count: 0,
    active: 0,
    active_elapsed_ms: [],
    active_truncated: false,
    active_at: null,
    state: 'UP',
    ...overrides,
  };
}

function app(appId: number, overrides: Partial<PulseApp> = {}): PulseApp {
  return {
    app_id: appId,
    count: 10,
    tps: 10,
    avg_ms: 100,
    error_count: 0,
    active: 0,
    instances: [],
    ...overrides,
  };
}

function win(second: number, apps: PulseApp[]): PulseWindow {
  return { second, end: second * 1000, apps };
}

describe('live: pulse ring (T-UI-550)', () => {
  it('T-UI-550 keeps one window per second in time order, the newer copy of a second, and the newest 600 seconds', () => {
    let ring: PulseRing = EMPTY_RING;
    ring = addWindows(ring, [win(T0 + 2, [app(1)]), win(T0, [app(1)])], 1_000);
    expect(ring.windows.map((w) => w.second)).toEqual([T0, T0 + 2]);
    expect(ring.receivedAt).toBe(1_000);
    // A second sent twice: the later copy wins, nothing duplicated.
    ring = addWindows(ring, [win(T0 + 2, [app(1, { count: 99 })])], 2_000);
    expect(ring.windows).toHaveLength(2);
    expect(ring.windows[1]?.apps[0]?.count).toBe(99);
    // The newest second did not move: the arrival time stays (the stale clock is not reset).
    expect(ring.receivedAt).toBe(1_000);
    // 700 more seconds: only the newest 600 stay.
    const many = Array.from({ length: 700 }, (_, i) => win(T0 + 3 + i, [app(1)]));
    ring = addWindows(ring, many, 3_000);
    expect(ring.windows).toHaveLength(600);
    expect(ring.windows[0]?.second).toBe(T0 + 702 - 599);
    expect(ring.windows[599]?.second).toBe(T0 + 702);
    expect(ring.receivedAt).toBe(3_000);
  });

  it('T-UI-550 joins the REST fill with the pushes that arrived later (no duplicate seconds)', () => {
    const rest = addWindows(EMPTY_RING, [win(T0, [app(1)]), win(T0 + 1, [app(1)])], 5_000);
    const arrived = addWindows(EMPTY_RING, [win(T0 + 1, [app(1)]), win(T0 + 2, [app(1)])], 7_000);
    const joined = joinRings(rest, arrived);
    expect(joined.windows.map((w) => w.second)).toEqual([T0, T0 + 1, T0 + 2]);
    expect(joined.receivedAt).toBe(7_000);
    expect(joinRings(rest, EMPTY_RING)).toBe(rest);
  });

  it('T-UI-550 validates push and REST windows (bounded arrays, a broken window dropped)', () => {
    const ok = parsePulseWindow({
      window_end: '2026-12-11T10:00:01.000Z',
      apps: [
        {
          app_id: 1,
          count: 3,
          tps: 3,
          avg_ms: 12,
          error_count: 1,
          active: 2,
          instances: [
            {
              instance_id: 7,
              count: 3,
              avg_ms: 12,
              error_count: 1,
              active: 2,
              active_elapsed_ms: [4000, 900],
              active_truncated: false,
              active_at: '2026-12-11T10:00:01.000Z',
              state: 'UP',
            },
          ],
        },
      ],
    });
    expect(ok?.second).toBe(T0 + 1);
    expect(ok?.apps[0]?.instances[0]?.active_elapsed_ms).toEqual([4000, 900]);
    expect(parsePulseWindow({ window_end: 'not a time', apps: [] })).toBeNull();
    expect(
      parsePulseWindow({
        window_end: '2026-12-11T10:00:01.000Z',
        apps: [
          { app_id: 1, instances: [{ instance_id: 1, active_elapsed_ms: new Array(201).fill(1) }] },
        ],
      }),
    ).toBeNull();
    expect(
      parsePulseWindows([
        { window_end: 'x', apps: [] },
        { window_end: '2026-12-11T10:00:02.000Z', apps: [] },
      ]),
    ).toHaveLength(1);
  });
});

describe('live: lines (T-UI-551, T-UI-552)', () => {
  it('T-UI-551 leaves a gap (null) for a second without a window and for an application without a row', () => {
    const ring = addWindows(
      EMPTY_RING,
      [win(T0, [app(1, { tps: 5 }), app(2, { tps: 7 })]), win(T0 + 2, [app(1, { tps: 6 })])],
      1_000,
    );
    const lines = liveLines(ring, [1, 2], 'apps', T0 + 2);
    expect(lines.ts).toHaveLength(600);
    expect(lines.ts[599]).toBe((T0 + 2) * 1000);
    const tps1 = lines.lines.tps[0]?.values ?? [];
    const tps2 = lines.lines.tps[1]?.values ?? [];
    expect(tps1.slice(-3)).toEqual([5, null, 6]);
    // Application 2 has no row in the newest window: a gap, never a zero.
    expect(tps2.slice(-3)).toEqual([7, null, null]);
    // Before the first window: gaps.
    expect(tps1[0]).toBeNull();
  });

  it('T-UI-551 moves the right edge with the browser clock once pushes stop (one second of slack)', () => {
    const ring = addWindows(EMPTY_RING, [win(T0, [app(1)])], 100_000);
    expect(lineEnd(ring, 100_500)).toBe(T0);
    expect(lineEnd(ring, 101_900)).toBe(T0);
    expect(lineEnd(ring, 105_000)).toBe(T0 + 4);
    expect(lineEnd(EMPTY_RING, 105_000)).toBeNull();
    // The lines then end with growing gaps.
    // 10 s after the last arrival the edge is 9 s past the newest window: nine gaps after it.
    const lines = liveLines(ring, [1], 'apps', lineEnd(ring, 110_000));
    const values = lines.lines.tps[0]?.values ?? [];
    expect(values.slice(-9).every((v) => v === null)).toBe(true);
    expect(values.at(-10)).toBe(10);
  });

  it('T-UI-552 draws one line per application in the order given, or one total line', () => {
    const ring = addWindows(
      EMPTY_RING,
      [
        win(T0, [
          app(1, { tps: 4, count: 4, avg_ms: 100, error_count: 1, active: 2 }),
          app(2, { tps: 6, count: 6, avg_ms: 200, error_count: 2, active: 3 }),
          app(3, { tps: 50, count: 50, avg_ms: 999, error_count: 9, active: 9 }),
        ]),
      ],
      1_000,
    );
    const perApp = liveLines(ring, [2, 1], 'apps', T0);
    expect(perApp.lines.tps.map((line) => line.key)).toEqual(['2', '1']);
    expect(perApp.lines.avg.map((line) => line.values.at(-1))).toEqual([200, 100]);
    const total = liveLines(ring, [1, 2], 'total', T0);
    expect(total.lines.tps).toHaveLength(1);
    expect(total.lines.tps[0]?.key).toBe('total');
    // Sums of the chosen applications only (application 3 is not chosen).
    expect(total.lines.tps[0]?.values.at(-1)).toBe(10);
    expect(total.lines.errors[0]?.values.at(-1)).toBe(3);
    expect(total.lines.active[0]?.values.at(-1)).toBe(5);
    // The average is weighted by count: (4×100 + 6×200) / 10 = 160.
    expect(total.lines.avg[0]?.values.at(-1)).toBe(160);
    // A window without the chosen applications: a gap in the total too.
    expect(totalMetric(win(T0, [app(3)]), [1, 2], 'tps')).toBeNull();
    // No transactions in a second: no average (a gap), TPS 0.
    const idle = win(T0, [app(1, { count: 0, tps: 0, avg_ms: null })]);
    expect(totalMetric(idle, [1], 'avg')).toBeNull();
    expect(totalMetric(idle, [1], 'tps')).toBe(0);
    // `active` null (no running values in 15 s) is unknown: a gap, not 0, and left out of sums.
    const unknown = win(T0, [app(1, { active: null }), app(2, { active: 4 })]);
    expect(totalMetric(unknown, [1], 'active')).toBeNull();
    expect(totalMetric(unknown, [1, 2], 'active')).toBe(4);
    expect(
      liveLines(addWindows(EMPTY_RING, [unknown], 1), [1], 'apps', T0).lines.active[0]?.values.at(
        -1,
      ),
    ).toBeNull();
  });
});

describe('live: equalizer (T-UI-553, T-UI-554)', () => {
  const thresholds = [1, 3, 8] as const;

  it('T-UI-553 counts each elapsed time in its band and the unlisted running ones in the first band', () => {
    const bands = equalizerBands(
      instance(1, { active: 6, active_elapsed_ms: [9000, 4000, 1500, 200] }),
      thresholds,
    );
    expect(bands.count).toBe(6);
    expect(bands.bands).toEqual([3, 1, 1, 1]);
    expect(bands.approximate).toBe(false);
  });

  it('T-UI-553 marks the split approximate when the agent cut the list and the shortest sent is past the first threshold', () => {
    const cut = equalizerBands(
      instance(1, {
        active: 250,
        active_elapsed_ms: new Array<number>(200).fill(2000),
        active_truncated: true,
      }),
      thresholds,
    );
    expect(cut.bands).toEqual([50, 200, 0, 0]);
    expect(cut.approximate).toBe(true);
    // Cut, but the shortest sent is below the first threshold: the rest is surely in band 0.
    const sure = equalizerBands(
      instance(1, {
        active: 250,
        active_elapsed_ms: [...new Array<number>(199).fill(2000), 500],
        active_truncated: true,
      }),
      thresholds,
    );
    expect(sure.approximate).toBe(false);
    // More times than running (a race on the agent): only `active` count.
    expect(
      equalizerBands(instance(1, { active: 1, active_elapsed_ms: [9000, 9000] }), thresholds).bands,
    ).toEqual([0, 0, 0, 1]);
    // No running values in the last 15 s: an unknown bar (no bands), not an idle one.
    const unknown = equalizerBands(
      instance(1, { active: null, active_elapsed_ms: [] }),
      thresholds,
    );
    expect(unknown.unknown).toBe(true);
    expect(unknown.bands).toEqual([0, 0, 0, 0]);
    expect(equalizerBands(instance(1, { active: 0 }), thresholds).unknown).toBe(false);
  });

  it('T-UI-553 builds one bar per instance in application order from the newest window', () => {
    const ring = addWindows(
      EMPTY_RING,
      [
        win(T0, [
          app(2, {
            instances: [instance(21, { active: 1, active_elapsed_ms: [9500], state: 'DOWN' })],
          }),
          app(1, {
            instances: [instance(11, { active: 2, active_elapsed_ms: [1200, 300] }), instance(12)],
          }),
        ]),
      ],
      1_000,
    );
    const bars = equalizerBars(ring, [1, 2], thresholds);
    expect(bars.map((bar) => [bar.appId, bar.instanceId])).toEqual([
      [1, 11],
      [1, 12],
      [2, 21],
    ]);
    expect(bars[2]?.state).toBe('DOWN');
    expect(bars[2]?.longestMs).toBe(9500);
    expect(bars[0]?.bands).toEqual([1, 1, 0, 0]);
  });

  it('T-UI-554 averages the running count over the last 30 seconds of windows that carry the instance', () => {
    const windows = Array.from({ length: 40 }, (_, i) =>
      win(T0 + i, [app(1, { instances: [instance(5, { active: i < 10 ? 100 : 3 })] })]),
    );
    const ring = addWindows(EMPTY_RING, windows, 1_000);
    // Seconds T0+10 .. T0+39 are the last 30: all 3.
    expect(runningAverage(ring, 1, 5, T0 + 39)).toBe(3);
    // A window without the instance does not count as zero.
    const gap = addWindows(ring, [win(T0 + 40, [app(1)])], 2_000);
    expect(runningAverage(gap, 1, 5, T0 + 40)).toBe(3);
    expect(runningAverage(EMPTY_RING, 1, 5, T0)).toBeNull();
    // An unknown running count does not count as zero either.
    const unknown = addWindows(
      ring,
      [win(T0 + 41, [app(1, { instances: [instance(5, { active: null })] })])],
      3_000,
    );
    expect(runningAverage(unknown, 1, 5, T0 + 41)).toBe(3);
  });

  it('T-UI-554 scales the bars to a step of 5 (at least 5) and orders states worst first', () => {
    expect(equalizerScale([])).toBe(5);
    const bar = (count: number, average: number | null) => ({
      appId: 1,
      instanceId: 1,
      state: 'UP',
      count,
      unknown: false,
      bands: [count, 0, 0, 0] as const,
      approximate: false,
      average,
      longestMs: 0,
      ageSeconds: 0,
    });
    expect(equalizerScale([bar(12, 3)])).toBe(15);
    expect(equalizerScale([bar(2, 21)])).toBe(25);
    expect(
      ['UP', 'WARN', 'DOWN', 'STALE', 'BUSY', 'X'].sort((a, b) => stateRank(a) - stateRank(b)),
    ).toEqual(['DOWN', 'STALE', 'WARN', 'BUSY', 'UP', 'X']);
  });

  it('T-UI-554 shows the stale badge after 10 s without a new window (browser clock)', () => {
    const ring = addWindows(EMPTY_RING, [win(T0, [app(1)])], 50_000);
    expect(pulseStaleSeconds(ring, 59_999)).toBeNull();
    expect(pulseStaleSeconds(ring, 60_000)).toBeNull();
    expect(pulseStaleSeconds(ring, 61_000)).toBe(11);
    expect(pulseStaleSeconds(EMPTY_RING, 61_000)).toBeNull();
  });
});
