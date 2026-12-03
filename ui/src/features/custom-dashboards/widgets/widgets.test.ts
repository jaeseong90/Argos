// SPDX-License-Identifier: Apache-2.0
//
// T-UI-034 (F-U15, docs/15 §9.14): the data rules of the widgets: a number's threshold state in its
// bad direction (no value is no state, never 0), the alert filter by application, statistics rows
// of several applications merged by the sort field, series of several applications aligned by
// bucket start (a missing bucket stays null), pool usage one line per pool and instance metric
// units.
// Requirements (test/README.md §5): { type: 'req', description: 'F-U15' }
import { describe, expect, it, vi } from 'vitest';

import type { AlertEventItem } from '../../../api/alerts';
import { untrusted } from '../../../api/untrusted';

import type { StatsRow } from './data';

await vi.hoisted(async () => {
  (await import('../../../charts/testing/uplotDom')).installUplotDom();
});
const { filterAlerts } = await import('./AlertsWidget');
const { mergeStatsRows } = await import('./data');
const { thresholdState } = await import('./NumberWidget');
const { alignToGrid, dashboardLines, metricUnit } = await import('./TimeseriesWidget');

export const REQ = { type: 'req', description: 'F-U15' };

function row(appId: number, key: string, p95: number | null): StatsRow {
  return {
    key,
    appId,
    name: untrusted(key),
    detail: null,
    values: { p95_ms: p95 },
    path: `/apps/${String(appId)}/stats/services/${key}`,
  };
}

function alert(id: string, appId: number | null, ts: string): AlertEventItem {
  return {
    event_id: id,
    app: appId === null ? null : { id: appId, name: untrusted(`app-${String(appId)}`) },
    ts,
  } as unknown as AlertEventItem;
}

describe('T-UI-034 widget data rules (docs/15 §9.14)', () => {
  it('judges a number against its thresholds in the bad direction', () => {
    const above = { warn: 0.05, critical: 0.1, direction: 'above' as const };
    expect(thresholdState(0.01, above)).toBe('ok');
    expect(thresholdState(0.05, above)).toBe('warn');
    expect(thresholdState(0.2, above)).toBe('critical');
    expect(thresholdState(null, above)).toBe('none');
    expect(thresholdState(0, above)).toBe('ok');
    const below = { warn: 10, critical: 2, direction: 'below' as const };
    expect(thresholdState(12, below)).toBe('ok');
    expect(thresholdState(9, below)).toBe('warn');
    expect(thresholdState(2, below)).toBe('critical');
    expect(thresholdState(5, { warn: null, critical: null })).toBe('none');
    expect(thresholdState(5, { critical: 3 })).toBe('critical');
  });

  it('keeps the alerts of the widget applications, newest first', () => {
    const alerts = [
      alert('a', 3, '2026-12-02T00:00:00Z'),
      alert('b', 5, '2026-12-02T00:02:00Z'),
      alert('c', null, '2026-12-02T00:01:00Z'),
    ];
    expect(filterAlerts(alerts, null).map((a) => a.event_id)).toEqual(['b', 'c', 'a']);
    expect(filterAlerts(alerts, [3]).map((a) => a.event_id)).toEqual(['a']);
    expect(filterAlerts(alerts, [])).toEqual([]);
  });

  it('merges statistics rows of several applications by the sort field, missing values last', () => {
    const merged = mergeStatsRows(
      [[row(3, 'x', 100), row(3, 'y', null)], [row(5, 'z', 300)], undefined],
      'p95_ms',
      2,
    );
    expect(merged.map((r) => r.key)).toEqual(['z', 'x']);
  });

  it('aligns series of another grid by bucket start and keeps gaps null', () => {
    expect(alignToGrid([1, 2], [10, 20], [10, 20])).toEqual([1, 2]);
    expect(alignToGrid([5, 6], [20, 40], [10, 20, 30])).toEqual([null, 5, null]);
  });

  it('draws pool usage as one line per pool and other series as one line', () => {
    const series = {
      tps: [1, null],
      ext_errors: null,
      pool_usage_ratio: { 'pool-a': [0.5, 0.6], '<b>pool</b>': [0.1, null] },
    } as unknown as Parameters<typeof dashboardLines>[0];
    expect(dashboardLines(series, 'pool_usage_ratio').map((l) => l.suffix)).toEqual([
      'pool-a',
      '<b>pool</b>',
    ]);
    expect(dashboardLines(series, 'tps')).toEqual([{ suffix: null, values: [1, null] }]);
    expect(dashboardLines(series, 'ext_errors')).toEqual([]);
  });

  it('maps instance metric units to chart units', () => {
    expect(metricUnit('bytes')).toBe('bytes');
    expect(metricUnit('seconds')).toBe('seconds');
    expect(metricUnit('ratio')).toBe('ratio');
    expect(metricUnit(null)).toBe('none');
    expect(metricUnit('requests')).toBe('none');
  });
});
