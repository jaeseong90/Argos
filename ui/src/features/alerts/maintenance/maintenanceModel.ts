// SPDX-License-Identifier: Apache-2.0
//
// The pure parts of the maintenance screen (ADR-0010 C-285 (2)): the sections (active now,
// upcoming, recurring, recent past), the editor form and its validation (the server's limits:
// name 1 to 100 characters, reason 512, at least one application scope, each list at most 50, a
// one-off window ending after its start and in the future, at most 30 days, a weekly window with
// days, a start time and 5 minutes to 24 hours), and the request body. Times of a one-off window
// are edited as local date-times and sent as UTC; weekly times are in the server's display time
// zone (the window's `schedule.time_zone`).
import {
  MAINTENANCE_LIST_MAX,
  MAINTENANCE_MAX_DAYS,
  MAINTENANCE_NAME_MAX,
  MAINTENANCE_REASON_MAX,
  WEEKDAYS,
  type MaintenanceWindow,
  type MaintenanceWindowRequest,
  type Weekday,
} from '../../../api/alertMaintenance';

export interface MaintenanceForm {
  readonly name: string;
  readonly reason: string;
  readonly allApps: boolean;
  readonly appIds: readonly number[];
  readonly appGroups: string;
  readonly teamIds: readonly string[];
  readonly envs: string;
  readonly instanceIds: string;
  readonly ruleIds: readonly string[];
  readonly kind: 'once' | 'weekly';
  /** Local `YYYY-MM-DDTHH:mm` (a datetime-local value). */
  readonly startsAt: string;
  readonly endsAt: string;
  readonly days: readonly Weekday[];
  /** `HH:mm` in the server's display time zone. */
  readonly startTime: string;
  readonly durationMinutes: number;
  /** `YYYY-MM-DD` or empty. */
  readonly until: string;
}

export type FormError =
  | 'name'
  | 'reason'
  | 'scope'
  | 'list'
  | 'instances'
  | 'start'
  | 'end'
  | 'past'
  | 'tooLong'
  | 'days'
  | 'time'
  | 'duration';

const pad = (n: number): string => String(n).padStart(2, '0');

/** A local datetime-local value of an epoch time. */
export function localValue(ms: number): string {
  const d = new Date(ms);
  return `${String(d.getFullYear())}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(
    d.getHours(),
  )}:${pad(d.getMinutes())}`;
}

/** The epoch time of a datetime-local value, or NaN. */
export function localMs(value: string): number {
  return /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(value) ? new Date(value).getTime() : Number.NaN;
}

/** A comma-separated list: trimmed, without empty entries or duplicates. */
export function splitList(text: string): string[] {
  const out: string[] = [];
  for (const part of text.split(',')) {
    const v = part.trim();
    if (v !== '' && !out.includes(v)) {
      out.push(v);
    }
  }
  return out;
}

/** A new one-off window from the next 5 minutes for 2 hours. */
export function emptyForm(now: number, appId: number | null = null): MaintenanceForm {
  const start = Math.ceil(now / 300_000) * 300_000;
  return {
    name: '',
    reason: '',
    allApps: false,
    appIds: appId === null ? [] : [appId],
    appGroups: '',
    teamIds: [],
    envs: '',
    instanceIds: '',
    ruleIds: [],
    kind: 'once',
    startsAt: localValue(start),
    endsAt: localValue(start + 2 * 3_600_000),
    days: [],
    startTime: '02:00',
    durationMinutes: 60,
    until: '',
  };
}

/** The form of a stored window. */
export function formOf(w: MaintenanceWindow, now: number): MaintenanceForm {
  const base = emptyForm(now);
  const s = w.schedule;
  return {
    ...base,
    name: String(w.name),
    reason: w.reason === null ? '' : String(w.reason),
    allApps: w.scope.all_apps,
    appIds: w.scope.app_ids,
    appGroups: w.scope.app_groups.map(String).join(', '),
    teamIds: w.scope.team_ids,
    envs: w.scope.envs.map(String).join(', '),
    instanceIds: w.scope.instance_ids.join(', '),
    ruleIds: w.scope.rule_ids,
    kind: s.kind,
    startsAt: s.starts_at === null ? base.startsAt : localValue(Date.parse(s.starts_at)),
    endsAt: s.ends_at === null ? base.endsAt : localValue(Date.parse(s.ends_at)),
    days: s.days.filter((d): d is Weekday => (WEEKDAYS as readonly string[]).includes(d)),
    startTime: s.start_time ?? base.startTime,
    durationMinutes: s.duration_minutes ?? base.durationMinutes,
    until: s.until ?? '',
  };
}

/** The problems of a form (empty: it can be sent). */
export function validate(form: MaintenanceForm, now: number, creating: boolean): FormError[] {
  const out: FormError[] = [];
  const name = form.name.trim();
  if (name === '' || Array.from(name).length > MAINTENANCE_NAME_MAX) {
    out.push('name');
  }
  if (form.reason.trim().length > MAINTENANCE_REASON_MAX) {
    out.push('reason');
  }
  const groups = splitList(form.appGroups);
  if (
    !form.allApps &&
    form.appIds.length === 0 &&
    groups.length === 0 &&
    form.teamIds.length === 0
  ) {
    out.push('scope');
  }
  const instances = splitList(form.instanceIds);
  if (instances.some((v) => !/^\d{1,10}$/.test(v))) {
    out.push('instances');
  }
  const lists = [
    form.appIds.length,
    groups.length,
    form.teamIds.length,
    splitList(form.envs).length,
  ];
  if ([...lists, instances.length, form.ruleIds.length].some((n) => n > MAINTENANCE_LIST_MAX)) {
    out.push('list');
  }
  if (form.kind === 'once') {
    const start = localMs(form.startsAt);
    const end = localMs(form.endsAt);
    if (Number.isNaN(start)) {
      out.push('start');
    } else if (Number.isNaN(end) || end <= start) {
      out.push('end');
    } else if (end - start > MAINTENANCE_MAX_DAYS * 86_400_000) {
      out.push('tooLong');
    } else if (creating && end <= now) {
      out.push('past');
    }
  } else {
    if (form.days.length === 0) {
      out.push('days');
    }
    if (!/^([01]\d|2[0-3]):[0-5]\d$/.test(form.startTime)) {
      out.push('time');
    }
    if (
      !Number.isInteger(form.durationMinutes) ||
      form.durationMinutes < 5 ||
      form.durationMinutes > 1440
    ) {
      out.push('duration');
    }
  }
  return out;
}

/** The request body of a form (call after validate). */
export function requestOf(form: MaintenanceForm, version?: number): MaintenanceWindowRequest {
  const reason = form.reason.trim();
  const once = form.kind === 'once';
  return {
    name: form.name.trim(),
    ...(reason === '' ? {} : { reason }),
    scope: {
      all_apps: form.allApps,
      app_ids: form.allApps ? [] : [...form.appIds],
      app_groups: form.allApps ? [] : splitList(form.appGroups),
      team_ids: form.allApps ? [] : [...form.teamIds],
      envs: splitList(form.envs),
      instance_ids: splitList(form.instanceIds).map(Number),
      rule_ids: [...form.ruleIds],
    },
    schedule: once
      ? {
          kind: 'once',
          starts_at: new Date(localMs(form.startsAt)).toISOString(),
          ends_at: new Date(localMs(form.endsAt)).toISOString(),
        }
      : {
          kind: 'weekly',
          days: WEEKDAYS.filter((d) => form.days.includes(d)),
          start_time: form.startTime,
          duration_minutes: form.durationMinutes,
          ...(form.until === '' ? {} : { until: form.until }),
        },
    ...(version === undefined ? {} : { version }),
  };
}

export interface Sections {
  readonly active: MaintenanceWindow[];
  readonly upcoming: MaintenanceWindow[];
  readonly recurring: MaintenanceWindow[];
  readonly past: MaintenanceWindow[];
}

/**
 * The windows by the server's status: active (soonest end first), upcoming (soonest start first),
 * recurring (next occurrence first) and recent past (latest end first).
 */
export function sections(windows: readonly MaintenanceWindow[]): Sections {
  const at = (p: { start: string; end: string } | null | undefined, key: 'start' | 'end') =>
    p === null || p === undefined ? Number.POSITIVE_INFINITY : Date.parse(p[key]);
  const by =
    (f: (w: MaintenanceWindow) => number, desc = false) =>
    (a: MaintenanceWindow, b: MaintenanceWindow) =>
      desc ? f(b) - f(a) : f(a) - f(b);
  const pick = (status: MaintenanceWindow['status']) => windows.filter((w) => w.status === status);
  return {
    active: pick('active').sort(by((w) => at(w.current, 'end'))),
    upcoming: pick('upcoming').sort(by((w) => at(w.next, 'start'))),
    recurring: pick('recurring').sort(by((w) => at(w.next, 'start'))),
    past: pick('past').sort(by((w) => (w.last === null ? 0 : Date.parse(w.last.end)), true)),
  };
}
