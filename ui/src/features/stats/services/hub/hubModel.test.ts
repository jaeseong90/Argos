// SPDX-License-Identifier: Apache-2.0
//
// T-UI-050: the service hub's pure model (docs/15 §9.13, ADR-0010 C-265 (1)): time composition from
// the two ratios only ("rest" = 1 − both, nothing invented), version order and change, the header
// version, the latency histogram of XLog points (exact and sampled: a sampled normal point stands
// for N requests, errors and slow points for one), the dependencies (a time share only where it is
// exact) and the links in the XLog URL schema that the explorer reads.
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../../api/untrusted';
import type { ChartMarker } from '../../../../charts/chartModel';
import { parseUrl, XLogQ, CommonQ } from '../../../../state/urlState';
import { activeStateHref, exploreHref } from '../../common/links';
import { breakdown, serviceRow, sqlRow } from '../../testing/fixtures';

import { representativeRequests } from './hubData';
import {
  apdexTone,
  compositionWidths,
  databaseDependencies,
  errorRateTone,
  headerVersion,
  histogramPosition,
  hostDependencies,
  hubSqlRows,
  latencyHistogram,
  nearP50,
  histogramBounds,
  histogramTicks,
  niceCeil,
  niceFloor,
  requestRate,
  samplingWeight,
  serviceRowOf,
  shareMs,
  timeComposition,
  versionComparison,
} from './hubModel';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U05' };

function deploy(id: string, ts: number, version: string | null): ChartMarker {
  return { id, ts, type: 'deploy', title: null, version, severity: null };
}

describe('T-UI-050 hub signals and composition', () => {
  it('T-UI-050 tones the error rate and Apdex only when they signal a problem', () => {
    expect(errorRateTone(null)).toBe('neutral');
    expect(errorRateTone(0.009)).toBe('neutral');
    expect(errorRateTone(0.01)).toBe('warn');
    expect(errorRateTone(0.05)).toBe('down');
    expect(apdexTone(null)).toBe('neutral');
    expect(apdexTone(0.85)).toBe('neutral');
    expect(apdexTone(0.84)).toBe('warn');
    expect(apdexTone(0.69)).toBe('down');
  });

  it('T-UI-050 finds the service row without a version and the request rate of the range', () => {
    const rows = [serviceRow({ service_id: '12' }), serviceRow(), serviceRow({ version_id: '41' })];
    expect(serviceRowOf(rows, '11')).toBe(rows[1]);
    expect(serviceRowOf(rows, '99')).toBeNull();
    expect(serviceRowOf(null, '11')).toBeNull();
    expect(requestRate(3600, { from: 0, to: 3_600_000 })).toBe(1);
    expect(requestRate(null, { from: 0, to: 1000 })).toBeNull();
  });

  it('T-UI-050 splits the average request into SQL, external and rest = 1 − both', () => {
    const composition = timeComposition(serviceRow({ sql_time_ratio: 0.4, ext_time_ratio: 0.1 }));
    expect(composition).toMatchObject({ sql: 0.4, ext: 0.1, avgMs: 120, overlap: false });
    expect(composition.rest).toBeCloseTo(0.5);
    expect(shareMs(composition.sql, composition.avgMs)).toBeCloseTo(48);
    const widths = compositionWidths(composition);
    expect(widths.sql).toBeCloseTo(40);
    expect(widths.ext).toBeCloseTo(10);
    expect(widths.rest).toBeCloseTo(50);
    // A missing ratio leaves the rest unknown: nothing is invented (no connection wait share).
    expect(timeComposition(serviceRow({ ext_time_ratio: null })).rest).toBeNull();
    expect(timeComposition(null)).toEqual({
      sql: null,
      ext: null,
      rest: null,
      avgMs: null,
      overlap: false,
    });
    // Overlapping asynchronous work: rest 0, widths scaled to 100 %.
    const overlap = timeComposition(serviceRow({ sql_time_ratio: 0.9, ext_time_ratio: 0.6 }));
    expect(overlap.rest).toBe(0);
    expect(overlap.overlap).toBe(true);
    expect(compositionWidths(overlap).sql).toBeCloseTo(60);
  });
});

describe('T-UI-050 versions and deploys', () => {
  it('T-UI-050 orders versions by deploy (not deployed first) and compares the newest', () => {
    const rows = [
      breakdown('42', '1.5.0', { count: 800, p95_ms: 310, errors: 8 }),
      breakdown('41', '1.4.0', { count: 400, p95_ms: 520, errors: 2 }),
      breakdown('43', '1.5.1', { count: 100, p95_ms: 620, errors: 10 }),
    ];
    const comparison = versionComparison(rows, [
      deploy('b', 3000, '1.5.1'),
      deploy('a', 1000, '1.5.0'),
      deploy('c', 5000, '1.5.0'),
    ]);
    expect(comparison.rows.map((row) => row.row.id)).toEqual(['41', '42', '43']);
    expect(comparison.rows.map((row) => row.deployedAt)).toEqual([null, 1000, 3000]);
    expect(comparison.rows.map((row) => row.newest)).toEqual([false, false, true]);
    expect(comparison.rows[2]?.errorRate).toBeCloseTo(0.1);
    expect(comparison.change?.p95).toBeCloseTo(620 / 310 - 1);
    expect(comparison.change?.errorRate).toBeCloseTo(0.1 - 0.01);
    // One version: nothing to compare, and it is not marked as the newest.
    const single = versionComparison([rows[0] ?? breakdown('1', null)], []);
    expect(single.change).toBeNull();
    expect(single.rows[0]?.newest).toBe(false);
  });

  it('T-UI-050 the header version is the newest deploy, else the only version', () => {
    const rows = [breakdown('41', '1.4.0'), breakdown('42', '1.5.0')];
    expect(headerVersion(rows, [deploy('a', 10, '1.5.0'), deploy('b', 20, '1.5.1')])).toEqual({
      version: '1.5.1',
      deployedAt: 20,
    });
    expect(headerVersion(rows, [])).toBeNull();
    expect(headerVersion([breakdown('41', '1.4.0')], [])).toEqual({
      version: '1.4.0',
      deployedAt: null,
    });
  });
});

describe('T-UI-050 latency histogram of XLog points', () => {
  it('T-UI-050 bounds the log axis with nice values under p1 and over p99', () => {
    expect(niceFloor(7)).toBe(5);
    expect(niceFloor(80)).toBe(50);
    expect(niceFloor(0.4)).toBe(1);
    expect(niceCeil(2600)).toBe(5000);
    expect(niceCeil(1040)).toBe(2000);
    expect(niceCeil(1000)).toBe(1000);
    // p1 12 ms, p99 2.5 s → 10 ms .. 5 s; a narrow spread still spans ×4.
    expect(histogramBounds(12, 2500)).toEqual({ minMs: 10, maxMs: 5000 });
    expect(histogramBounds(100, 100)).toEqual({ minMs: 100, maxMs: 500 });
    expect(histogramBounds(null, null)).toEqual({ minMs: 1, maxMs: 5 });
  });

  it('T-UI-050 counts exact points on log bins: bins, p50, p95, ≥ 1 s and errors per bin', () => {
    // 100 points: 1..100 ms × 10 → 10 ms .. 1000 ms; the last 5 failed.
    const elapsed = Array.from({ length: 100 }, (_, i) => (i + 1) * 10);
    const status = elapsed.map((_, i) => (i >= 95 ? 2 : i >= 90 ? 1 : 0));
    const histogram = latencyHistogram({ elapsed_ms: elapsed, status }, {}, 100_000);
    expect(histogram.points).toBe(100);
    expect(histogram.total).toBe(100);
    expect(histogram.sampled).toBe(false);
    expect(histogram.p50).toBe(500);
    expect(histogram.p95).toBe(950);
    // p1 = 10 ms, p99 = 990 ms → 10 ms .. 2 s on a log axis (990 × 1.05 rounds up to 2 s).
    expect(histogram.minMs).toBe(10);
    expect(histogram.maxMs).toBe(2000);
    expect(histogram.bins).toHaveLength(25);
    expect(histogram.bins.reduce((sum, bin) => sum + bin.count, 0)).toBe(100);
    expect(histogram.bins.reduce((sum, bin) => sum + bin.errors, 0)).toBe(5);
    expect(histogram.slowCount).toBe(1);
    expect(histogram.bins[0]?.fromMs).toBe(0);
    expect(histogram.bins.at(-1)?.fromMs).toBe(2000);
    expect(histogram.bins.at(-1)?.toMs).toBeNull();
    // Equal ratios: every regular bin is (2000/10)^(1/24) ≈ ×1.247 wider than the one before.
    const ratio = (histogram.bins[5]?.toMs ?? 0) / (histogram.bins[5]?.fromMs ?? 1);
    expect(ratio).toBeCloseTo(200 ** (1 / 24));
    // Many bins hold requests: no longer squeezed into the first two.
    expect(histogram.bins.filter((bin) => bin.count > 0).length).toBeGreaterThan(10);
    // Positions on the log axis: the bounds at 0 and 24/25, the middle (√(10·2000) ≈ 141 ms) half way.
    expect(histogramPosition(10, histogram)).toBe(0);
    expect(histogramPosition(2000, histogram)).toBeCloseTo((24 / 25) * 100);
    expect(histogramPosition(Math.sqrt(10 * 2000), histogram)).toBeCloseTo((12 / 25) * 100);
    // Six 1-2-5 values between the bounds: thinned to the decades.
    expect(histogramTicks(histogram)).toEqual([100, 1000]);
  });

  it('T-UI-050 a sampled normal point stands for N requests, errors and slow points for one', () => {
    expect(samplingWeight({ sampling: { applied: false }, total: 900 }, 300, 100)).toBe(1);
    expect(samplingWeight({ sampling: { applied: true }, total: 950 }, 300, 100)).toBe(10);
    // 10 normal points of 100 ms (weight 10 each) and 10 slow points of 2 s (weight 1 each).
    const elapsed = [
      ...Array.from({ length: 10 }, () => 100),
      ...Array.from({ length: 10 }, () => 2000),
    ];
    const status = [...Array.from({ length: 10 }, () => 0), ...Array.from({ length: 10 }, () => 1)];
    const histogram = latencyHistogram(
      { elapsed_ms: elapsed, status },
      { sampling: { applied: true }, total: 110, slow_threshold_ms: 1000 },
      11,
    );
    expect(histogram.sampled).toBe(true);
    expect(histogram.total).toBe(110);
    expect(histogram.slowCount).toBe(10);
    // 100 of 110 requests are fast: p50 is 100 ms, p95 is 2 s.
    expect(histogram.p50).toBe(100);
    expect(histogram.p95).toBe(2000);
    expect(histogram.slowThresholdMs).toBe(1000);
  });

  it('T-UI-050 has no percentiles without points and says when the answer was cut', () => {
    const empty = latencyHistogram({ elapsed_ms: [], status: [] }, { truncated: true }, 100);
    expect(empty.points).toBe(0);
    expect(empty.p50).toBeNull();
    expect(empty.truncated).toBe(true);
  });
});

describe('T-UI-050 SQL rows and dependencies', () => {
  const sqlRows = [
    sqlRow({ sql_id: '21', count: 1000, sum_ms: 5000, fetch_rows: 2000 }),
    sqlRow({
      sql_id: '21',
      count: 500,
      sum_ms: 1000,
      fetch_rows: 0,
      db: {
        db_id: '33',
        target: untrusted('jdbc:postgresql://replica:5432/shop'),
        host: untrusted('replica'),
        name: untrusted('shop-replica'),
        vendor: untrusted('postgresql'),
      },
    }),
    sqlRow({ sql_id: '22', count: 10, sum_ms: 20_000, errors: 0 }),
  ];

  it('T-UI-050 joins the service statements with the app-wide figures of the SQL list', () => {
    const rows = hubSqlRows(
      [breakdown('21', 'SELECT 1', { count: 40, share: 0.8 }), breakdown('99', 'SELECT 2')],
      sqlRows,
    );
    expect(rows[0]).toMatchObject({ id: '21', count: 40, share: 0.8, moreDbs: 1 });
    expect(rows[0]?.db?.db_id).toBe('31');
    expect(rows[0]?.avgMs).toBe(4);
    expect(rows[0]?.rowsPerExec).toBeCloseTo(2000 / 1500);
    // Not in the SQL list: the figures are missing, never 0.
    expect(rows[1]).toMatchObject({ db: null, avgMs: null, rowsPerExec: null, moreDbs: 0 });
  });

  it('T-UI-050 groups databases; a time share only for the only database', () => {
    const top = [breakdown('21', 'SELECT 1'), breakdown('22', 'UPDATE 2')];
    const databases = databaseDependencies(top, sqlRows, 0.4);
    expect(databases.map((db) => [db.dbId, db.statements, db.timeShare])).toEqual([
      ['31', 2, null],
      ['33', 1, null],
    ]);
    // The errors of its statements (3 of 1,010 executions: 0.3 %, no colour) and the slowest
    // average (2 s) are the problem badges.
    expect(databases[0]?.flags).toEqual([
      { kind: 'errors', count: 3, rate: 3 / 1010, tone: 'neutral' },
      { kind: 'slowSql', avgMs: 2000 },
    ]);
    // The tone follows the error rate, not the count: 60 failures of 1,000 executions is 6 %.
    const failing = databaseDependencies(
      [breakdown('21', 'SELECT 1')],
      [sqlRow({ sql_id: '21', count: 1000, sum_ms: 5000, errors: 60 })],
      null,
    );
    expect(failing[0]?.flags[0]).toEqual({ kind: 'errors', count: 60, rate: 0.06, tone: 'down' });
    const only = databaseDependencies([breakdown('22', 'UPDATE 2')], sqlRows, 0.4);
    expect(only[0]?.timeShare).toBe(0.4);
    expect(databaseDependencies(top, null, 0.4)).toEqual([]);
  });

  it('T-UI-050 hosts carry the error rate and slow average badges', () => {
    const hosts = hostDependencies(
      [
        breakdown('51', 'pay:443', { count: 100, errors: 6, avg_ms: 1200 }),
        breakdown('52', 'mail:25', { count: 100, errors: 0, avg_ms: 30 }),
      ],
      0.1,
    );
    expect(hosts[0]?.flags).toEqual([
      // The failed calls with the rate, like a database's errors (round 4 review).
      { kind: 'errorRate', rate: 0.06, count: 6, tone: 'down' },
      { kind: 'slowCalls', avgMs: 1200 },
    ]);
    expect(hosts[1]?.flags).toEqual([]);
    expect(hosts.map((host) => host.timeShare)).toEqual([null, null]);
    expect(hostDependencies([breakdown('51', 'pay:443')], 0.1)[0]?.timeShare).toBe(0.1);
  });
});

describe('T-UI-050 links and searches', () => {
  it('T-UI-050 the explorer link uses the XLog URL schema: f.service, f.elapsed_ms.gte, time, kind', () => {
    const href = exploreHref(1, { time: { kind: 'relative', range: '1h' }, kind: 'BATCH' }, '11', {
      minMs: 1000,
    });
    expect(href.startsWith('/apps/1/explore?')).toBe(true);
    const state = parseUrl(XLogQ, href.split('?')[1] ?? '').state;
    expect(state.filters).toEqual([
      { field: 'service', op: 'eq', value: '11' },
      { field: 'elapsed_ms', op: 'gte', value: '1000' },
    ]);
    expect(state.time).toEqual({ kind: 'relative', range: '1h' });
    expect(state.kind).toBe('BATCH');
    const windowed = exploreHref(1, { live: true }, '11', {
      time: { kind: 'absolute', from: 1000, to: 2000 },
    });
    const windowState = parseUrl(XLogQ, windowed.split('?')[1] ?? '').state;
    expect(windowState.time).toEqual({ kind: 'absolute', from: 1000, to: 2000 });
    expect(windowState.live).toBe(false);
    expect(windowState.filters).toEqual([{ field: 'service', op: 'eq', value: '11' }]);
  });

  it('T-UI-050 the active link filters to state SQL', () => {
    const href = activeStateHref(1, { kind: 'ALL' }, 'SQL');
    expect(href.startsWith('/apps/1/active?')).toBe(true);
    const state = parseUrl(CommonQ, href.split('?')[1] ?? '').state;
    expect(state.filters).toEqual([{ field: 'state', op: 'eq', value: 'SQL' }]);
    expect(state.kind).toBe('ALL');
  });

  it('T-UI-050 asks the slowest, the latest failed and a typical request near p50', () => {
    expect(nearP50(200)).toEqual({ minMs: 180, maxMs: 220 });
    expect(nearP50(3)).toEqual({ minMs: 2, maxMs: 4 });
    expect(nearP50(null)).toBeNull();
    const requests = representativeRequests('11', { from: 0, to: 60_000 }, 'HTTP', 200);
    expect(requests.slowest).toEqual({
      from: '1970-01-01T00:00:00.000Z',
      to: '1970-01-01T00:01:00.000Z',
      kind: 'HTTP',
      limit: 3,
      filters: { service_id: ['11'] },
      sort: 'elapsed_ms:desc',
    });
    expect(requests.error?.filters).toEqual({ service_id: ['11'], error: true });
    expect(requests.error?.sort).toBe('ts:desc');
    expect(requests.typical?.filters).toEqual({
      service_id: ['11'],
      error: false,
      min_ms: 180,
      max_ms: 220,
    });
    expect(representativeRequests('11', { from: 0, to: 1 }, 'HTTP', null).typical).toBeUndefined();
  });
});
