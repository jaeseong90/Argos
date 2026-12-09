// SPDX-License-Identifier: Apache-2.0
//
// Wait groups and the database load (docs/21 §3.4, ADR-0011 C-306): the load of a database is its
// average active sessions, split by what they wait for. Every engine's wait events map onto six
// groups in the collectors (CPU, IO, Lock, Commit/Log, Network, Other; Aurora's IO:XactSync is
// Commit/Log), so the screens draw one fixed palette for every engine: a group has the same colour
// on the load chart, the mini bar of the database list, the session list and the legend. Colour is
// never the only sign: every bar and chart names its groups in text (legend, accessible name).
//
// The load series come from the derived metric `db_active_sessions{wait_group}` (one series per
// group). A step where no group has a value is a gap (no snapshot: collection stopped or the
// database was down), never zero load; a group without a value at a step that has others counts as
// zero there (the snapshot had no session in that group).
import type { ColorToken } from '../../../styles/tokens';

/** The groups in stacking order (bottom first) and legend order. */
export const WAIT_GROUPS = ['cpu', 'io', 'lock', 'commit_log', 'network', 'other'] as const;

export type WaitGroupKey = (typeof WAIT_GROUPS)[number];

/**
 * The fixed colour of each group (the chart series palette, readable in both themes): CPU green,
 * IO blue, Lock magenta (apart from the error red, which is a status signal), Commit/Log amber,
 * Network purple, Other slate.
 */
export const WAIT_GROUP_TOKENS: Readonly<Record<WaitGroupKey, ColorToken>> = {
  cpu: 'series-3',
  io: 'series-1',
  lock: 'series-6',
  commit_log: 'series-7',
  network: 'series-4',
  other: 'series-8',
};

/**
 * The group of a label value as a collector or the core writes it (`CPU`, `cpu`, `COMMIT_LOG`,
 * `Commit/Log`, `commit`, `log`, `IO`, `io`, ...). Anything else is Other: a group the screen does
 * not know is shown, not dropped.
 */
export function parseWaitGroup(raw: string | null | undefined): WaitGroupKey {
  const text = (raw ?? '')
    .trim()
    .toLowerCase()
    // "User I/O" -> user_io, "Commit/Log" -> commitlog, "commit-log" -> commit_log.
    .replace(/\//g, '')
    .replace(/[\s-]+/g, '_');
  switch (text) {
    case 'cpu':
    case 'on_cpu':
      return 'cpu';
    case 'io':
    case 'user_io':
    case 'system_io':
      return 'io';
    case 'lock':
    case 'locks':
    case 'concurrency':
      return 'lock';
    case 'commit_log':
    case 'commit':
    case 'log':
    case 'commitlog':
      return 'commit_log';
    case 'network':
    case 'net':
    case 'client':
      return 'network';
    default:
      return 'other';
  }
}

/** The load by group over a time grid (epoch ms, ascending). */
export interface WaitLoad {
  readonly ts: readonly number[];
  readonly groups: Readonly<Record<WaitGroupKey, readonly (number | null)[]>>;
}

/** One series of a metric answer: its group labels and values on the answer's time grid. */
export interface GroupedSeries {
  readonly group: Readonly<Record<string, string>>;
  readonly values: readonly (number | null)[];
}

function emptyGroups(length: number): Record<WaitGroupKey, (number | null)[]> {
  return {
    cpu: new Array<number | null>(length).fill(null),
    io: new Array<number | null>(length).fill(null),
    lock: new Array<number | null>(length).fill(null),
    commit_log: new Array<number | null>(length).fill(null),
    network: new Array<number | null>(length).fill(null),
    other: new Array<number | null>(length).fill(null),
  };
}

/**
 * The load of a `db_active_sessions` answer grouped by `wait_group`: series of the same group (two
 * spellings, or groups the screen folds into Other) are added up; a step with no value in a series
 * keeps the other series' values.
 */
export function waitLoadOf(
  timestamps: readonly string[],
  series: readonly GroupedSeries[],
  key = 'wait_group',
): WaitLoad {
  const ts = timestamps.map((t) => Date.parse(t));
  const groups = emptyGroups(ts.length);
  for (const s of series) {
    const group = parseWaitGroup(s.group[key]);
    const into = groups[group];
    for (let i = 0; i < ts.length; i += 1) {
      const value = s.values[i];
      if (value === null || value === undefined || !Number.isFinite(value)) {
        continue;
      }
      into[i] = (into[i] ?? 0) + Math.max(0, value);
    }
  }
  return { ts, groups };
}

/** One group's part of a stacked column. */
export interface StackPart {
  readonly group: WaitGroupKey;
  readonly value: number;
  /** Bottom and top of the part (the sum of the groups below it, and that plus the value). */
  readonly y0: number;
  readonly y1: number;
}

/** One step of the stacked load: null total when no group has a value (a gap). */
export interface StackColumn {
  readonly ts: number;
  readonly total: number | null;
  readonly parts: readonly StackPart[];
}

/** The stacked columns of a load: groups in WAIT_GROUPS order, bottom first. */
export function stackLoad(load: WaitLoad): StackColumn[] {
  return load.ts.map((ts, i) => {
    let any = false;
    let y = 0;
    const parts: StackPart[] = [];
    for (const group of WAIT_GROUPS) {
      const value = load.groups[group][i];
      if (value === null || value === undefined) {
        continue;
      }
      any = true;
      if (value > 0) {
        parts.push({ group, value, y0: y, y1: y + value });
        y += value;
      }
    }
    return { ts, total: any ? y : null, parts };
  });
}

/** What the load chart's legend and the list's mini bar say about a window. */
export interface LoadSummary {
  /** Average active sessions per group over the steps with data (0 for a group never seen). */
  readonly average: Readonly<Record<WaitGroupKey, number>>;
  /** Average total load over the steps with data; null without any. */
  readonly averageTotal: number | null;
  /** The highest total and its step; null without data. */
  readonly peak: { readonly ts: number; readonly total: number } | null;
  /** The last step with data and its total. */
  readonly last: { readonly ts: number; readonly total: number } | null;
  /** Steps with data, of all steps. */
  readonly steps: number;
  readonly stepsWithData: number;
  /** The group with the largest average share, or null when the load is zero. */
  readonly top: WaitGroupKey | null;
}

/** The summary of a load window. */
export function summarizeLoad(load: WaitLoad): LoadSummary {
  const columns = stackLoad(load);
  const sums: Record<WaitGroupKey, number> = {
    cpu: 0,
    io: 0,
    lock: 0,
    commit_log: 0,
    network: 0,
    other: 0,
  };
  let withData = 0;
  let total = 0;
  let peak: { ts: number; total: number } | null = null;
  let last: { ts: number; total: number } | null = null;
  for (const column of columns) {
    if (column.total === null) {
      continue;
    }
    withData += 1;
    total += column.total;
    for (const part of column.parts) {
      sums[part.group] += part.value;
    }
    if (peak === null || column.total > peak.total) {
      peak = { ts: column.ts, total: column.total };
    }
    last = { ts: column.ts, total: column.total };
  }
  const average = { ...sums };
  for (const group of WAIT_GROUPS) {
    average[group] = withData === 0 ? 0 : sums[group] / withData;
  }
  let top: WaitGroupKey | null = null;
  for (const group of WAIT_GROUPS) {
    if (average[group] > 0 && (top === null || average[group] > average[top])) {
      top = group;
    }
  }
  return {
    average,
    averageTotal: withData === 0 ? null : total / withData,
    peak,
    last,
    steps: columns.length,
    stepsWithData: withData,
    top,
  };
}

/**
 * The shares of the groups in an average (0..1 each, adding up to 1), in WAIT_GROUPS order, the
 * groups without load left out; empty when the load is zero.
 */
export function groupShares(
  average: Readonly<Record<WaitGroupKey, number>>,
): { readonly group: WaitGroupKey; readonly value: number; readonly share: number }[] {
  const total = WAIT_GROUPS.reduce((sum, group) => sum + Math.max(0, average[group]), 0);
  if (!(total > 0)) {
    return [];
  }
  return WAIT_GROUPS.filter((group) => average[group] > 0).map((group) => ({
    group,
    value: average[group],
    share: average[group] / total,
  }));
}

/**
 * A "nice" upper bound and tick step for a value axis from 0 to `max` (1, 2, 2.5 or 5 times a
 * power of ten, at most `ticks` intervals): the axis ends on a tick (docs/15 §13.1).
 */
export function niceAxis(max: number, ticks = 4): { readonly top: number; readonly step: number } {
  if (!(max > 0) || !Number.isFinite(max)) {
    return { top: 1, step: 0.25 };
  }
  const rough = max / ticks;
  const power = 10 ** Math.floor(Math.log10(rough));
  const candidates = [1, 2, 2.5, 5, 10];
  let step = power * 10;
  for (const c of candidates) {
    if (c * power >= rough) {
      step = c * power;
      break;
    }
  }
  return { top: Math.ceil(max / step - 1e-9) * step, step };
}
