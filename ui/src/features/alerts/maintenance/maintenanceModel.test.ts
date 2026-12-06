// SPDX-License-Identifier: Apache-2.0
//
// The pure parts of the maintenance screen (ADR-0010 C-285 (2)): the form checks mirror the
// server's limits, the request body sends one-off times as UTC and weekly days in calendar order,
// "all applications" clears the application lists, and the sections are sorted by the time that
// matters.
import { describe, expect, it } from 'vitest';

import type { MaintenanceWindow } from '../../../api/alertMaintenance';
import { untrusted } from '../../../api/untrusted';

import {
  emptyForm,
  formOf,
  localMs,
  localValue,
  requestOf,
  sections,
  splitList,
  validate,
  type MaintenanceForm,
} from './maintenanceModel';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-S26' };

const NOW = Date.parse('2026-12-01T10:02:00.000Z');

function form(overrides: Partial<MaintenanceForm> = {}): MaintenanceForm {
  return { ...emptyForm(NOW, 1), name: 'DB upgrade', ...overrides };
}

function windowOf(id: string, overrides: Partial<MaintenanceWindow> = {}): MaintenanceWindow {
  return {
    id,
    name: untrusted(id),
    reason: null,
    origin: 'maintenance',
    status: 'active',
    scope: {
      all_apps: false,
      app_ids: [1],
      app_groups: [],
      team_ids: [],
      envs: [],
      instance_ids: [],
      rule_ids: [],
    },
    schedule: {
      kind: 'once',
      starts_at: '2026-12-01T10:00:00.000Z',
      ends_at: '2026-12-01T12:00:00.000Z',
      days: [],
      start_time: null,
      duration_minutes: null,
      until: null,
      time_zone: 'UTC',
    },
    current: null,
    next: null,
    last: null,
    ended_early_at: null,
    created_by: null,
    created_at: null,
    updated_at: null,
    version: 1,
    ...overrides,
  };
}

describe('maintenance form (ADR-0010 C-285 (2))', () => {
  it('T-UI-104a a new form starts at the next 5 minutes for 2 hours and passes the checks', () => {
    const f = form();
    expect(localMs(f.startsAt)).toBe(Date.parse('2026-12-01T10:05:00.000Z'));
    expect(localMs(f.endsAt) - localMs(f.startsAt)).toBe(2 * 3_600_000);
    expect(f.appIds).toEqual([1]);
    expect(validate(f, NOW, true)).toEqual([]);
  });

  it('T-UI-104a names the problems the server would reject', () => {
    expect(validate(form({ name: '  ' }), NOW, true)).toContain('name');
    expect(validate(form({ name: 'x'.repeat(101) }), NOW, true)).toContain('name');
    expect(validate(form({ reason: 'x'.repeat(513) }), NOW, true)).toContain('reason');
    expect(validate(form({ appIds: [] }), NOW, true)).toContain('scope');
    // A group, a team or every application is a scope too.
    expect(validate(form({ appIds: [], appGroups: 'payments' }), NOW, true)).toEqual([]);
    expect(validate(form({ appIds: [], teamIds: ['t-1'] }), NOW, true)).toEqual([]);
    expect(validate(form({ appIds: [], allApps: true }), NOW, true)).toEqual([]);
    expect(validate(form({ instanceIds: '12, web-1' }), NOW, true)).toContain('instances');
    const many = Array.from({ length: 51 }, (_, i) => `env${String(i)}`).join(',');
    expect(validate(form({ envs: many }), NOW, true)).toContain('list');
  });

  it('T-UI-104a a one-off window ends after it starts, within 30 days and, when new, in the future', () => {
    const start = localValue(Date.parse('2026-12-01T12:00:00.000Z'));
    expect(validate(form({ startsAt: start, endsAt: start }), NOW, true)).toContain('end');
    const later = localValue(Date.parse('2026-12-31T12:01:00.000Z'));
    expect(validate(form({ startsAt: start, endsAt: later }), NOW, true)).toContain('tooLong');
    const pastStart = localValue(Date.parse('2026-11-30T08:00:00.000Z'));
    const pastEnd = localValue(Date.parse('2026-11-30T09:00:00.000Z'));
    expect(validate(form({ startsAt: pastStart, endsAt: pastEnd }), NOW, true)).toEqual(['past']);
    // Changing a window that already ended is not refused by the form (the server decides).
    expect(validate(form({ startsAt: pastStart, endsAt: pastEnd }), NOW, false)).toEqual([]);
    expect(validate(form({ startsAt: 'soon' }), NOW, true)).toContain('start');
  });

  it('T-UI-104a a weekly window needs days, an HH:mm start and 5 minutes to 24 hours', () => {
    const weekly = form({ kind: 'weekly', days: [], startTime: '24:00', durationMinutes: 4 });
    expect(validate(weekly, NOW, true)).toEqual(['days', 'time', 'duration']);
    expect(
      validate(form({ kind: 'weekly', days: ['sat'], durationMinutes: 1441 }), NOW, true),
    ).toEqual(['duration']);
    expect(
      validate(
        form({ kind: 'weekly', days: ['sun'], startTime: '23:30', durationMinutes: 90 }),
        NOW,
        true,
      ),
    ).toEqual([]);
  });

  it('T-UI-104a the request sends UTC times, weekly days in calendar order and clears lists for all applications', () => {
    const once = requestOf(
      form({
        reason: '  release 4.2 ',
        envs: 'prod, prod, stage',
        instanceIds: '7, 9',
        startsAt: localValue(Date.parse('2026-12-01T22:00:00.000Z')),
        endsAt: localValue(Date.parse('2026-12-02T01:00:00.000Z')),
      }),
    );
    expect(once).toEqual({
      name: 'DB upgrade',
      reason: 'release 4.2',
      scope: {
        all_apps: false,
        app_ids: [1],
        app_groups: [],
        team_ids: [],
        envs: ['prod', 'stage'],
        instance_ids: [7, 9],
        rule_ids: [],
      },
      schedule: {
        kind: 'once',
        starts_at: '2026-12-01T22:00:00.000Z',
        ends_at: '2026-12-02T01:00:00.000Z',
      },
    });
    const weekly = requestOf(
      form({
        allApps: true,
        appGroups: 'payments',
        kind: 'weekly',
        days: ['sun', 'mon'],
        startTime: '23:00',
        durationMinutes: 120,
        until: '2027-01-31',
      }),
      3,
    );
    expect(weekly.scope.app_ids).toEqual([]);
    expect(weekly.scope.app_groups).toEqual([]);
    expect(weekly.schedule).toEqual({
      kind: 'weekly',
      days: ['mon', 'sun'],
      start_time: '23:00',
      duration_minutes: 120,
      until: '2027-01-31',
    });
    expect(weekly.version).toBe(3);
    expect(weekly).not.toHaveProperty('reason');
  });

  it('T-UI-104a a stored window fills the form back', () => {
    const f = formOf(
      windowOf('w-1', {
        reason: untrusted('patch'),
        scope: {
          all_apps: false,
          app_ids: [1, 2],
          app_groups: [untrusted('payments')],
          team_ids: [],
          envs: [untrusted('prod')],
          instance_ids: [42],
          rule_ids: [],
        },
        schedule: {
          kind: 'weekly',
          starts_at: null,
          ends_at: null,
          days: ['sat', 'sun'],
          start_time: '02:00',
          duration_minutes: 180,
          until: null,
          time_zone: 'Asia/Seoul',
        },
      }),
      NOW,
    );
    expect(f).toMatchObject({
      name: 'w-1',
      reason: 'patch',
      appIds: [1, 2],
      appGroups: 'payments',
      envs: 'prod',
      instanceIds: '42',
      kind: 'weekly',
      days: ['sat', 'sun'],
      startTime: '02:00',
      durationMinutes: 180,
      until: '',
    });
  });

  it('T-UI-104a splitList trims, drops empty entries and duplicates', () => {
    expect(splitList(' a, ,b,a ,, c ')).toEqual(['a', 'b', 'c']);
    expect(splitList('')).toEqual([]);
  });
});

describe('maintenance sections (ADR-0010 C-285 (2))', () => {
  it('T-UI-104a groups by status: active by end, upcoming and recurring by next start, past by latest end', () => {
    const occ = (start: string, end: string) => ({ start, end });
    const grouped = sections([
      windowOf('a-late', { current: occ('2026-12-01T09:00:00Z', '2026-12-01T13:00:00Z') }),
      windowOf('a-soon', { current: occ('2026-12-01T09:00:00Z', '2026-12-01T11:00:00Z') }),
      windowOf('u-late', {
        status: 'upcoming',
        next: occ('2026-12-03T00:00:00Z', '2026-12-03T01:00:00Z'),
      }),
      windowOf('u-soon', {
        status: 'upcoming',
        next: occ('2026-12-02T00:00:00Z', '2026-12-02T01:00:00Z'),
      }),
      windowOf('r-none', { status: 'recurring', next: null }),
      windowOf('r-next', {
        status: 'recurring',
        next: occ('2026-12-05T17:00:00Z', '2026-12-05T19:00:00Z'),
      }),
      windowOf('p-old', {
        status: 'past',
        last: occ('2026-11-20T00:00:00Z', '2026-11-20T01:00:00Z'),
      }),
      windowOf('p-new', {
        status: 'past',
        last: occ('2026-11-29T00:00:00Z', '2026-11-29T01:00:00Z'),
      }),
    ]);
    expect(grouped.active.map((w) => w.id)).toEqual(['a-soon', 'a-late']);
    expect(grouped.upcoming.map((w) => w.id)).toEqual(['u-soon', 'u-late']);
    expect(grouped.recurring.map((w) => w.id)).toEqual(['r-next', 'r-none']);
    expect(grouped.past.map((w) => w.id)).toEqual(['p-new', 'p-old']);
  });
});
