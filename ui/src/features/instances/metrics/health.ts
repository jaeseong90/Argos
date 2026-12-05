// SPDX-License-Identifier: Apache-2.0
//
// "Is this JVM healthy, and if not, why?" at a glance (readability audit, functional UX of the
// instance screen, ADR-0010 C-283): the latest heap use against its maximum, GC pause time in the
// range with its longest pause, live threads against the peak, process CPU, and the busiest
// connection pool (in use against its size, waiting requests). Every figure comes from the metric
// series the metrics tab already asked for (the latest bucket with a value) or from the GC event
// summary of the range; a figure the instance does not report stays null (D-23), never 0.
import type { InstanceMetrics, MetricSeries } from '../../../api/instances';
import type { GcEventSummary } from '../../../api/postmortem';

import { latestValue } from './panels';

/** How a figure reads: fine, worth a look, act now; 'none' when it has no threshold or value. */
export type HealthTone = 'ok' | 'warn' | 'critical' | 'none';

/** Heap use from which the tile warns, and from which it is critical (ratio of the maximum). */
export const HEAP_WARN_RATIO = 0.85;
export const HEAP_CRITICAL_RATIO = 0.95;
/** Process CPU from which the tile warns, and from which it is critical. */
export const CPU_WARN_RATIO = 0.8;
export const CPU_CRITICAL_RATIO = 0.95;
/** Pool use from which the pool tile warns (connections in use of the pool size). */
export const POOL_WARN_RATIO = 0.9;

export interface HeapHealth {
  readonly used: number | null;
  readonly max: number | null;
  readonly ratio: number | null;
  readonly tone: HealthTone;
}

export interface GcHealth {
  /** Total pause time in the range in ms. */
  readonly pauseMs: number | null;
  readonly maxPauseMs: number | null;
  /** Stop-the-world pauses of 1 s or more (GC events). */
  readonly longPauses: number | null;
  readonly tone: HealthTone;
}

export interface ThreadHealth {
  readonly live: number | null;
  readonly peak: number | null;
  readonly tone: HealthTone;
}

export interface CpuHealth {
  readonly ratio: number | null;
  readonly tone: HealthTone;
}

export interface PoolHealth {
  /** The pool's name (collected label). */
  readonly name: string;
  readonly active: number | null;
  readonly max: number | null;
  readonly waiting: number | null;
  readonly tone: HealthTone;
}

export interface InstanceHealth {
  readonly heap: HeapHealth;
  readonly gc: GcHealth;
  readonly threads: ThreadHealth;
  readonly cpu: CpuHealth;
  /** The busiest pool (waiting first, then the largest share in use); null without pools. */
  readonly pool: PoolHealth | null;
  /** Number of pools the instance reports. */
  readonly poolCount: number;
}

function latestOf(
  series: readonly MetricSeries[],
  metric: string,
  where?: (labels: Readonly<Record<string, string>>) => boolean,
): number | null {
  for (const one of series) {
    if (one.metric === metric && (where === undefined || where(one.labels))) {
      const value = latestValue(one.value);
      if (value !== null) {
        return value;
      }
    }
  }
  return null;
}

function firstLatest(series: readonly MetricSeries[], metrics: readonly string[]): number | null {
  for (const metric of metrics) {
    const value = latestOf(series, metric);
    if (value !== null) {
      return value;
    }
  }
  return null;
}

/** Sum of a counter's increases in the range (buckets with a value), or null without any. */
function sumOf(series: readonly MetricSeries[], metric: string): number | null {
  let total: number | null = null;
  for (const one of series) {
    if (one.metric !== metric) {
      continue;
    }
    for (const value of one.value) {
      if (typeof value === 'number' && Number.isFinite(value)) {
        total = (total ?? 0) + value;
      }
    }
  }
  return total;
}

function ratioTone(ratio: number | null, warn: number, critical: number): HealthTone {
  if (ratio === null) {
    return 'none';
  }
  return ratio >= critical ? 'critical' : ratio >= warn ? 'warn' : 'ok';
}

/**
 * The health figures of an answer of the metrics tab and the GC event summary of the same range
 * (null when it is not loaded or not readable: the GC pause then comes from the pause counters).
 */
export function instanceHealth(
  metrics: InstanceMetrics | null | undefined,
  gc: GcEventSummary | null | undefined,
): InstanceHealth {
  const series = metrics?.series ?? [];
  const heapUsed = latestOf(series, 'jvm_memory_used_bytes', (l) => l.area === 'heap');
  const heapMaxRaw = latestOf(series, 'jvm_memory_max_bytes', (l) => l.area === 'heap');
  const heapMax = heapMaxRaw !== null && heapMaxRaw > 0 ? heapMaxRaw : null;
  const heapRatio = heapUsed !== null && heapMax !== null ? heapUsed / heapMax : null;

  const pauseSeconds = sumOf(series, 'jvm_gc_pause_seconds_total');
  const gcHealth: GcHealth =
    gc !== null && gc !== undefined
      ? {
          pauseMs: gc.pause_ms,
          maxPauseMs: gc.events > 0 ? gc.max_pause_ms : null,
          longPauses: gc.long_pauses,
          tone: gc.long_pauses > 0 ? 'warn' : 'ok',
        }
      : {
          pauseMs: pauseSeconds === null ? null : pauseSeconds * 1000,
          maxPauseMs: null,
          longPauses: null,
          tone: pauseSeconds === null ? 'none' : 'ok',
        };

  const live = latestOf(series, 'jvm_threads_live');
  const peak = latestOf(series, 'jvm_threads_peak');
  const cpu = firstLatest(series, ['process_cpu_usage_ratio', 'process_cpu_usage']);

  const pools = new Map<
    string,
    { active: number | null; max: number | null; waiting: number | null }
  >();
  for (const one of series) {
    const key =
      one.metric === 'jdbc_pool_active'
        ? 'active'
        : one.metric === 'jdbc_pool_max'
          ? 'max'
          : one.metric === 'jdbc_pool_waiting'
            ? 'waiting'
            : null;
    if (key === null) {
      continue;
    }
    const name = one.labels.pool ?? '';
    const pool = pools.get(name) ?? { active: null, max: null, waiting: null };
    pool[key] = latestValue(one.value);
    pools.set(name, pool);
  }
  let busiest: PoolHealth | null = null;
  const score = (pool: PoolHealth): [number, number] => [
    pool.waiting ?? 0,
    pool.active !== null && pool.max !== null && pool.max > 0 ? pool.active / pool.max : 0,
  ];
  for (const [name, figures] of pools) {
    const max = figures.max !== null && figures.max > 0 ? figures.max : null;
    const ratio = figures.active !== null && max !== null ? figures.active / max : null;
    const waiting = figures.waiting;
    const busy = ratio !== null && ratio >= POOL_WARN_RATIO;
    const queued = waiting !== null && waiting > 0;
    const tone: HealthTone =
      busy && queued ? 'critical' : busy || queued ? 'warn' : ratio === null ? 'none' : 'ok';
    const pool: PoolHealth = { name, active: figures.active, max, waiting, tone };
    if (busiest === null) {
      busiest = pool;
      continue;
    }
    const [aw, ar] = score(pool);
    const [bw, br] = score(busiest);
    if (aw > bw || (aw === bw && ar > br)) {
      busiest = pool;
    }
  }

  return {
    heap: {
      used: heapUsed,
      max: heapMax,
      ratio: heapRatio,
      tone: ratioTone(heapRatio, HEAP_WARN_RATIO, HEAP_CRITICAL_RATIO),
    },
    gc: gcHealth,
    threads: { live, peak, tone: live === null ? 'none' : 'ok' },
    cpu: { ratio: cpu, tone: ratioTone(cpu, CPU_WARN_RATIO, CPU_CRITICAL_RATIO) },
    pool: busiest,
    poolCount: pools.size,
  };
}
