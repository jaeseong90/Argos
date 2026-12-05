// SPDX-License-Identifier: Apache-2.0
//
// T-UI-081: the view model of the report screens (docs/15 §9.17, ADR-0010 C-275): key figures and
// their changes (relative, percentage points for the error rate, none without a basis, the
// few-samples basis), trend labels in the report's time zone (Asia/Seoul, Asia/Kolkata), the
// period as days, the delivery state of a schedule and the schedule editor's checks.
// Requirements (test/README.md §5): { type: 'req', description: 'F-S12' }
import { describe, expect, it } from 'vitest';

import type { ReportBody } from '../../api/reports';

import {
  bucketLabel,
  outageFigure,
  deliveryState,
  draftProblems,
  emptyDraft,
  kpiItems,
  localDateTime,
  periodDays,
  relativeChange,
  scheduleInput,
  trendSeries,
} from './model';
import { bodyOf } from './testing/renderReports';

export const REQ = { type: 'req', description: 'F-S12' };

const app = bodyOf() as unknown as ReportBody;
const all = bodyOf({
  scope: { app_id: null, app_name: null, env: 'prod' },
  kpis: {
    requests: { current: 6_000, previous: 2_700 },
    errors: { current: 15, previous: 12 },
    error_rate: { current: 0.0025, previous: 0.0044 },
    p95_ms: { current: null, previous: null },
    apdex: { current: null, previous: null },
    outage_minutes: { current: 0, previous: 0 },
  },
}) as unknown as ReportBody;

describe('T-UI-081 report view model', () => {
  it('key figures: five for one application, three for all (no merged p95 or Apdex)', () => {
    expect(kpiItems(app).map((k) => k.key)).toEqual([
      'requests',
      'error_rate',
      'p95_ms',
      'apdex',
      'outage_minutes',
    ]);
    expect(kpiItems(all).map((k) => k.key)).toEqual(['requests', 'error_rate', 'outage_minutes']);
  });

  it('changes: relative for counts and times, absolute ratio difference for the error rate', () => {
    const items = new Map(kpiItems(app).map((k) => [k.key, k]));
    expect(items.get('requests')?.change).toBeCloseTo(11, 6);
    expect(items.get('requests')?.goodWhen).toBe('neutral');
    expect(items.get('error_rate')?.change).toBeCloseTo(0.0014, 6);
    expect(items.get('error_rate')?.mode).toBe('absolute');
    expect(items.get('error_rate')?.sample).toEqual({ current: 2_400, previous: 200 });
    expect(items.get('p95_ms')?.change).toBeCloseTo(0.16, 6);
    expect(items.get('apdex')?.goodWhen).toBe('up');
    // Outages: 30 minutes against none: no basis, and minutes become milliseconds for display.
    expect(items.get('outage_minutes')?.change).toBeNull();
    expect(items.get('outage_minutes')?.value).toBe(1_800_000);
    expect(relativeChange(5, 0)).toBeNull();
    expect(relativeChange(null, 3)).toBeNull();
  });

  it('trend labels are local hours of the report time zone, not of the browser', () => {
    expect(bucketLabel({ from: '2026-12-02T15:00:00Z' }, 'daily', 'Asia/Seoul', 'en')).toBe(
      '00:00',
    );
    expect(bucketLabel({ from: '2026-12-03T03:00:00Z' }, 'daily', 'Asia/Seoul', 'en')).toBe(
      '12:00',
    );
    // Asia/Kolkata (+05:30): the local day starts at 18:30 UTC.
    expect(bucketLabel({ from: '2026-12-02T18:30:00Z' }, 'daily', 'Asia/Kolkata', 'en')).toBe(
      '00:00',
    );
    expect(bucketLabel({ from: '2026-12-03T17:30:00Z' }, 'daily', 'Asia/Kolkata', 'en')).toBe(
      '23:00',
    );
    // Weekly: weekday and day of the month (Monday 2026-11-23 in Seoul).
    expect(bucketLabel({ from: '2026-11-22T15:00:00Z' }, 'weekly', 'Asia/Seoul', 'en')).toBe(
      'Mon 23',
    );
  });

  it('trend series: no rate or mean for a bucket without requests; no mean for all apps', () => {
    const series = trendSeries(app);
    expect(series.map((s) => s.key)).toEqual(['requests', 'error_rate', 'avg_ms']);
    expect(series[0]?.values[12]).toBe(400);
    expect(series[1]?.values[1]).toBeNull();
    expect(series[2]?.values[0]).toBe(120);
    expect(trendSeries(all).map((s) => s.key)).toEqual(['requests', 'error_rate']);
  });

  it('periods and times read in the report time zone', () => {
    expect(periodDays({ first_day: '2026-12-03', last_day: '2026-12-03' })).toBe('2026-12-03');
    expect(periodDays({ first_day: '2026-11-23', last_day: '2026-11-29' })).toBe(
      '2026-11-23 – 2026-11-29',
    );
    expect(localDateTime('2026-12-03T02:00:00Z', 'Asia/Seoul')).toBe('2026-12-03 11:00');
    expect(localDateTime('not a time', 'Asia/Seoul')).toBe('—');
  });

  it('delivery state of the last report: none, sending, sent, partly sent, failed', () => {
    expect(deliveryState({})).toBe('none');
    expect(deliveryState({ pending: 1, sent: 1 })).toBe('pending');
    expect(deliveryState({ sent: 2 })).toBe('sent');
    expect(deliveryState({ sent: 1, failed: 1 })).toBe('partial');
    expect(deliveryState({ failed: 1, dropped: 1 })).toBe('failed');
  });

  it('schedule editor: name, send time and 1 to 10 channels; env only for all applications', () => {
    expect(draftProblems(emptyDraft())).toEqual(['nameRequired', 'channels']);
    expect(
      draftProblems({
        ...emptyDraft(),
        name: 'x'.repeat(121),
        sendTime: '24:00',
        channelIds: Array.from({ length: 11 }, (_, i) => String(i)),
      }),
    ).toEqual(['nameTooLong', 'sendTime', 'tooManyChannels']);
    expect(
      scheduleInput({
        ...emptyDraft(),
        name: '  Daily  ',
        appId: 3,
        env: 'prod',
        channelIds: ['c'],
      }),
    ).toMatchObject({ name: 'Daily', appId: 3, env: null, sendTime: '08:00', weekday: 1 });
    expect(
      scheduleInput({ ...emptyDraft(), name: 'All', env: 'prod', channelIds: ['c'] }).env,
    ).toBe('prod');
  });
});

describe('outage figures (design round 5, audit S-08)', () => {
  it('T-UI-096g shows outages as minutes and hours, none as 0m (not the response time 0ms)', () => {
    expect(outageFigure(0, 'en')).toBe('0m');
    expect(outageFigure(14 * 60_000, 'en')).toBe('14m');
    expect(outageFigure(65 * 60_000, 'en')).toBe('1h 5m');
    expect(outageFigure(null, 'en')).toBeNull();
  });
});
