// SPDX-License-Identifier: Apache-2.0
//
// View model of the report screens (docs/15 §9.17, ADR-0010 C-275): the key figures of a stored
// snapshot with their change against the previous period (the 15 §13.1 rules are applied where
// the figure is shown, by DeltaValue: rounding before sign and colour, percentage points for
// ratios, ×N from ten times, muted below 30 requests in either period), the labels of the trend
// buckets in the report's own time zone (the server's display zone, not the browser's), the period
// as days, the delivery state of a schedule and the checks of the schedule editor. Pure functions,
// no React.
import type {
  ReportBody,
  ReportBucket,
  ReportKind,
  ReportSchedule,
  ScheduleInput,
} from '../../api/reports';
import { formatDuration, type ValueUnit } from '../../utils/format';

/** Which direction is an improvement (DeltaValue `goodWhen`). */
export type Good = 'up' | 'down' | 'neutral';

/** One key figure of a report. */
export interface KpiItem {
  readonly key: 'requests' | 'error_rate' | 'p95_ms' | 'apdex' | 'outage_minutes';
  readonly unit: ValueUnit;
  readonly value: number | null;
  readonly previous: number | null;
  /**
   * The change: relative ((value − previous) / previous) or, for the error rate, the absolute
   * difference of the two ratios; null without a comparison.
   */
  readonly change: number | null;
  readonly mode: 'relative' | 'absolute';
  readonly goodWhen: Good;
  /** The requests of both periods, for the few-samples rule (null: the rule does not apply). */
  readonly sample: { readonly current: number; readonly previous: number } | null;
}

/** The relative change of `value` against `previous`, null when either is missing or 0. */
export function relativeChange(value: number | null, previous: number | null): number | null {
  if (value === null || previous === null || previous === 0) {
    return null;
  }
  return (value - previous) / previous;
}

/**
 * The key figures of a snapshot. A report of all applications has no p95 and no Apdex (they do not
 * merge across applications): those figures are left out.
 */
export function kpiItems(body: ReportBody): KpiItem[] {
  const k = body.kpis;
  const sample = { current: k.requests.current, previous: k.requests.previous };
  const items: KpiItem[] = [
    {
      key: 'requests',
      unit: 'count',
      value: k.requests.current,
      previous: k.requests.previous,
      change: relativeChange(k.requests.current, k.requests.previous),
      mode: 'relative',
      goodWhen: 'neutral',
      sample: null,
    },
    {
      key: 'error_rate',
      unit: 'ratio',
      value: k.error_rate.current,
      previous: k.error_rate.previous,
      change:
        k.error_rate.current === null || k.error_rate.previous === null
          ? null
          : k.error_rate.current - k.error_rate.previous,
      mode: 'absolute',
      goodWhen: 'down',
      sample,
    },
  ];
  if (body.scope.app_id !== null) {
    items.push(
      {
        key: 'p95_ms',
        unit: 'ms',
        value: k.p95_ms.current,
        previous: k.p95_ms.previous,
        change: relativeChange(k.p95_ms.current, k.p95_ms.previous),
        mode: 'relative',
        goodWhen: 'down',
        sample,
      },
      {
        key: 'apdex',
        unit: 'none',
        value: k.apdex.current,
        previous: k.apdex.previous,
        change: relativeChange(k.apdex.current, k.apdex.previous),
        mode: 'relative',
        goodWhen: 'up',
        sample,
      },
    );
  }
  items.push({
    key: 'outage_minutes',
    unit: 'ms',
    // Minutes to milliseconds: the duration format shows "30m", "1h 5m".
    value: k.outage_minutes.current === null ? null : k.outage_minutes.current * 60_000,
    previous: k.outage_minutes.previous === null ? null : k.outage_minutes.previous * 60_000,
    change: relativeChange(k.outage_minutes.current, k.outage_minutes.previous),
    mode: 'relative',
    goodWhen: 'down',
    sample: null,
  });
  return items;
}

/** The days of a period: "2026-12-03" or "2026-11-23 – 2026-11-29". */
export function periodDays(period: { readonly first_day: string; readonly last_day: string }) {
  return period.first_day === period.last_day
    ? period.first_day
    : `${period.first_day} – ${period.last_day}`;
}

/**
 * The label of a trend bucket in the report's time zone: the local hour with its unit ("00:00",
 * "13:00", design round 5) of a daily report, the weekday and day ("Mon 23") of a weekly one.
 */
export function bucketLabel(
  bucket: Pick<ReportBucket, 'from'>,
  kind: ReportKind,
  timeZone: string,
  locale: string,
): string {
  const at = new Date(bucket.from);
  if (kind === 'daily') {
    const hour = new Intl.DateTimeFormat('en-GB', {
      hour: '2-digit',
      hourCycle: 'h23',
      timeZone,
    }).format(at);
    return `${hour.padStart(2, '0')}:00`;
  }
  const weekday = new Intl.DateTimeFormat(locale, { weekday: 'short', timeZone }).format(at);
  const day = new Intl.DateTimeFormat('en-GB', { day: '2-digit', timeZone }).format(at);
  return `${weekday} ${day}`;
}

/** One series of the trend. */
export interface TrendSeries {
  readonly key: 'requests' | 'error_rate' | 'avg_ms';
  readonly unit: ValueUnit;
  readonly values: readonly (number | null)[];
}

/**
 * The trend series of a snapshot: requests, error rate and (one application) the mean response
 * time per bucket. A bucket without requests has no rate and no mean (null, not 0).
 */
export function trendSeries(body: ReportBody): TrendSeries[] {
  const buckets = body.trend.buckets;
  const out: TrendSeries[] = [
    { key: 'requests', unit: 'count', values: buckets.map((b) => b.requests) },
    {
      key: 'error_rate',
      unit: 'ratio',
      values: buckets.map((b) => (b.requests === 0 ? null : (b.error_rate ?? null))),
    },
  ];
  if (body.scope.app_id !== null) {
    out.push({
      key: 'avg_ms',
      unit: 'ms',
      values: buckets.map((b) => (b.requests === 0 ? null : (b.avg_ms ?? null))),
    });
  }
  return out;
}

/**
 * The figure of a collection outage given in ms (design round 5, audit S-08): minutes and hours
 * ("14m", "1h 5m"), and no outage as "0m", not the response time form "0ms".
 */
export function outageFigure(ms: number | null, locale: string): string | null {
  if (ms === null) {
    return null;
  }
  return ms <= 0 ? '0m' : formatDuration(ms, locale);
}

/** The largest value of a series (0 without any): the top of its bar scale. */
export function seriesMax(values: readonly (number | null)[]): number {
  let max = 0;
  for (const v of values) {
    if (v !== null && Number.isFinite(v) && v > max) {
      max = v;
    }
  }
  return max;
}

/** The state of a schedule's last delivery. */
export type DeliveryState = 'none' | 'pending' | 'sent' | 'partial' | 'failed';

/** Classifies the delivery statuses of a schedule's last report (status to count). */
export function deliveryState(counts: Readonly<Record<string, number>>): DeliveryState {
  const n = (status: string): number => counts[status] ?? 0;
  const total = Object.values(counts).reduce((a, b) => a + b, 0);
  if (total === 0) {
    return 'none';
  }
  if (n('pending') > 0) {
    return 'pending';
  }
  if (n('sent') === total) {
    return 'sent';
  }
  return n('sent') > 0 ? 'partial' : 'failed';
}

/** Most schedules, channels of a schedule and characters of a name (docs/14 §4.19). */
export const MAX_SCHEDULES = 50;
export const MAX_CHANNELS = 10;
export const MAX_NAME_CHARS = 120;

/** The editor's value. */
export interface ScheduleDraft {
  readonly name: string;
  /** The application, or null for all applications. */
  readonly appId: number | null;
  /** The environment filter of all applications ('' = every environment). */
  readonly env: string;
  readonly kind: ReportKind;
  readonly sendTime: string;
  readonly weekday: number;
  readonly channelIds: readonly string[];
  readonly enabled: boolean;
}

/** A new schedule: daily at 08:00, Monday for weekly (C-275 (4) defaults). */
export function emptyDraft(): ScheduleDraft {
  return {
    name: '',
    appId: null,
    env: '',
    kind: 'daily',
    sendTime: '08:00',
    weekday: 1,
    channelIds: [],
    enabled: true,
  };
}

/** The editor's value of a stored schedule. */
export function draftOf(schedule: ReportSchedule): ScheduleDraft {
  return {
    name: schedule.name,
    appId: schedule.app_id ?? null,
    env: schedule.env ?? '',
    kind: schedule.kind,
    sendTime: schedule.send_time,
    weekday: schedule.weekday,
    channelIds: schedule.channels.map((c) => c.channel_id),
    enabled: schedule.enabled,
  };
}

/** A problem of a draft, by field (the keys of the editor's messages). */
export type DraftProblem =
  'nameRequired' | 'nameTooLong' | 'sendTime' | 'channels' | 'tooManyChannels';

const SEND_TIME = /^([01][0-9]|2[0-3]):[0-5][0-9]$/;

/** The problems of a draft (empty when it can be saved). */
export function draftProblems(draft: ScheduleDraft): DraftProblem[] {
  const out: DraftProblem[] = [];
  const name = draft.name.trim();
  if (name === '') {
    out.push('nameRequired');
  } else if (Array.from(name).length > MAX_NAME_CHARS) {
    out.push('nameTooLong');
  }
  if (!SEND_TIME.test(draft.sendTime)) {
    out.push('sendTime');
  }
  if (draft.channelIds.length === 0) {
    out.push('channels');
  } else if (draft.channelIds.length > MAX_CHANNELS) {
    out.push('tooManyChannels');
  }
  return out;
}

/** What the API gets for a draft. */
export function scheduleInput(draft: ScheduleDraft): ScheduleInput {
  return {
    name: draft.name.trim(),
    appId: draft.appId,
    env: draft.appId === null && draft.env.trim() !== '' ? draft.env.trim() : null,
    kind: draft.kind,
    sendTime: draft.sendTime,
    weekday: draft.weekday,
    channelIds: draft.channelIds,
    enabled: draft.enabled,
  };
}

/**
 * A time in the report's time zone as the tables show times ("2026-12-03 11:00", 24-hour clock,
 * docs/15 §13.1); the dash for an unreadable time.
 */
export function localDateTime(iso: string, timeZone: string): string {
  const at = Date.parse(iso);
  if (!Number.isFinite(at)) {
    return '—';
  }
  const parts = new Intl.DateTimeFormat('en-GB', {
    timeZone,
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hourCycle: 'h23',
  }).formatToParts(new Date(at));
  const part = (type: Intl.DateTimeFormatPartTypes): string =>
    parts.find((p) => p.type === type)?.value ?? '';
  return `${part('year')}-${part('month')}-${part('day')} ${part('hour')}:${part('minute')}`;
}

/** The link of a statistics screen for the report's period (the global time range keys). */
export function periodQuery(period: { readonly from: string; readonly to: string }): string {
  const from = Date.parse(period.from);
  const to = Date.parse(period.to);
  return `from=${String(from)}&to=${String(to)}`;
}
