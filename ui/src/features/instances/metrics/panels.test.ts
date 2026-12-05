// SPDX-License-Identifier: Apache-2.0
//
// Instance chart model (05 §2.7-2, WO-37): the discovered names of docs/10 §11 map onto the panels
// (heap by area, memory pools, GC per collector, threads with virtual threads, classes, CPU with
// the container limit, FD, Tomcat threads and connections per connector, pools, system memory,
// disk, network) keyed by the stored series name; a panel without reported series is "Not
// measured" with no lines; null buckets stay null (D-23); the 7-day baseline moves the earlier
// window onto the current grid. C-277 (3): no axis mixes scales more than 20× apart (limits as
// text), legend values where lines overlap, network counters as bytes per second.
import { describe, expect, it } from 'vitest';

import type { MetricName } from '../../../api/instances';
import { grid, metricName, metricsBody, series } from '../testing/fixtures';

import {
  agentNames,
  BASELINE_OFFSET_MS,
  buildPanels,
  chartNames,
  counterRates,
  limitFits,
  MAX_DRAWN_POOLS,
  MAX_SCALE_RATIO,
  PANELS,
  seriesSummary,
  shiftBaseline,
  type LimitKind,
  type PanelId,
  type PanelModel,
  type SeriesLabelKind,
} from './panels';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U08' };
export const REQ_MISSING = { type: 'req', description: 'D-23' };

const FROM = Date.parse('2026-11-20T11:00:00.000Z');
const label = (kind: SeriesLabelKind, name: string): string => `${kind}:${name}`;

const heapUsed = metricName('jvm_memory_used_bytes', { area: 'heap' });
const heapMax = metricName('jvm_memory_max_bytes', { area: 'heap' });
const gcYoung = metricName(
  'jvm_gc_collection_count_total',
  { gc: 'g1', gc_type: 'young' },
  'counter',
);
const gcPause = metricName('jvm_gc_pause_seconds_total', { gc: 'g1' }, 'counter');
const vtStarted = metricName('jvm_threads_virtual_started_total', {}, 'counter');
const live = metricName('jvm_threads_live');
const tomcat = metricName('tomcat_threads_busy', { connector: 'http-nio-8080' });
const pool = metricName('jdbc_pool_active', { pool: 'HikariPool-1' });
const cpu = metricName('process_cpu_usage_ratio');
const cpuLimit = metricName('container_cpu_limit_cores');
const dropped = metricName('argos_agent_dropped_total', { queue: 'tx' }, 'counter');
const other = metricName('http_server_requests');

describe('chartNames and agentNames', () => {
  it('requests the panel series and the container CPU limit, not unrelated or agent series', () => {
    const names = chartNames([heapUsed, other, cpuLimit, dropped, pool]);
    expect(names).toEqual([heapUsed.name, cpuLimit.name, pool.name]);
    expect(agentNames([heapUsed, dropped, other])).toEqual([dropped.name]);
  });

  it('covers every metric group of 05 §2.7-2', () => {
    expect(PANELS.map((p) => p.id)).toEqual([
      'heap',
      'memory-pools',
      'gc-count',
      'gc-pause',
      'threads',
      'classes',
      'cpu',
      'fd',
      'tomcat-threads',
      'tomcat-connections',
      'jdbc-pools',
      'system-memory',
      'disk',
      'network',
    ]);
  });
});

describe('buildPanels', () => {
  const ts = grid(FROM, 3);
  const reported = [
    heapUsed,
    heapMax,
    gcYoung,
    gcPause,
    vtStarted,
    live,
    tomcat,
    pool,
    cpu,
    cpuLimit,
  ];
  const answer = {
    data: metricsBody(ts, [
      series(heapUsed, ts, [100, null, 300]),
      series(heapMax, ts, [1000, 1000, 1000]),
      series(gcYoung, ts, [0, 2, 1]),
      series(gcPause, ts, [0, 0.02, 0.01]),
      series(live, ts, [40, 41, 42]),
      series(vtStarted, ts, [5, 0, 7]),
      series(tomcat, ts, [3, 4, 5]),
      series(pool, ts, [1, 2, 3]),
      series(cpu, ts, [0.1, 0.2, 0.3]),
      series(cpuLimit, ts, [1.5, 1.5, null]),
    ]),
    meta: { request_id: 'r', generated_at: '2026-11-20T12:00:00.000Z' },
  };

  it('maps series onto panels keyed by stored name with label parts and units', () => {
    const panels = buildPanels(reported, answer, label);
    const heap = panels.find((p) => p.id === 'heap');
    expect(heap?.series.map((s) => s.key)).toEqual([heapUsed.name, heapMax.name]);
    expect(heap?.series.map((s) => s.label)).toEqual(['memoryUsed:heap', 'memoryMax:heap']);
    expect(heap?.series[0]?.unit).toBe('bytes');
    const gc = panels.find((p) => p.id === 'gc-count');
    expect(gc?.series[0]?.label).toBe('gcCount:g1 young');
    expect(panels.find((p) => p.id === 'gc-pause')?.series[0]?.unit).toBe('seconds');
    const threads = panels.find((p) => p.id === 'threads');
    expect(threads?.series.map((s) => s.label)).toEqual(['threadsLive:', 'threadsVirtualStarted:']);
    expect(panels.find((p) => p.id === 'tomcat-threads')?.series[0]?.label).toBe(
      'tomcatBusy:http-nio-8080',
    );
    expect(panels.find((p) => p.id === 'jdbc-pools')?.series[0]?.label).toBe(
      'jdbcActive:HikariPool-1',
    );
  });

  it('T-UI-007 keeps null buckets null, never 0', () => {
    const heap = buildPanels(reported, answer, label).find((p) => p.id === 'heap');
    expect(heap?.series[0]?.values).toEqual([100, null, 300]);
    expect(seriesSummary(heap?.series ?? [])).toBe(
      JSON.stringify({ [heapUsed.name]: { n: 2, sum: 400 }, [heapMax.name]: { n: 3, sum: 3000 } }),
    );
  });

  it('marks panels without reported series "Not measured" and draws no line for them', () => {
    const panels = buildPanels(reported, answer, label);
    const fd = panels.find((p) => p.id === 'fd');
    expect(fd?.notes).toEqual(['notMeasured']);
    expect(fd?.series).toEqual([]);
    expect(panels.find((p) => p.id === 'heap')?.notes).toEqual([]);
  });

  it('notes the latest container CPU limit under the CPU panel', () => {
    const cpuPanel = buildPanels(reported, answer, label).find((p) => p.id === 'cpu');
    expect(cpuPanel?.notes).toEqual(['containerCpuLimit']);
    expect(cpuPanel?.cpuLimitCores).toBe(1.5);
    const without = buildPanels([cpu], answer, label).find((p) => p.id === 'cpu');
    expect(without?.series.map((s) => s.key)).toEqual([cpu.name]);
  });

  it('adds the 7-day baseline per series key', () => {
    const shifted = { [heapUsed.name]: [9, 8, 7] };
    const heap = buildPanels(reported, answer, label, shifted).find((p) => p.id === 'heap');
    expect(heap?.baseline).toEqual({ offset: '7d', values: { [heapUsed.name]: [9, 8, 7] } });
    const fd = buildPanels(reported, answer, label, shifted).find((p) => p.id === 'fd');
    expect(fd?.baseline).toBeNull();
  });
});

describe('limits as dashed companions, at most 8 memory pools (ADR-0010 C-271)', () => {
  const ts = grid(FROM, 2);
  const poolNames = Array.from({ length: 10 }, (_, index) => `Pool ${String(index)}`);
  const used = poolNames.map((pool) => metricName('jvm_memory_pool_used_bytes', { pool }));
  const max = poolNames.map((pool) => metricName('jvm_memory_pool_max_bytes', { pool }));
  const nonheapUsed = metricName('jvm_memory_used_bytes', { area: 'nonheap' });
  const nonheapMax = metricName('jvm_memory_max_bytes', { area: 'nonheap' });
  const heapMaxAll = metricName('jvm_memory_max_bytes', { area: 'heap' });
  const answer = {
    // The server lists names in name order: every maximum before every "used".
    data: metricsBody(ts, [
      ...max.map((name, index) => series(name, ts, [1000, index === 9 ? -1 : 1000])),
      ...used.map((name, index) => series(name, ts, [index * 10, index * 10])),
      series(heapMaxAll, ts, [4000, 4000]),
      series(nonheapMax, ts, [-1, -1]),
      series(heapUsed, ts, [100, 200]),
      series(nonheapUsed, ts, [50, 60]),
    ]),
    meta: { request_id: 'r', generated_at: '2026-11-20T12:00:00.000Z' },
  };
  const reported = [...used, ...max, heapUsed, heapMaxAll, nonheapUsed, nonheapMax];

  it('draws each used line followed by its maximum, same colour, largest use first', () => {
    const heap = buildPanels(reported, answer, label).find((p) => p.id === 'heap');
    // Every series stays in the values summary; the chart pairs them.
    expect(heap?.series).toHaveLength(4);
    expect(heap?.chart.map((s) => s.key)).toEqual([
      heapUsed.name,
      heapMaxAll.name,
      nonheapUsed.name,
    ]);
    expect(heap?.chart[1]).toMatchObject({ companionOf: heapUsed.name, colorToken: 'series-1' });
    expect(heap?.chart[0]?.colorToken).toBe('series-1');
    expect(heap?.chart[2]?.colorToken).toBe('series-2');
    // A maximum that is never positive (unbounded, -1) is not drawn.
    expect(heap?.chart.some((s) => s.key === nonheapMax.name)).toBe(false);
    expect(heap?.companion).toBe('max');
  });

  it('keeps the 5 pools with the largest use and notes the others', () => {
    const pools = buildPanels(reported, answer, label).find((p) => p.id === 'memory-pools');
    expect(pools?.series).toHaveLength(20);
    const drawnUsed = pools?.chart.filter((s) => s.companionOf === undefined) ?? [];
    expect(drawnUsed).toHaveLength(MAX_DRAWN_POOLS);
    expect(drawnUsed[0]?.key).toBe(used[9]?.name);
    expect(drawnUsed.map((s) => s.colorToken)).toEqual([
      'series-1',
      'series-2',
      'series-3',
      'series-4',
      'series-5',
    ]);
    // Pool 9 has no positive maximum: 5 used lines and 4 companions; 5 pools left out.
    expect(pools?.chart).toHaveLength(9);
    expect(pools?.omitted).toBe(5);
    expect(pools?.notes).toEqual(['morePools']);
  });

  it('T-UI-097h draws panels without limits as answered, with the latest value in the legend (O-04)', () => {
    const threads = buildPanels(
      [live],
      {
        data: metricsBody(ts, [series(live, ts, [1, 2])]),
        meta: answer.meta,
      },
      label,
    ).find((p) => p.id === 'threads');
    expect(threads?.chart).toEqual(
      threads?.series.map((one) => ({ ...one, colorToken: 'series-1', legendValue: 2 })),
    );
    expect(threads?.companion).toBeNull();
    expect(threads?.omitted).toBe(0);
    // Every panel of the instance screen shows its lines' latest values (no hover needed).
    for (const def of PANELS) {
      expect(def.legendValues, def.id).toBe(true);
    }
  });
});

describe('C-277 (3) one scale per axis: limits as text, legend values, Tomcat split, rates', () => {
  const ts = grid(FROM, 3);
  const meta = { request_id: 'r', generated_at: '2026-11-20T12:00:00.000Z' };
  const limitText = (kind: LimitKind): string => `limit:${kind}`;
  type Row = readonly [MetricName, readonly (number | null)[]];
  /** Panels of an answer with these rows, every row also reported. */
  function build(rows: readonly Row[], baseline: Record<string, (number | null)[]> | null = null) {
    return buildPanels(
      rows.map(([name]) => name),
      {
        data: metricsBody(
          ts,
          rows.map(([name, values]) => series(name, ts, values)),
        ),
        meta,
      },
      label,
      baseline,
      limitText,
    );
  }
  function panel(panels: readonly PanelModel[], id: PanelId): PanelModel {
    const found = panels.find((p) => p.id === id);
    if (found === undefined) {
      throw new Error(`no panel ${id}`);
    }
    return found;
  }
  const http = (metric: string) => metricName(metric, { connector: 'http-nio-8080' });
  const ajp = (metric: string) => metricName(metric, { connector: 'ajp-nio-8009' });
  const pool = (metric: string) => metricName(metric, { pool: 'HikariPool-1' });

  it('compares a limit with 20 times the largest value it bounds in the window', () => {
    expect(MAX_SCALE_RATIO).toBe(20);
    expect(
      limitFits(
        [200, 200],
        [
          [0, 10],
          [3, 1],
        ],
      ),
    ).toBe(true);
    expect(limitFits([200, 201], [[0, 10]])).toBe(false);
    expect(limitFits([10], [[0], [null]])).toBe(false);
    expect(limitFits([null], [[1]])).toBe(false);
  });

  it('splits Tomcat: threads keep the maximum as a dashed line within 20x, connections write 8,192 as text', () => {
    // The answer lists names in name order: every connector's busy threads before its current.
    const panels = build([
      [http('tomcat_connections_current'), [12, 15, 11]],
      [http('tomcat_connections_max'), [8192, 8192, 8192]],
      [ajp('tomcat_threads_busy'), [0, 0, 0]],
      [http('tomcat_threads_busy'), [0, 2, 1]],
      [ajp('tomcat_threads_current'), [2, 2, 2]],
      [http('tomcat_threads_current'), [10, 10, 10]],
      [ajp('tomcat_threads_max'), [200, 200, 200]],
      [http('tomcat_threads_max'), [200, 200, 200]],
    ]);
    const threads = panel(panels, 'tomcat-threads');
    expect(threads.series).toHaveLength(6);
    // Per connector (answer order), current before busy; the anchor carries the maximum.
    expect(threads.chart.map((s) => [s.key, s.legendValue, s.colorToken])).toEqual([
      [ajp('tomcat_threads_current').name, 2, 'series-1'],
      [ajp('tomcat_threads_busy').name, 0, 'series-2'],
      [http('tomcat_threads_current').name, 10, 'series-3'],
      [http('tomcat_threads_busy').name, 1, 'series-4'],
      [http('tomcat_threads_max').name, undefined, 'series-3'],
    ]);
    // 200 next to 10 threads fits (20x); next to 2 it would flatten the lines: text.
    expect(threads.chart[4]?.companionOf).toBe(http('tomcat_threads_current').name);
    expect(threads.chart[0]?.limitNote).toEqual({ label: 'limit:max', value: 200 });
    expect(threads.chart[2]?.limitNote).toBeUndefined();
    expect(threads.companion).toBe('max');

    const connections = panel(panels, 'tomcat-connections');
    expect(connections.series.map((s) => s.key)).toEqual([
      http('tomcat_connections_current').name,
      http('tomcat_connections_max').name,
    ]);
    expect(connections.chart).toHaveLength(1);
    expect(connections.chart[0]).toMatchObject({
      key: http('tomcat_connections_current').name,
      legendValue: 11,
      limitNote: { label: 'limit:max', value: 8192 },
    });
    expect(connections.companion).toBeNull();
  });

  it('draws open file descriptors with the limit as text, also when it is small', () => {
    const open = metricName('process_open_fds');
    const max = metricName('process_max_fds');
    const fd = panel(
      build([
        [max, [524_288, 524_288, 524_288]],
        [open, [300, null, 312]],
      ]),
      'fd',
    );
    expect(fd.chart).toEqual([
      {
        key: open.name,
        label: 'fdOpen:',
        unit: 'count',
        values: [300, null, 312],
        colorToken: 'series-1',
        legendValue: 312,
        limitNote: { label: 'limit:limit', value: 524_288 },
      },
    ]);
    const small = panel(
      build([
        [max, [1024, 1024, 1024]],
        [open, [300, 300, 300]],
      ]),
      'fd',
    );
    expect(small.chart.map((s) => s.key)).toEqual([open.name]);
    expect(small.chart[0]?.limitNote?.value).toBe(1024);
  });

  it('draws pool size dashed in its own colour next to idle, with the latest values in the legend', () => {
    const active = pool('jdbc_pool_active');
    const idle = pool('jdbc_pool_idle');
    const size = pool('jdbc_pool_max');
    const waiting = pool('jdbc_pool_waiting');
    // The testbed's quiet pool: size = idle = 10, active = waiting = 0.
    const quiet = panel(
      build([
        [active, [0, 0, 0]],
        [idle, [10, 10, 10]],
        [size, [10, 10, 10]],
        [waiting, [0, 0, 0]],
      ]),
      'jdbc-pools',
    );
    expect(quiet.chart.map((s) => [s.key, s.legendValue, s.colorToken, s.dash ?? false])).toEqual([
      [active.name, 0, 'series-1', false],
      [waiting.name, 0, 'series-2', false],
      [idle.name, 10, 'series-3', false],
      [size.name, 10, 'series-4', true],
    ]);
    expect(quiet.chart.some((s) => s.companionOf !== undefined)).toBe(false);
    expect(quiet.companion).toBeNull();
    // A pool of 100 that uses 2: the size is text after "active", not a line.
    const large = panel(
      build([
        [active, [0, 1, 2]],
        [idle, [2, 1, 0]],
        [size, [100, 100, 100]],
        [waiting, [0, 0, 0]],
      ]),
      'jdbc-pools',
    );
    expect(large.chart.map((s) => s.key)).toEqual([active.name, waiting.name, idle.name]);
    expect(large.chart[0]?.limitNote).toEqual({ label: 'limit:size', value: 100 });
  });

  it('T-UI-089d draws the interval maxima of C-279 (7): HTTP requests in progress on the Tomcat threads panel, connections in use per pool next to active, and the pool size compared with them under 20x', () => {
    const active = pool('jdbc_pool_active');
    const activeMax = pool('jdbc_pool_active_max');
    const size = pool('jdbc_pool_max');
    const inflight = metricName('argos_http_inflight_max');
    const busy = http('tomcat_threads_busy');
    const panels = build([
      [active, [0, 0, 0]],
      [activeMax, [6, 3, 1]],
      [size, [100, 100, 100]],
      [busy, [1, 2, 1]],
      [inflight, [9, 4, 2]],
    ]);
    const pools = panel(panels, 'jdbc-pools');
    // The sampled active count is 0, but the size (100) is within 20x of the interval maximum (6):
    // it is drawn as its own dashed line instead of text.
    expect(pools.chart.map((s) => [s.key, s.dash ?? false])).toEqual([
      [active.name, false],
      [activeMax.name, false],
      [size.name, true],
    ]);
    expect(pools.chart[1]?.label).toBe('jdbcActiveMax:HikariPool-1');
    const threads = panel(panels, 'tomcat-threads');
    expect(threads.chart.map((s) => s.key)).toContain(inflight.name);
    expect(threads.series.find((s) => s.key === inflight.name)?.label).toBe('httpInflightMax:');
    expect(chartNames([inflight, activeMax])).toEqual([inflight.name, activeMax.name]);
  });

  it('writes a heap maximum above 20x the use as text instead of a companion line', () => {
    const panels = build([
      [heapMax, [4000, 4000, 4000]],
      [heapUsed, [100, 150, 150]],
    ]);
    const heap = panel(panels, 'heap');
    expect(heap.chart).toHaveLength(1);
    expect(heap.chart[0]?.limitNote).toEqual({ label: 'limit:max', value: 4000 });
    // Every panel's legend carries the latest value (O-04).
    expect(heap.chart[0]?.legendValue).toBe(150);
    expect(heap.companion).toBeNull();
  });

  it('turns counter increases into per-second rates over the bucket length; null buckets stay null', () => {
    const minute = [0, 60_000, 120_000, 180_000];
    expect(counterRates([600, null, 1200, 60], minute)).toEqual([10, null, 20, 1]);
    // Uneven buckets: each over its own length, the last over the one before it.
    expect(counterRates([100, 600, 60], [0, 10_000, 70_000])).toEqual([10, 10, 1]);
    // One bucket: its length is unknown.
    expect(counterRates([500], [0])).toEqual([null]);
    expect(counterRates([Number.NaN, undefined], [0, 1000])).toEqual([null, null]);
  });

  it('draws the network in bytes per second and keeps the increases in the values summary', () => {
    const rx = metricName('system_network_receive_bytes_total', { iface: 'eth0' }, 'counter');
    const network = panel(
      build([[rx, [6_000_000, null, 12_000_000]]], { [rx.name]: [600, 1200, null] }),
      'network',
    );
    // The legend's latest value is the latest rate (O-04).
    expect(network.chart).toEqual([
      {
        key: rx.name,
        label: 'networkReceive:eth0',
        unit: 'bytesPerSecond',
        values: [100_000, null, 200_000],
        colorToken: 'series-1',
        legendValue: 200_000,
      },
    ]);
    expect(network.series[0]).toMatchObject({
      unit: 'bytes',
      values: [6_000_000, null, 12_000_000],
    });
    expect(seriesSummary(network.series)).toBe(
      JSON.stringify({ [rx.name]: { n: 2, sum: 18_000_000 } }),
    );
    expect(network.baseline?.values).toEqual({ [rx.name]: [10, 20, null] });
  });
});

describe('shiftBaseline', () => {
  it('moves the window 7 days earlier onto the current grid; missing buckets stay null', () => {
    const current = grid(FROM, 3).map((t) => Date.parse(t));
    const earlierTs = grid(FROM - BASELINE_OFFSET_MS, 2);
    const baseline = metricsBody(earlierTs, [series(heapUsed, earlierTs, [11, null])]);
    expect(BASELINE_OFFSET_MS).toBe(7 * 24 * 3600 * 1000);
    expect(shiftBaseline(current, baseline, BASELINE_OFFSET_MS)).toEqual({
      [heapUsed.name]: [11, null, null],
    });
    expect(shiftBaseline(current, null, BASELINE_OFFSET_MS)).toEqual({});
  });
});
