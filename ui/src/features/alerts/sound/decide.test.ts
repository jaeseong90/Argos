// SPDX-License-Identifier: Apache-2.0
//
// T-UI-361 when a transition sounds, notifies and is announced (docs/15 §9.9a, ADR-0011 C-313,
// 12 §5.14.3): severity against the user's minimum, maintenance and inhibition holds, the alert
// scope (my teams), the moments (new firing, escalation, acknowledgement taken back or expired,
// resolved chime), and the parse of the `alert` push with its C-313 fields.
import { describe, expect, it } from 'vitest';

import { DEFAULT_PREFERENCES, type UserPreferences } from '../../../api/preferences';

import {
  announces,
  momentOf,
  notifies,
  parseAlertPush,
  repeatIntervalMs,
  soundOf,
  unackedCritical,
  type AlertPush,
} from './decide';
import { alertPushData } from './testing/fakes';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-313' };
export const REQ_SEC = { type: 'req', description: 'SEC-129' };

function prefs(
  sound: Partial<UserPreferences['alert_sound']> = {},
  desktop: Partial<UserPreferences['desktop_notify']> = {},
  scope: UserPreferences['alert_scope'] = 'all_visible',
): UserPreferences {
  return {
    ...DEFAULT_PREFERENCES,
    alert_sound: { ...DEFAULT_PREFERENCES.alert_sound, enabled: true, ...sound },
    desktop_notify: { ...DEFAULT_PREFERENCES.desktop_notify, enabled: true, ...desktop },
    alert_scope: scope,
  };
}

function push(overrides: Record<string, unknown> = {}): AlertPush {
  const p = parseAlertPush(alertPushData(overrides));
  if (p === null) {
    throw new Error('not a push');
  }
  return p;
}

describe('T-UI-361 sound conditions (docs/15 §9.9a)', () => {
  it('T-UI-361 parses the push with the hold fields and keeps names untrusted', () => {
    const p = push({
      held_by_maintenance: { id: 'm-1', name: 'Release' },
      inhibited_by: { event_id: 'e-9', rule_id: 'r-9', rule_name: 'Host down' },
    });
    expect(p.held).toBe(true);
    expect(p.inhibitedBy).toBe('e-9');
    expect(p.appId).toBe(3);
    expect(p.ruleName).toBe('Error rate high');
    expect(p.fromState).toBe('PENDING');
    expect(parseAlertPush({ event: { event_id: '' } })).toBeNull();
    expect(parseAlertPush(null)).toBeNull();
    expect(parseAlertPush({})).toBeNull();
    // An older server without the C-313 fields: nothing is held.
    const old = alertPushData();
    const event = old.event as Record<string, unknown>;
    delete event.held_by_maintenance;
    delete event.inhibited_by;
    delete event.from_state;
    expect(parseAlertPush(old)?.held).toBe(false);
  });

  it('T-UI-361 a new firing sounds by severity at least the minimum', () => {
    expect(soundOf(push({ severity: 'critical' }), prefs(), null)).toBe('critical');
    expect(soundOf(push({ severity: 'warn' }), prefs(), null)).toBeNull();
    expect(soundOf(push({ severity: 'warn' }), prefs({ min_severity: 'warn' }), null)).toBe('warn');
    expect(soundOf(push({ severity: 'critical' }), prefs({ enabled: false }), null)).toBeNull();
    // A server older than the reason (null) is a new firing.
    expect(soundOf(push({ reason: null }), prefs(), null)).toBe('critical');
  });

  it('T-UI-361 a rise to critical (escalated) sounds critical even from a warning firing', () => {
    const escalated = push({ severity: 'critical', reason: 'escalated', from_state: 'FIRING' });
    expect(momentOf(escalated)).toBe('escalated');
    expect(soundOf(escalated, prefs(), null)).toBe('critical');
    expect(notifies(escalated, prefs(), null)).toBe(true);
  });

  it('T-UI-361 an acknowledgement taken back or expired fires again; data_returned does not', () => {
    expect(soundOf(push({ reason: 'unacked', from_state: 'ACKED' }), prefs(), null)).toBe(
      'critical',
    );
    expect(soundOf(push({ reason: 'ack_expired', from_state: 'ACKED' }), prefs(), null)).toBe(
      'critical',
    );
    expect(soundOf(push({ reason: 'data_returned', from_state: 'NO_DATA' }), prefs(), null)).toBe(
      null,
    );
    expect(soundOf(push({ state: 'ACKED', reason: 'acked' }), prefs(), null)).toBeNull();
    expect(soundOf(push({ state: 'NO_DATA', reason: 'no_data' }), prefs(), null)).toBeNull();
  });

  it('T-UI-361 held by a maintenance window or an inhibition: no sound, notification or announcement', () => {
    const maintenance = push({ held_by_maintenance: { id: 'm-1', name: 'Release' } });
    const inhibited = push({ inhibited_by: { event_id: 'e-9', rule_id: null, rule_name: null } });
    for (const held of [maintenance, inhibited]) {
      expect(soundOf(held, prefs(), null)).toBeNull();
      expect(notifies(held, prefs(), null)).toBe(false);
      expect(announces(held, prefs(), null)).toBeNull();
    }
  });

  it("T-UI-361 my teams scope: only the applications of the user's teams, never a server alert", () => {
    const mine = new Set([3]);
    expect(soundOf(push(), prefs({}, {}, 'my_teams'), mine)).toBe('critical');
    expect(soundOf(push({ app: { id: 4, name: 'billing' } }), prefs(), mine)).toBeNull();
    expect(soundOf(push({ app: null }), prefs(), mine)).toBeNull();
    expect(soundOf(push({ app: null }), prefs(), null)).toBe('critical');
    expect(notifies(push({ app: { id: 4, name: 'billing' } }), prefs(), mine)).toBe(false);
  });

  it('T-UI-361 resolved chimes only with resolved_chime and the severity minimum', () => {
    const resolved = push({ state: 'RESOLVED', reason: 'resolved', from_state: 'FIRING' });
    expect(soundOf(resolved, prefs(), null)).toBeNull();
    expect(soundOf(resolved, prefs({ resolved_chime: true }), null)).toBe('resolved');
    expect(
      soundOf(
        push({ state: 'RESOLVED', reason: 'resolved', severity: 'warn' }),
        prefs({ resolved_chime: true }),
        null,
      ),
    ).toBeNull();
    expect(notifies(resolved, prefs(), null)).toBe(false);
  });

  it('T-UI-361 desktop notification follows its own switch and minimum', () => {
    expect(notifies(push({ severity: 'warn' }), prefs({}, { min_severity: 'warn' }), null)).toBe(
      true,
    );
    expect(notifies(push({ severity: 'warn' }), prefs(), null)).toBe(false);
    expect(notifies(push(), prefs({}, { enabled: false }), null)).toBe(false);
    // The sound switch does not matter for the notification.
    expect(notifies(push(), prefs({ enabled: false }), null)).toBe(true);
  });

  it('T-UI-361 the announcement accompanies every firing at the sound minimum, sound on or off', () => {
    expect(announces(push(), prefs({ enabled: false }, { enabled: false }), null)).toBe('critical');
    expect(announces(push({ severity: 'warn' }), prefs(), null)).toBeNull();
    expect(announces(push({ state: 'RESOLVED', reason: 'resolved' }), prefs(), null)).toBeNull();
  });

  it('T-UI-362 the repeat interval and the unacknowledged critical alerts that repeat', () => {
    expect(repeatIntervalMs(prefs({ repeat_s: 30 }))).toBe(30_000);
    expect(repeatIntervalMs(prefs({ repeat_s: 0 }))).toBeNull();
    expect(repeatIntervalMs(prefs({ enabled: false, repeat_s: 60 }))).toBeNull();
    const row = (
      id: string,
      overrides: Partial<{
        state: string;
        severity: string;
        app: { id: number } | null;
        held_by_maintenance: unknown;
      }> = {},
    ) => ({
      event_id: id,
      state: 'FIRING',
      severity: 'critical',
      app: { id: 3 },
      held_by_maintenance: null,
      ...overrides,
    });
    const rows = [
      row('a'),
      row('b', { state: 'ACKED' }),
      row('c', { severity: 'warn' }),
      row('d', { held_by_maintenance: { id: 'm', name: 'x' } }),
      row('e'),
      row('f', { app: { id: 9 } }),
    ];
    expect(unackedCritical(rows, null, new Set(['e'])).map((r) => r.event_id)).toEqual(['a', 'f']);
    expect(unackedCritical(rows, new Set([3]), new Set()).map((r) => r.event_id)).toEqual([
      'a',
      'e',
    ]);
  });
});
