// SPDX-License-Identifier: Apache-2.0
//
// Pure model of the live console (docs/15 §9.24, ADR-0011 C-329): the ring of the last 600
// one-second windows (REST fill, then a push every second; a second sent twice keeps the newer
// copy), the four live lines over the last 10 minutes per application or as one total (a second
// without a window is a gap, never a zero), the active equalizer of every instance (the four
// elapsed bands of the viewer's thresholds counted from the elapsed times the pulse carries, the
// 30-second running average) and the age of the newest window for the stale badge. The right edge
// of the lines follows the browser clock from the arrival of the newest window, so a silent server
// shows a growing gap at the right without comparing the server's and the browser's clocks.
import type { PulseApp, PulseInstance, PulseWindow } from '../../api/live';
import { PULSE_RING_SECONDS } from '../../api/live';
import { bandOf, type Thresholds } from '../active/model';

/** The ring of windows, oldest first, one per second. */
export interface PulseRing {
  readonly windows: readonly PulseWindow[];
  /** Browser time (epoch ms) when the newest window arrived; null before the first. */
  readonly receivedAt: number | null;
}

export const EMPTY_RING: PulseRing = { windows: [], receivedAt: null };

/** The second (epoch s) of the newest window, or null. */
export function newestSecond(ring: PulseRing): number | null {
  return ring.windows[ring.windows.length - 1]?.second ?? null;
}

/**
 * The ring with `windows` added at browser time `receivedAt`: one window per second (a later copy
 * of a second replaces the earlier), ordered by time, the newest 600 seconds kept. `receivedAt`
 * moves only when the newest second moves forward (a late REST fill does not refresh the age).
 */
export function addWindows(
  ring: PulseRing,
  windows: readonly PulseWindow[],
  receivedAt: number,
): PulseRing {
  if (windows.length === 0) {
    return ring;
  }
  const before = newestSecond(ring);
  const bySecond = new Map<number, PulseWindow>();
  for (const window of ring.windows) {
    bySecond.set(window.second, window);
  }
  for (const window of windows) {
    bySecond.set(window.second, window);
  }
  const seconds = [...bySecond.keys()].sort((a, b) => a - b);
  const newest = seconds[seconds.length - 1] ?? 0;
  const kept = seconds
    .filter((second) => second > newest - PULSE_RING_SECONDS)
    .map((second) => bySecond.get(second))
    .filter((window): window is PulseWindow => window !== undefined);
  const moved = before === null || newest > before;
  return { windows: kept, receivedAt: moved ? receivedAt : (ring.receivedAt ?? receivedAt) };
}

/** Whole seconds since the newest window arrived (browser clock), or null before the first. */
export function secondsSinceWindow(ring: PulseRing, now: number): number | null {
  return ring.receivedAt === null ? null : Math.max(0, Math.floor((now - ring.receivedAt) / 1000));
}

/** The stale badge appears after 10 s without a new window (docs/15 §5, §10). */
export const PULSE_STALE_AFTER_S = 10;

/** Seconds without a new window when the stale badge shows, else null. */
export function pulseStaleSeconds(ring: PulseRing, now: number): number | null {
  const seconds = secondsSinceWindow(ring, now);
  return seconds !== null && seconds > PULSE_STALE_AFTER_S ? seconds : null;
}

/**
 * The right edge of the lines (epoch s): the newest window's second, moved on by the seconds that
 * passed on the browser clock since it arrived (beyond the one-second cadence), or null.
 */
export function lineEnd(ring: PulseRing, now: number): number | null {
  const newest = newestSecond(ring);
  const since = secondsSinceWindow(ring, now);
  if (newest === null || since === null) {
    return null;
  }
  // One second of slack: the next window is due a second after the last one arrived.
  return newest + Math.max(0, since - 1);
}

/** The four live line metrics (docs/15 §9.24). */
export const LIVE_METRICS = ['tps', 'avg', 'errors', 'active'] as const;
export type LiveMetric = (typeof LIVE_METRICS)[number];

/** One application's value of a window, or null when the window has no row of it. */
export function appMetric(app: PulseApp | undefined, metric: LiveMetric): number | null {
  if (app === undefined) {
    return null;
  }
  switch (metric) {
    case 'tps':
      return app.tps ?? app.count;
    case 'avg':
      return app.count > 0 ? app.avg_ms : null;
    case 'errors':
      return app.error_count;
    case 'active':
      return app.active;
  }
}

/**
 * The total of the chosen applications in a window: sums of TPS, errors and running, and the
 * average response time weighted by each application's count. Null when none of them has a row.
 */
export function totalMetric(
  window: PulseWindow,
  appIds: readonly number[],
  metric: LiveMetric,
): number | null {
  const rows = window.apps.filter((app) => appIds.includes(app.app_id));
  if (rows.length === 0) {
    return null;
  }
  if (metric === 'avg') {
    let weight = 0;
    let sum = 0;
    for (const row of rows) {
      if (row.avg_ms !== null && row.count > 0) {
        weight += row.count;
        sum += row.avg_ms * row.count;
      }
    }
    return weight > 0 ? sum / weight : null;
  }
  // Sums of the rows that have the value (`active` is null without running values in 15 s);
  // null when none has it.
  let any = false;
  let sum = 0;
  for (const row of rows) {
    const value = appMetric(row, metric);
    if (value !== null) {
      any = true;
      sum += value;
    }
  }
  return any ? sum : null;
}

export interface LiveLine {
  /** `total` or the application id. */
  readonly key: string;
  readonly appId: number | null;
  readonly values: readonly (number | null)[];
}

export interface LiveLines {
  /** Epoch ms of every second of the window, oldest first (600 values). */
  readonly ts: readonly number[];
  readonly lines: Readonly<Record<LiveMetric, readonly LiveLine[]>>;
}

/**
 * The lines of the 600 seconds that end at `end` (epoch s): per application (in the order given,
 * at most 12) or one total. A second without a window, or a window without the application's row,
 * is null (a gap in the line, D-09).
 */
export function liveLines(
  ring: PulseRing,
  appIds: readonly number[],
  mode: 'apps' | 'total',
  end: number | null,
): LiveLines {
  const lines: Record<LiveMetric, LiveLine[]> = { tps: [], avg: [], errors: [], active: [] };
  if (end === null) {
    return { ts: [], lines };
  }
  const start = end - PULSE_RING_SECONDS + 1;
  const ts: number[] = [];
  const bySecond = new Map<number, PulseWindow>();
  for (const window of ring.windows) {
    bySecond.set(window.second, window);
  }
  const windows: (PulseWindow | undefined)[] = [];
  for (let second = start; second <= end; second += 1) {
    ts.push(second * 1000);
    windows.push(bySecond.get(second));
  }
  for (const metric of LIVE_METRICS) {
    if (mode === 'total') {
      lines[metric].push({
        key: 'total',
        appId: null,
        values: windows.map((window) =>
          window === undefined ? null : totalMetric(window, appIds, metric),
        ),
      });
      continue;
    }
    for (const appId of appIds) {
      lines[metric].push({
        key: String(appId),
        appId,
        values: windows.map((window) =>
          window === undefined
            ? null
            : appMetric(
                window.apps.find((app) => app.app_id === appId),
                metric,
              ),
        ),
      });
    }
  }
  return { ts, lines };
}

/** The newest value of a line (the legend's figure), or null. */
export function lastValue(values: readonly (number | null)[]): number | null {
  for (let index = values.length - 1; index >= 0; index -= 1) {
    const value = values[index];
    if (value !== null && value !== undefined) {
      return value;
    }
  }
  return null;
}

// ---------------------------------------------------------------------------------------------
// Active equalizer
// ---------------------------------------------------------------------------------------------

/** Seconds of the running average line on each bar. */
export const RUNNING_AVERAGE_S = 30;

export interface EqualizerBands {
  /** Running transactions (the agent's total; 0 when unknown). */
  readonly count: number;
  /**
   * The server had no running values of the instance in the last 15 seconds (`active` null): the
   * bar says "unknown", not 0.
   */
  readonly unknown: boolean;
  /** Counts per elapsed band (thresholds of the viewer). */
  readonly bands: readonly [number, number, number, number];
  /**
   * The split is an estimate: the agent sent only its longest elapsed times (`active_truncated`)
   * and the shortest one sent is at or above the first threshold, so the ones left out could be in
   * more than the first band.
   */
  readonly approximate: boolean;
}

/**
 * The bands of one instance from its elapsed times: each time counts in its band; the running
 * transactions the pulse did not list (always shorter than the shortest listed) count in the first
 * band, as on the active transactions screen.
 */
export function equalizerBands(instance: PulseInstance, thresholds: Thresholds): EqualizerBands {
  const unknown = instance.active === null;
  const count = Math.max(0, instance.active ?? 0);
  const bands: [number, number, number, number] = [0, 0, 0, 0];
  let shortest = Number.POSITIVE_INFINITY;
  const listed = instance.active_elapsed_ms.slice(0, count);
  for (const elapsed of listed) {
    bands[bandOf(elapsed, thresholds)] += 1;
    shortest = Math.min(shortest, elapsed);
  }
  const omitted = Math.max(0, count - listed.length);
  bands[0] += omitted;
  const approximate =
    instance.active_truncated &&
    omitted > 0 &&
    (listed.length === 0 || shortest >= thresholds[0] * 1000);
  return { count, unknown, bands, approximate };
}

/**
 * The average running count of one instance over the windows of the last `seconds` seconds that
 * end at `end` (epoch s) and carry the instance; null without any.
 */
export function runningAverage(
  ring: PulseRing,
  appId: number,
  instanceId: number,
  end: number,
  seconds: number = RUNNING_AVERAGE_S,
): number | null {
  let sum = 0;
  let n = 0;
  for (let index = ring.windows.length - 1; index >= 0; index -= 1) {
    const window = ring.windows[index];
    if (window === undefined || window.second <= end - seconds) {
      break;
    }
    if (window.second > end) {
      continue;
    }
    const instance = window.apps
      .find((app) => app.app_id === appId)
      ?.instances.find((row) => row.instance_id === instanceId);
    if (instance?.active != null) {
      sum += instance.active;
      n += 1;
    }
  }
  return n === 0 ? null : sum / n;
}

/** One bar of the equalizer. */
export interface EqualizerBar extends EqualizerBands {
  readonly appId: number;
  readonly instanceId: number;
  readonly state: string;
  /** The 30-second running average, null without windows. */
  readonly average: number | null;
  /** The longest running transaction, ms (0 when none). */
  readonly longestMs: number;
  /** Seconds since the running values were taken (`active_at`), null when unknown. */
  readonly ageSeconds: number | null;
}

/** Running values older than this are drawn faded (an agent without the 1 s summary sends 5 s). */
export const ACTIVE_OLD_AFTER_S = 15;

/**
 * The bars of the newest window for the chosen applications, application by application in the
 * order given, instances in the order of the window.
 */
export function equalizerBars(
  ring: PulseRing,
  appIds: readonly number[],
  thresholds: Thresholds,
): EqualizerBar[] {
  const newest = ring.windows[ring.windows.length - 1];
  if (newest === undefined) {
    return [];
  }
  const bars: EqualizerBar[] = [];
  for (const appId of appIds) {
    const app = newest.apps.find((row) => row.app_id === appId);
    if (app === undefined) {
      continue;
    }
    for (const instance of app.instances) {
      const activeAt = instance.active_at === null ? Number.NaN : Date.parse(instance.active_at);
      bars.push({
        ...equalizerBands(instance, thresholds),
        appId,
        instanceId: instance.instance_id,
        state: instance.state,
        average: runningAverage(ring, appId, instance.instance_id, newest.second),
        longestMs: instance.active_elapsed_ms[0] ?? 0,
        ageSeconds: Number.isFinite(activeAt)
          ? Math.max(0, Math.round((newest.end - activeAt) / 1000))
          : null,
      });
    }
  }
  return bars;
}

/**
 * The top of the bar scale: the busiest bar or average, at least 5, rounded up to a step of 5 (so
 * the scale does not jump by one with every second).
 */
export function equalizerScale(bars: readonly EqualizerBar[]): number {
  const top = Math.max(5, ...bars.map((bar) => Math.max(bar.count, bar.average ?? 0)));
  return Math.ceil(top / 5) * 5;
}

/** Instance states from worst to best (status strip order). */
const STATE_ORDER = ['DOWN', 'STALE', 'WARN', 'BUSY', 'UP'];

/** Sort rank of a state: DOWN first, unknown states after the known ones. */
export function stateRank(state: string): number {
  const index = STATE_ORDER.indexOf(state.toUpperCase());
  return index < 0 ? STATE_ORDER.length : index;
}
