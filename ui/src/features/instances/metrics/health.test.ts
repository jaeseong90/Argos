// SPDX-License-Identifier: Apache-2.0
//
// The health strip's figures (functional UX of the instance screen, ADR-0010 C-283): latest heap
// use against its maximum, GC pause of the range (GC event summary, else the pause counters),
// threads, process CPU and the busiest pool, with their tones; a figure the instance does not
// report stays null (D-23), never 0.
import { describe, expect, it } from 'vitest';

import { FROM, grid, metricName, metricsBody, series } from '../testing/fixtures';

import { instanceHealth } from './health';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U08' };
export const REQ_MISSING = { type: 'req', description: 'D-23' };

const ts = grid(FROM, 3);
const heapUsed = metricName('jvm_memory_used_bytes', { area: 'heap' });
const heapMax = metricName('jvm_memory_max_bytes', { area: 'heap' });
const live = metricName('jvm_threads_live');
const peak = metricName('jvm_threads_peak');
const cpu = metricName('process_cpu_usage_ratio');
const pause = metricName('jvm_gc_pause_seconds_total', { gc: 'G1 Young' }, 'counter');
const pool = (metric: string, name: string) => metricName(metric, { pool: name });

describe('instance health strip (O-01 functional UX)', () => {
  it('T-UI-097k reads the latest heap, threads, CPU and the busiest pool with their tones', () => {
    const health = instanceHealth(
      metricsBody(ts, [
        series(heapUsed, ts, [1_000, 3_900, null]),
        series(heapMax, ts, [4_000, 4_000, 4_000]),
        series(live, ts, [180, 182, 181]),
        series(peak, ts, [190, 190, 190]),
        series(cpu, ts, [0.2, 0.83, null]),
        series(pause, ts, [0.1, 0.2, 0.05]),
        series(pool('jdbc_pool_active', 'orders'), ts, [3, 4, 5]),
        series(pool('jdbc_pool_max', 'orders'), ts, [20, 20, 20]),
        series(pool('jdbc_pool_waiting', 'orders'), ts, [0, 0, 0]),
        series(pool('jdbc_pool_active', 'billing'), ts, [9, 10, 10]),
        series(pool('jdbc_pool_max', 'billing'), ts, [10, 10, 10]),
        series(pool('jdbc_pool_waiting', 'billing'), ts, [0, 2, 3]),
      ]),
      null,
    );
    expect(health.heap).toEqual({ used: 3_900, max: 4_000, ratio: 0.975, tone: 'critical' });
    expect(health.threads).toEqual({ live: 181, peak: 190, tone: 'ok' });
    expect(health.cpu).toEqual({ ratio: 0.83, tone: 'warn' });
    // Without the GC event summary the pause comes from the counters of the range.
    expect(health.gc.pauseMs).toBeCloseTo(350);
    expect(health.gc.maxPauseMs).toBeNull();
    // Waiting requests first: billing (3 waiting, all 10 in use) is the busiest of two pools.
    expect(health.pool).toEqual({
      name: 'billing',
      active: 10,
      max: 10,
      waiting: 3,
      tone: 'critical',
    });
    expect(health.poolCount).toBe(2);
  });

  it('T-UI-097k takes the GC pause from the event summary and warns about long pauses', () => {
    const health = instanceHealth(metricsBody(ts, [series(pause, ts, [0.1, 0.2, 0.05])]), {
      events: 12,
      long_pauses: 1,
      max_pause_ms: 1_300,
      pause_ms: 2_400,
      reclaimed_bytes: 1_000_000,
    });
    expect(health.gc).toEqual({ pauseMs: 2_400, maxPauseMs: 1_300, longPauses: 1, tone: 'warn' });
  });

  it('T-UI-007 keeps every figure the instance does not report null, never 0', () => {
    const health = instanceHealth(metricsBody(ts, [series(heapUsed, ts, [null, null, 10])]), null);
    expect(health.heap).toEqual({ used: 10, max: null, ratio: null, tone: 'none' });
    expect(health.threads).toEqual({ live: null, peak: null, tone: 'none' });
    expect(health.cpu).toEqual({ ratio: null, tone: 'none' });
    expect(health.gc).toEqual({ pauseMs: null, maxPauseMs: null, longPauses: null, tone: 'none' });
    expect(health.pool).toBeNull();
    expect(instanceHealth(null, null).heap.used).toBeNull();
  });
});
