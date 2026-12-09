// SPDX-License-Identifier: Apache-2.0
//
// What one alert transition does in this browser (docs/15 §9.9a, ADR-0011 C-313, C-314; 12
// §5.14.3): the server pushes every transition on the WebSocket `alert` topic (docs/14 §5.2, the
// §4.13 event fields) and never decides a sound; the browser does, from the push and the user's
// settings (GET /auth/me/preferences). Pure functions: the controller (AlertSoundController.tsx)
// applies them.
//
//   sound      new FIRING (warn or critical by severity), a rise to critical ("escalated": the
//              critical sound), RESOLVED (the chime, when resolved_chime); only with
//              alert_sound.enabled and a severity at least alert_sound.min_severity
//   desktop    the same firing moments with desktop_notify.enabled and desktop_notify.min_severity
//   announce   the same firing moments at least alert_sound.min_severity, always (the visual
//              companion of a sound: the aria-live line and the kiosk badge, docs/15 §3.4, §9.9a)
//
// Never for a transition whose notification is held: a maintenance window (held_by_maintenance)
// or an inhibiting firing (inhibited_by). The server sends only alerts of applications the user
// may see (C-276); with alert_scope = my_teams only the applications of the user's teams count (a
// server alert, without an application, then does not). Collected and typed strings (application,
// environment, rule and target names) stay Untrusted.
import type { UserPreferences } from '../../../api/preferences';
import { untrusted, type Untrusted } from '../../../api/untrusted';
import { z } from '../../../app/zod';

import type { SoundKind } from './tones';

export type Severity = 'warn' | 'critical';

const SEVERITY_RANK: Readonly<Record<Severity, number>> = { warn: 1, critical: 2 };

/** Whether `severity` reaches `min`. */
export function atLeast(severity: Severity, min: Severity): boolean {
  return SEVERITY_RANK[severity] >= SEVERITY_RANK[min];
}

const Name = z.string().max(4096);

const PushEvent = z.object({
  event_id: z.string().min(1).max(64),
  ts: z.string().max(40).optional(),
  app: z.object({ id: z.number().int(), name: Name.nullable().optional() }).nullable(),
  env: Name.nullable().optional(),
  target: z
    .object({
      type: z.string().max(32).nullable().optional(),
      id: z.string().max(64).nullable().optional(),
      name: Name.nullable().optional(),
    })
    .optional(),
  rule: z.object({
    id: z.string().max(64).optional(),
    name: Name.nullable().optional(),
    metric: z.string().max(128).nullable().optional(),
    unit: z.string().max(32).nullable().optional(),
  }),
  severity: z.enum(['warn', 'critical']).nullable().optional(),
  from_state: z.string().max(16).nullable().optional(),
  state: z.string().max(16),
  value: z.number().nullable().optional(),
  threshold: z.number().nullable().optional(),
  reason: z.string().max(32).nullable().optional(),
  held_by_maintenance: z
    .object({ id: z.string().max(64), name: Name.nullable().optional() })
    .nullable()
    .optional(),
  inhibited_by: z
    .object({
      event_id: z.string().max(64),
      rule_id: z.string().max(64).nullable().optional(),
      rule_name: Name.nullable().optional(),
    })
    .nullable()
    .optional(),
  deeplink: z.string().max(4096).optional(),
});

const PushData = z.object({ event: PushEvent });

/** One alert transition of the `alert` push, as this feature reads it. */
export interface AlertPush {
  readonly eventId: string;
  readonly appId: number | null;
  readonly appName: Untrusted | null;
  readonly env: Untrusted | null;
  readonly targetName: Untrusted | null;
  readonly ruleName: Untrusted | null;
  readonly unit: string | null;
  readonly severity: Severity | null;
  readonly fromState: string | null;
  readonly state: string;
  readonly reason: string | null;
  readonly value: number | null;
  readonly threshold: number | null;
  /** A maintenance window or an inhibiting firing holds the transition's notification. */
  readonly held: boolean;
  /** The id of the firing that inhibits it, or null. */
  readonly inhibitedBy: string | null;
}

function text(value: string | null | undefined): Untrusted | null {
  return value === null || value === undefined ? null : untrusted(value);
}

/** The transition of an `alert` push payload, or null when the payload is not one. */
export function parseAlertPush(data: unknown): AlertPush | null {
  const parsed = PushData.safeParse(data);
  if (!parsed.success) {
    return null;
  }
  const e = parsed.data.event;
  const maintenance = e.held_by_maintenance ?? null;
  const inhibition = e.inhibited_by ?? null;
  return {
    eventId: e.event_id,
    appId: e.app?.id ?? null,
    appName: text(e.app?.name),
    env: text(e.env),
    targetName: text(e.target?.name),
    ruleName: text(e.rule.name),
    unit: e.rule.unit ?? null,
    severity: e.severity ?? null,
    fromState: e.from_state ?? null,
    state: e.state,
    reason: e.reason ?? null,
    value: e.value ?? null,
    threshold: e.threshold ?? null,
    held: maintenance !== null || inhibition !== null,
    inhibitedBy: inhibition?.event_id ?? null,
  };
}

/** What a transition means for sound and notification. */
export type AlertMoment = 'firing' | 'escalated' | 'acked' | 'resolved' | 'other';

/**
 * FIRING reasons that start a firing the user has not acknowledged: a new firing (condition; null
 * on a server older than the reason), an acknowledgement taken back (unacked) or expired
 * (ack_expired). Coming back from NO_DATA (data_returned) is not new.
 */
const FIRING_REASONS: ReadonlySet<string | null> = new Set([
  'condition',
  'unacked',
  'ack_expired',
  null,
]);

/** The moment of a transition. */
export function momentOf(push: AlertPush): AlertMoment {
  if (push.reason === 'escalated') {
    return 'escalated';
  }
  switch (push.state) {
    case 'FIRING':
      return FIRING_REASONS.has(push.reason) ? 'firing' : 'other';
    case 'ACKED':
      return 'acked';
    case 'RESOLVED':
      return 'resolved';
    default:
      return 'other';
  }
}

/** The applications of the user's teams for `alert_scope = my_teams`; null: every visible one. */
export type ScopeApps = ReadonlySet<number> | null;

/** Whether a transition may sound or notify at all: not held, inside the user's scope. */
export function inScope(push: AlertPush, scopeApps: ScopeApps): boolean {
  if (push.held) {
    return false;
  }
  if (scopeApps === null) {
    return true;
  }
  return push.appId !== null && scopeApps.has(push.appId);
}

/** The severity a moment sounds with: a rise to critical is critical. */
function effectiveSeverity(push: AlertPush, moment: AlertMoment): Severity | null {
  return moment === 'escalated' ? 'critical' : push.severity;
}

/** The sound of a transition, or null for none (the device mute is the caller's). */
export function soundOf(
  push: AlertPush,
  prefs: UserPreferences,
  scopeApps: ScopeApps,
): SoundKind | null {
  const sound = prefs.alert_sound;
  if (!sound.enabled || !inScope(push, scopeApps)) {
    return null;
  }
  const moment = momentOf(push);
  const severity = effectiveSeverity(push, moment);
  if (severity === null || !atLeast(severity, sound.min_severity)) {
    return null;
  }
  switch (moment) {
    case 'firing':
      return severity === 'critical' ? 'critical' : 'warn';
    case 'escalated':
      return 'critical';
    case 'resolved':
      return sound.resolved_chime ? 'resolved' : null;
    default:
      return null;
  }
}

/** Whether a transition shows a desktop notification (the permission is the caller's). */
export function notifies(push: AlertPush, prefs: UserPreferences, scopeApps: ScopeApps): boolean {
  const desktop = prefs.desktop_notify;
  if (!desktop.enabled || !inScope(push, scopeApps)) {
    return false;
  }
  const moment = momentOf(push);
  const severity = effectiveSeverity(push, moment);
  return (
    (moment === 'firing' || moment === 'escalated') &&
    severity !== null &&
    atLeast(severity, desktop.min_severity)
  );
}

/**
 * Whether a transition gets the visual companion (the assertive line, the kiosk colour inversion):
 * every firing moment at least the sound's minimum severity, also with the sound off or muted.
 */
export function announces(
  push: AlertPush,
  prefs: UserPreferences,
  scopeApps: ScopeApps,
): Severity | null {
  if (!inScope(push, scopeApps)) {
    return null;
  }
  const moment = momentOf(push);
  const severity = effectiveSeverity(push, moment);
  if ((moment !== 'firing' && moment !== 'escalated') || severity === null) {
    return null;
  }
  return atLeast(severity, prefs.alert_sound.min_severity) ? severity : null;
}

/** The repeat interval of unacknowledged critical alerts in ms; null for no repeat. */
export function repeatIntervalMs(prefs: UserPreferences): number | null {
  const s = prefs.alert_sound.repeat_s;
  return prefs.alert_sound.enabled && s > 0 ? s * 1000 : null;
}

/** One active alert as GET /overview/alerts lists it (the fields the repeat needs). */
export interface ActiveAlertLike {
  readonly event_id: string;
  readonly state: string;
  readonly severity: string;
  readonly app: { readonly id: number } | null;
  readonly held_by_maintenance: unknown;
}

/**
 * The unacknowledged critical alerts that repeat (C-314): FIRING (not ACKED), critical, not held by
 * maintenance nor known to be inhibited (`inhibited`: the firing event ids whose push named an
 * inhibition), inside the scope.
 */
export function unackedCritical<T extends ActiveAlertLike>(
  active: readonly T[],
  scopeApps: ScopeApps,
  inhibited: ReadonlySet<string>,
): T[] {
  return active.filter(
    (a) =>
      a.state === 'FIRING' &&
      a.severity === 'critical' &&
      (a.held_by_maintenance === null || a.held_by_maintenance === undefined) &&
      !inhibited.has(a.event_id) &&
      (scopeApps === null || (a.app !== null && scopeApps.has(a.app.id))),
  );
}
