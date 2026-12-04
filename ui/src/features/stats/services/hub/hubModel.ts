// SPDX-License-Identifier: Apache-2.0
//
// Pure model of the service hub (docs/15 §9.13 "서비스 상세(허브)", ADR-0010 C-265 (1)): the
// figures the hub derives from the API answers, never from guesses.
//
// - The service's row of `GET /services/stats` (header pills, key signal values, time ratios).
// - Time composition: SQL and external call time from `sql_time_ratio`/`ext_time_ratio`, "rest" =
//   1 − both. There is no connection wait share: the API does not measure one per service.
// - Version comparison: the `by_version` rows in deploy order (versions without a deploy event in
//   the range first, they ran before it), the newest one compared with the one before it.
// - Latency distribution: a histogram of the XLog points of the service. When the server sampled
//   the points (A-5: every error and slow point kept, the others 1 in N), a normal point stands
//   for N requests, so the counts and percentiles are estimates of all requests.
// - Dependencies: the databases of the service's SQL statements (`top_sql` joined with the SQL
//   list's JDBC targets) and the outgoing call hosts (`top_external`, a sample of profiled
//   transactions). Callers per service are not recorded by the API.
//
// 64-bit keys stay decimal strings (ADR-0010 C-175).
import type {
  DbTarget,
  ServiceStats,
  SqlStats,
  StatsBreakdown,
  StatsRange,
} from '../../../../api/stats';
import type { Untrusted } from '../../../../api/untrusted';
import type { ChartMarker } from '../../../../charts/chartModel';
import { finite } from '../../common/model';

// ------------------------------------------------------------------------------- signals

/** Tone of a fact: the status colours carry only problems (docs/15 §13.1 "색은 신호에만"). */
export type SignalTone = 'down' | 'warn' | 'neutral';

/** Error rate at or above which the fact is shown as a failure. */
export const ERROR_RATE_DOWN = 0.05;
/** Error rate at or above which the fact is shown as a warning. */
export const ERROR_RATE_WARN = 0.01;
/** Apdex below which the fact is shown as a failure ("poor"). */
export const APDEX_DOWN = 0.7;
/** Apdex below which the fact is shown as a warning ("fair"). */
export const APDEX_WARN = 0.85;
/** Response time from which a request counts as slow in the hub's links and badges (1 s). */
export const SLOW_REQUEST_MS = 1000;

/**
 * Per-second rates of per-bucket counts: each count divided by its bucket's length (the step to
 * the next bucket; the last bucket takes the step before it). Nulls stay null (lines break).
 */
export function perSecond(
  times: readonly number[],
  counts: readonly (number | null)[],
): (number | null)[] {
  return counts.map((count, index) => {
    const value = finite(count);
    const ts = times[index];
    const next = times[index + 1];
    const previous = times[index - 1];
    const step =
      ts === undefined
        ? null
        : next !== undefined
          ? next - ts
          : previous !== undefined
            ? ts - previous
            : null;
    return value === null || step === null || !(step > 0) ? null : value / (step / 1000);
  });
}

export function errorRateTone(rate: number | null | undefined): SignalTone {
  const value = finite(rate);
  if (value === null) return 'neutral';
  if (value >= ERROR_RATE_DOWN) return 'down';
  return value >= ERROR_RATE_WARN ? 'warn' : 'neutral';
}

export function apdexTone(apdex: number | null | undefined): SignalTone {
  const value = finite(apdex);
  if (value === null) return 'neutral';
  if (value < APDEX_DOWN) return 'down';
  return value < APDEX_WARN ? 'warn' : 'neutral';
}

/** The service's row of the services list, or null (not in the answer, or no answer). */
export function serviceRowOf(
  rows: readonly ServiceStats[] | null | undefined,
  serviceId: string | null,
): ServiceStats | null {
  if (rows === null || rows === undefined || serviceId === null) {
    return null;
  }
  return rows.find((row) => row.service_id === serviceId && row.version_id === undefined) ?? null;
}

/** Requests per second over the range (null without a count or a range). */
export function requestRate(count: number | null | undefined, range: StatsRange): number | null {
  const calls = finite(count);
  const seconds = (range.to - range.from) / 1000;
  return calls === null || seconds <= 0 ? null : calls / seconds;
}

/** Total calls of a series (0: nothing in the range). */
export function seriesTotal(values: readonly (number | null)[]): number {
  return values.reduce<number>((sum, value) => sum + (finite(value) ?? 0), 0);
}

// ------------------------------------------------------------------------ time composition

export interface TimeComposition {
  /** Shares of the average request's time (0..1), null when the API has none. */
  readonly sql: number | null;
  readonly ext: number | null;
  /** 1 − sql − ext (never below 0); null when either share is missing. */
  readonly rest: number | null;
  /** The average request's time (ms) the shares divide. */
  readonly avgMs: number | null;
  /** SQL and external time add up to more than the request time (asynchronous work). */
  readonly overlap: boolean;
}

export function timeComposition(row: ServiceStats | null): TimeComposition {
  const sql = finite(row?.sql_time_ratio);
  const ext = finite(row?.ext_time_ratio);
  const avgMs = finite(row?.avg_ms);
  const known = sql !== null && ext !== null;
  return {
    sql,
    ext,
    rest: known ? Math.max(0, 1 - sql - ext) : null,
    avgMs,
    overlap: known && sql + ext > 1,
  };
}

/** The milliseconds of a share of the average request (null when either is missing). */
export function shareMs(share: number | null, avgMs: number | null): number | null {
  return share === null || avgMs === null ? null : share * avgMs;
}

/** Bar widths (percent) of the composition: the shares, scaled down when they overlap. */
export function compositionWidths(composition: TimeComposition): {
  readonly sql: number;
  readonly ext: number;
  readonly rest: number;
} {
  const sql = composition.sql ?? 0;
  const ext = composition.ext ?? 0;
  const rest = composition.rest ?? 0;
  const total = Math.max(1, sql + ext + rest);
  return { sql: (sql / total) * 100, ext: (ext / total) * 100, rest: (rest / total) * 100 };
}

// ------------------------------------------------------------------------ versions, deploys

/** The deploy markers of the range, oldest first. */
export function deployMarkers(markers: readonly ChartMarker[]): ChartMarker[] {
  return markers.filter((marker) => marker.type === 'deploy').sort((a, b) => a.ts - b.ts);
}

/** The newest deploy of the range, or null. */
export function latestDeploy(markers: readonly ChartMarker[]): ChartMarker | null {
  return deployMarkers(markers).at(-1) ?? null;
}

export interface VersionRow {
  readonly row: StatsBreakdown;
  /** errors / count (null without errors or count). */
  readonly errorRate: number | null;
  /** First deploy of this version inside the range (epoch ms), null: it ran before the range. */
  readonly deployedAt: number | null;
  /** The newest version (the last row). */
  readonly newest: boolean;
}

export interface VersionComparison {
  readonly rows: readonly VersionRow[];
  /** The newest version against the one before it (null with fewer than two versions). */
  readonly change: {
    /** Relative p95 change (0.5 = +50 %), null when either p95 is missing. */
    readonly p95: number | null;
    /** Error rate difference (ratio points), null when either rate is missing. */
    readonly errorRate: number | null;
  } | null;
}

export function errorRateOf(row: StatsBreakdown): number | null {
  const errors = finite(row.errors);
  return errors === null || row.count <= 0 ? null : errors / row.count;
}

/**
 * The versions in deploy order: rows whose version has no deploy event in the range keep the
 * server's order (calls, descending) and come first; deployed versions follow by first deploy.
 */
export function versionComparison(
  rows: readonly StatsBreakdown[],
  markers: readonly ChartMarker[],
): VersionComparison {
  const firstDeploy = new Map<string, number>();
  for (const marker of deployMarkers(markers)) {
    const version = marker.version;
    if (version !== null && version !== undefined && !firstDeploy.has(version)) {
      firstDeploy.set(version, marker.ts);
    }
  }
  const indexed = rows.map((row, index) => ({
    row,
    index,
    deployedAt: row.name === null ? null : (firstDeploy.get(row.name) ?? null),
  }));
  indexed.sort((a, b) => {
    if (a.deployedAt === null || b.deployedAt === null) {
      if (a.deployedAt === b.deployedAt) return a.index - b.index;
      return a.deployedAt === null ? -1 : 1;
    }
    return a.deployedAt - b.deployedAt || a.index - b.index;
  });
  const out: VersionRow[] = indexed.map((item, position) => ({
    row: item.row,
    errorRate: errorRateOf(item.row),
    deployedAt: item.deployedAt,
    newest: position === indexed.length - 1 && indexed.length > 1,
  }));
  const newest = out.at(-1);
  const before = out.at(-2);
  if (newest === undefined || before === undefined) {
    return { rows: out, change: null };
  }
  const p95Now = finite(newest.row.p95_ms);
  const p95Before = finite(before.row.p95_ms);
  return {
    rows: out,
    change: {
      p95: p95Now === null || p95Before === null || p95Before <= 0 ? null : p95Now / p95Before - 1,
      errorRate:
        newest.errorRate === null || before.errorRate === null
          ? null
          : newest.errorRate - before.errorRate,
    },
  };
}

/** The version of the header pill: the newest deploy of the range, else the only version. */
export function headerVersion(
  rows: readonly StatsBreakdown[],
  markers: readonly ChartMarker[],
): { readonly version: string; readonly deployedAt: number | null } | null {
  const deploy = latestDeploy(markers);
  if (deploy?.version !== null && deploy?.version !== undefined) {
    return { version: deploy.version, deployedAt: deploy.ts };
  }
  const only = rows.length === 1 ? rows[0] : undefined;
  return only?.name === null || only?.name === undefined
    ? null
    : { version: only.name, deployedAt: null };
}

// ------------------------------------------------------------------- latency distribution

/** XLog point status (docs/14 §4.5, xlog/XLogBuffer.ts): 0 normal, 1 slow, 2 error. */
const STATUS_NORMAL = 0;
const STATUS_ERROR = 2;

/** Regular bins of the histogram (the last, open bin comes on top). */
export const HISTOGRAM_BINS = 24;

export interface HistogramBin {
  readonly fromMs: number;
  /** End of the bin (exclusive); null for the open last bin (≥ fromMs). */
  readonly toMs: number | null;
  /** Requests (weighted when sampled). */
  readonly count: number;
  /** Failed requests among them (never sampled). */
  readonly errors: number;
}

export interface LatencyHistogram {
  /**
   * Log-spaced bins (docs/15 §9.13, review C-271): response times spread over orders of magnitude
   * (5 ms to 5 s), so equal widths on a linear axis put almost every request into the first two
   * bins. Bin k spans [minMs·r^k, minMs·r^(k+1)) with r = (maxMs/minMs)^(1/bins); the first bin
   * also holds the few requests below minMs (it starts at 0), the last one is open (≥ maxMs).
   */
  readonly bins: readonly HistogramBin[];
  /** Start of the log axis: a nice value at or below the 1st percentile (≥ 1 ms). */
  readonly minMs: number;
  /** End of the regular bins = start of the open bin: a nice value above the 99th percentile. */
  readonly maxMs: number;
  /** Requests represented (weighted when sampled). */
  readonly total: number;
  /** Points received. */
  readonly points: number;
  readonly p50: number | null;
  readonly p95: number | null;
  /** Requests of 1 s or more (weighted when sampled). */
  readonly slowCount: number;
  /** The server sampled the points: counts and percentiles are estimates. */
  readonly sampled: boolean;
  /** More points matched than the limit even after sampling: normal requests are undercounted. */
  readonly truncated: boolean;
  /** The application's slow threshold (meta.slow_threshold_ms): bins from it draw as slow. */
  readonly slowThresholdMs: number | null;
}

export interface PointColumns {
  readonly elapsed_ms: readonly number[];
  readonly status: readonly number[];
}

export interface PointsMeta {
  readonly total?: number;
  readonly truncated?: boolean;
  readonly sampling?: { readonly applied: boolean };
  readonly slow_threshold_ms?: number;
}

/** The weight of a sampled normal point: N = ceil(total / limit) of the sampling rule (A-5). */
export function samplingWeight(meta: PointsMeta, points: number, limit: number): number {
  if (meta.sampling?.applied !== true) {
    return 1;
  }
  const total = finite(meta.total) ?? points;
  return Math.max(1, Math.ceil(total / Math.max(1, limit)));
}

const NICE_STEPS = [1, 2, 5] as const;

/** The largest 1-2-5 × 10^k value at or below `ms` (at least 1 ms). */
export function niceFloor(ms: number): number {
  if (!Number.isFinite(ms) || ms <= 1) {
    return 1;
  }
  const magnitude = 10 ** Math.floor(Math.log10(ms));
  let best = magnitude;
  for (const step of NICE_STEPS) {
    if (step * magnitude <= ms) best = step * magnitude;
  }
  return best;
}

/** The smallest 1-2-5 × 10^k value at or above `ms` (at least 1 ms). */
export function niceCeil(ms: number): number {
  if (!Number.isFinite(ms) || ms <= 1) {
    return 1;
  }
  const magnitude = 10 ** Math.floor(Math.log10(ms));
  for (const step of NICE_STEPS) {
    if (step * magnitude >= ms) return step * magnitude;
  }
  return 10 * magnitude;
}

/** The axis of the histogram: from a nice value under p1 to one over p99, at least ×4 apart. */
export function histogramBounds(
  p01: number | null,
  p99: number | null,
): { readonly minMs: number; readonly maxMs: number } {
  const minMs = niceFloor(Math.max(1, p01 ?? 1));
  const maxMs = niceCeil(Math.max((p99 ?? 0) * 1.05, minMs * 4));
  return { minMs, maxMs };
}

/**
 * The value at quantile q of two sorted samples with weights 1 (`heavy`: errors and slow points)
 * and `weight` (`light`: sampled normal points).
 */
function weightedQuantile(
  heavy: Float64Array,
  light: Float64Array,
  weight: number,
  total: number,
  q: number,
): number | null {
  if (total <= 0) {
    return null;
  }
  const target = q * total;
  let i = 0;
  let j = 0;
  let cumulative = 0;
  while (i < heavy.length || j < light.length) {
    const h = i < heavy.length ? (heavy[i] ?? Infinity) : Infinity;
    const l = j < light.length ? (light[j] ?? Infinity) : Infinity;
    let value: number;
    if (h <= l) {
      value = h;
      cumulative += 1;
      i += 1;
    } else {
      value = l;
      cumulative += weight;
      j += 1;
    }
    if (cumulative >= target) {
      return value;
    }
  }
  return null;
}

/** Index of the log bin of a response time (0 .. bins; bins = the open bin). */
function logBinIndex(elapsed: number, minMs: number, maxMs: number, bins: number): number {
  if (elapsed >= maxMs) {
    return bins;
  }
  if (elapsed < minMs) {
    return 0;
  }
  const index = Math.floor((Math.log(elapsed / minMs) / Math.log(maxMs / minMs)) * bins);
  return Math.max(0, Math.min(bins - 1, index));
}

/**
 * The latency histogram of XLog points: log-spaced bins from about the 1st to about the 99th
 * percentile (nice bounds), an open last bin, the weighted p50 and p95 and the count of requests
 * of 1 s or more.
 */
export function latencyHistogram(
  columns: PointColumns,
  meta: PointsMeta,
  limit: number,
  bins: number = HISTOGRAM_BINS,
): LatencyHistogram {
  const n = Math.min(columns.elapsed_ms.length, columns.status.length);
  const weight = samplingWeight(meta, n, limit);
  let heavyCount = 0;
  for (let k = 0; k < n; k += 1) {
    if (weight === 1 || columns.status[k] !== STATUS_NORMAL) heavyCount += 1;
  }
  const heavy = new Float64Array(heavyCount);
  const light = new Float64Array(n - heavyCount);
  let hi = 0;
  let li = 0;
  for (let k = 0; k < n; k += 1) {
    const elapsed = Math.max(0, columns.elapsed_ms[k] ?? 0);
    if (weight === 1 || columns.status[k] !== STATUS_NORMAL) {
      heavy[hi] = elapsed;
      hi += 1;
    } else {
      light[li] = elapsed;
      li += 1;
    }
  }
  heavy.sort();
  light.sort();
  const total = heavy.length + light.length * weight;
  const p01 = weightedQuantile(heavy, light, weight, total, 0.01);
  const p50 = weightedQuantile(heavy, light, weight, total, 0.5);
  const p95 = weightedQuantile(heavy, light, weight, total, 0.95);
  const p99 = weightedQuantile(heavy, light, weight, total, 0.99);
  const { minMs, maxMs } = histogramBounds(p01, p99);
  const counts = new Array<number>(bins + 1).fill(0);
  const errors = new Array<number>(bins + 1).fill(0);
  let slowCount = 0;
  for (let k = 0; k < n; k += 1) {
    const elapsed = Math.max(0, columns.elapsed_ms[k] ?? 0);
    const status = columns.status[k];
    const w = weight === 1 || status !== STATUS_NORMAL ? 1 : weight;
    const index = logBinIndex(elapsed, minMs, maxMs, bins);
    counts[index] = (counts[index] ?? 0) + w;
    if (status === STATUS_ERROR) {
      errors[index] = (errors[index] ?? 0) + 1;
    }
    if (elapsed >= SLOW_REQUEST_MS) {
      slowCount += w;
    }
  }
  const edge = (k: number): number => minMs * (maxMs / minMs) ** (k / bins);
  return {
    bins: counts.map((count, index) => ({
      fromMs: index === 0 ? 0 : index === bins ? maxMs : edge(index),
      toMs: index === bins ? null : index === bins - 1 ? maxMs : edge(index + 1),
      count,
      errors: errors[index] ?? 0,
    })),
    minMs,
    maxMs,
    total,
    points: n,
    p50,
    p95,
    slowCount,
    sampled: weight > 1,
    truncated: meta.truncated === true,
    slowThresholdMs: finite(meta.slow_threshold_ms),
  };
}

/**
 * Horizontal position (percent of the plot) of a time on the histogram's log axis: the regular
 * bins take bins/(bins+1) of the width, the open bin the rest.
 */
export function histogramPosition(ms: number, histogram: LatencyHistogram): number {
  const slots = histogram.bins.length;
  if (slots === 0 || histogram.maxMs <= histogram.minMs) {
    return 0;
  }
  const regular = slots - 1;
  let slot: number;
  if (ms <= histogram.minMs) {
    slot = 0;
  } else if (ms >= histogram.maxMs) {
    slot = regular;
  } else {
    slot = (Math.log(ms / histogram.minMs) / Math.log(histogram.maxMs / histogram.minMs)) * regular;
  }
  return (slot / slots) * 100;
}

/**
 * Tick values of the log axis: the 1-2-5 values between the bounds, thinned to at most `max`
 * (decades first), the bounds excluded (they carry their own labels).
 */
export function histogramTicks(histogram: LatencyHistogram, max = 4): number[] {
  const values: number[] = [];
  const top = histogram.maxMs;
  for (let magnitude = 1; magnitude <= top; magnitude *= 10) {
    for (const step of NICE_STEPS) {
      const value = step * magnitude;
      if (value > histogram.minMs && value < top) values.push(value);
    }
  }
  if (values.length <= max) {
    return values;
  }
  const decades = values.filter((value) => Number.isInteger(Math.log10(value)));
  if (decades.length >= 2 && decades.length <= max) {
    return decades;
  }
  const step = Math.ceil(values.length / max);
  return values.filter((_, index) => index % step === step - 1);
}

// --------------------------------------------------------------------------- SQL and deps

/** A SQL row of the hub's SQL tab: the service's statement with the app-wide figures of it. */
export interface HubSqlRow {
  readonly id: string;
  readonly name: Untrusted | null;
  /** Transactions of the service that ran it (raw window). */
  readonly count: number;
  /** Share of the service's transactions that ran it (raw window). */
  readonly share: number | null;
  /** The JDBC target that ran it most (app-wide), null when the SQL list has no row of it. */
  readonly db: DbTarget | null;
  /** More JDBC targets ran it. */
  readonly moreDbs: number;
  /** App-wide average time and rows per execution (all services; exact sums of the SQL list). */
  readonly avgMs: number | null;
  readonly rowsPerExec: number | null;
}

function sqlRowsById(sqlRows: readonly SqlStats[]): Map<string, SqlStats[]> {
  const byId = new Map<string, SqlStats[]>();
  for (const row of sqlRows) {
    const list = byId.get(row.sql_id);
    if (list === undefined) {
      byId.set(row.sql_id, [row]);
    } else {
      list.push(row);
    }
  }
  return byId;
}

/** The hub's SQL rows: `top_sql` with the app-wide figures of the SQL list (when it has them). */
export function hubSqlRows(
  topSql: readonly StatsBreakdown[],
  sqlRows: readonly SqlStats[] | null,
): HubSqlRow[] {
  const byId = sqlRowsById(sqlRows ?? []);
  return topSql.map((row) => {
    const targets = [...(byId.get(row.id) ?? [])].sort((a, b) => b.count - a.count);
    const main = targets[0];
    const executions = targets.reduce((sum, target) => sum + target.count, 0);
    const sumMs = targets.reduce((sum, target) => sum + target.sum_ms, 0);
    const fetched = targets.reduce((sum, target) => sum + target.fetch_rows, 0);
    return {
      id: row.id,
      name: row.name,
      count: row.count,
      share: finite(row.share),
      db: main?.db ?? null,
      moreDbs: Math.max(0, targets.length - 1),
      avgMs: executions > 0 ? sumMs / executions : null,
      rowsPerExec: executions > 0 ? fetched / executions : null,
    };
  });
}

/** Problem badges of a dependency. */
export type DependencyFlag =
  | {
      readonly kind: 'errors';
      readonly count: number;
      /** Failed executions over executions on the target (null without executions). */
      readonly rate: number | null;
      /** The tone of the rate: red or orange only from 1 % / 5 %, like every error rate. */
      readonly tone: SignalTone;
    }
  | { readonly kind: 'slowSql'; readonly avgMs: number }
  | {
      readonly kind: 'errorRate';
      readonly rate: number;
      /** Failed calls behind the rate (null when the server sent none): said like a database's. */
      readonly count: number | null;
      readonly tone: SignalTone;
    }
  | { readonly kind: 'slowCalls'; readonly avgMs: number };

export interface DatabaseDependency {
  readonly dbId: string;
  readonly db: DbTarget;
  /** The service's statements on this target. */
  readonly statements: number;
  /** Share of the average request's time: only when it is the service's only database. */
  readonly timeShare: number | null;
  readonly flags: readonly DependencyFlag[];
}

export interface HostDependency {
  readonly hostId: string;
  readonly name: Untrusted | null;
  /** Calls in the profiled sample. */
  readonly calls: number;
  readonly errorRate: number | null;
  readonly avgMs: number | null;
  /** Share of the average request's time: only when it is the service's only host. */
  readonly timeShare: number | null;
  readonly flags: readonly DependencyFlag[];
}

/** The databases the service's statements ran on (largest number of statements first). */
export function databaseDependencies(
  topSql: readonly StatsBreakdown[],
  sqlRows: readonly SqlStats[] | null,
  sqlTimeRatio: number | null,
): DatabaseDependency[] {
  const byId = sqlRowsById(sqlRows ?? []);
  const groups = new Map<
    string,
    {
      db: DbTarget;
      statements: Set<string>;
      errors: number;
      executions: number;
      slowestAvg: number | null;
    }
  >();
  for (const sql of topSql) {
    for (const row of byId.get(sql.id) ?? []) {
      const group = groups.get(row.db.db_id) ?? {
        db: row.db,
        statements: new Set<string>(),
        errors: 0,
        executions: 0,
        slowestAvg: null,
      };
      group.statements.add(sql.id);
      group.errors += row.errors;
      group.executions += row.count;
      const avg = row.count > 0 ? row.sum_ms / row.count : null;
      group.slowestAvg = avg === null ? group.slowestAvg : Math.max(group.slowestAvg ?? 0, avg);
      groups.set(row.db.db_id, group);
    }
  }
  const only = groups.size === 1;
  return [...groups.entries()]
    .map(([dbId, group]) => {
      const flags: DependencyFlag[] = [];
      if (group.errors > 0) {
        // Coloured by the error rate, not by the count: 130 failures of 600,000 executions is
        // not a red flag.
        const rate = group.executions > 0 ? group.errors / group.executions : null;
        flags.push({ kind: 'errors', count: group.errors, rate, tone: errorRateTone(rate) });
      }
      if (group.slowestAvg !== null && group.slowestAvg >= SLOW_REQUEST_MS) {
        flags.push({ kind: 'slowSql', avgMs: group.slowestAvg });
      }
      return {
        dbId,
        db: group.db,
        statements: group.statements.size,
        timeShare: only ? finite(sqlTimeRatio) : null,
        flags,
      };
    })
    .sort((a, b) => b.statements - a.statements || a.dbId.localeCompare(b.dbId));
}

/** The outgoing call hosts of the service (the server's order: calls, descending). */
export function hostDependencies(
  topExternal: readonly StatsBreakdown[],
  extTimeRatio: number | null,
): HostDependency[] {
  const only = topExternal.length === 1;
  return topExternal.map((row) => {
    const errorRate = errorRateOf(row);
    const avgMs = finite(row.avg_ms);
    const flags: DependencyFlag[] = [];
    const tone = errorRateTone(errorRate);
    if (errorRate !== null && tone !== 'neutral') {
      flags.push({ kind: 'errorRate', rate: errorRate, count: finite(row.errors), tone });
    }
    if (avgMs !== null && avgMs >= SLOW_REQUEST_MS) {
      flags.push({ kind: 'slowCalls', avgMs });
    }
    return {
      hostId: row.id,
      name: row.name,
      calls: row.count,
      errorRate,
      avgMs,
      timeShare: only ? finite(extTimeRatio) : null,
      flags,
    };
  });
}

// ------------------------------------------------------------- representative transactions

/** The three kinds of representative transactions of the hub. */
export type RepresentativeKind = 'slowest' | 'error' | 'typical';

/** The response time window "near p50" (±10 %, at least ±1 ms). */
export function nearP50(
  p50: number | null,
): { readonly minMs: number; readonly maxMs: number } | null {
  const value = finite(p50);
  if (value === null || value < 0) {
    return null;
  }
  const spread = Math.max(1, value * 0.1);
  return { minMs: Math.max(0, Math.floor(value - spread)), maxMs: Math.ceil(value + spread) };
}
