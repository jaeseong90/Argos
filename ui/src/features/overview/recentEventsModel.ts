// SPDX-License-Identifier: Apache-2.0
//
// Model of the overview's "recent events" strip (docs/15 §9.13 "최근 이벤트 띠"): deploys, restarts
// (instance start and stop), configuration changes and alert transitions of the last 24 hours,
// newest first. Sources, all existing APIs (no event is made up):
//   - `GET /apps/{appId}/events?type=deploy,start,stop,config` of the visible applications (at most
//     RECENT_EVENT_APPS of them, in display order: abnormal first);
//   - `last_deploy` of every row of `GET /overview` (so a deploy of an application beyond that cap
//     is still listed; the same deploy from both sources is listed once);
//   - `GET /alerts/events` of the environment: FIRING and RESOLVED transitions (every application;
//     only while the server evaluates alerts).
// Collected strings (names, titles, versions, rule names) stay Untrusted and render as text.
import type { AlertEvent } from '../../api/alerts';
import type { InstanceEvent } from '../../api/instances';
import type { OverviewApp } from '../../api/overview';
import type { Untrusted } from '../../api/untrusted';

/** Applications whose own events are asked (one request each, display order). */
export const RECENT_EVENT_APPS = 12;
/** The strip's window. */
export const RECENT_EVENT_WINDOW_MS = 24 * 60 * 60_000;
/** Alert transitions asked per refresh (one page, newest first). */
export const RECENT_ALERT_EVENTS = 50;

export type RecentEventKind = 'deploy' | 'start' | 'stop' | 'config' | 'firing' | 'resolved';

export interface RecentEvent {
  /** Unique in the list (the server's event id, or deploy:<app>:<ts> for a row's last deploy). */
  readonly id: string;
  readonly kind: RecentEventKind;
  readonly ts: number;
  readonly appId: number | null;
  readonly appName: Untrusted | null;
  /** Event title (deploy, config) or the rule name (alert transitions). */
  readonly title: Untrusted | null;
  readonly version: Untrusted | null;
  readonly severity: 'warn' | 'critical' | null;
  /** The alert event id (alert transitions): the history deep link. */
  readonly alertId: string | null;
}

function parseTs(value: string): number | null {
  const ts = Date.parse(value);
  return Number.isFinite(ts) ? ts : null;
}

const APP_EVENT_KINDS: ReadonlySet<string> = new Set(['deploy', 'start', 'stop', 'config']);

/** The events of one application (unknown types and unparsable times are left out). */
export function appEventItems(
  app: Pick<OverviewApp, 'app_id' | 'name'>,
  events: readonly InstanceEvent[],
): RecentEvent[] {
  const out: RecentEvent[] = [];
  for (const event of events) {
    const ts = parseTs(event.ts);
    if (ts === null || !APP_EVENT_KINDS.has(event.type)) {
      continue;
    }
    out.push({
      id: event.event_id,
      kind: event.type as RecentEventKind,
      ts,
      appId: app.app_id,
      appName: app.name,
      title: event.title,
      version: event.version,
      severity: null,
      alertId: null,
    });
  }
  return out;
}

/** The last deploy of every row (the overview answer), inside [from, to). */
export function rowDeployItems(
  apps: readonly OverviewApp[],
  from: number,
  to: number,
): RecentEvent[] {
  const out: RecentEvent[] = [];
  for (const app of apps) {
    const deploy = app.last_deploy;
    const ts = deploy === null ? null : parseTs(deploy.ts);
    if (deploy === null || ts === null || ts < from || ts >= to) {
      continue;
    }
    out.push({
      id: `deploy:${String(app.app_id)}:${String(ts)}`,
      kind: 'deploy',
      ts,
      appId: app.app_id,
      appName: app.name,
      title: null,
      version: deploy.version,
      severity: null,
      alertId: null,
    });
  }
  return out;
}

/** FIRING and RESOLVED alert transitions (the other states are not events of the strip). */
export function alertEventItems(events: readonly AlertEvent[]): RecentEvent[] {
  const out: RecentEvent[] = [];
  for (const event of events) {
    const ts = parseTs(event.ts);
    if (ts === null || (event.state !== 'FIRING' && event.state !== 'RESOLVED')) {
      continue;
    }
    out.push({
      id: event.event_id,
      kind: event.state === 'FIRING' ? 'firing' : 'resolved',
      ts,
      appId: event.app?.id ?? null,
      appName: event.app?.name ?? null,
      title: event.rule.name,
      version: null,
      severity: event.severity ?? null,
      alertId: event.event_id,
    });
  }
  return out;
}

/**
 * Every source in one list, newest first, at most `limit`: a server event once (by id), a row's
 * last deploy only when the application's own events do not list a deploy at that time.
 */
export function mergeRecentEvents(
  appEvents: readonly RecentEvent[],
  rowDeploys: readonly RecentEvent[],
  alertEvents: readonly RecentEvent[],
  limit: number,
): RecentEvent[] {
  const byId = new Map<string, RecentEvent>();
  const deployKeys = new Set<string>();
  for (const event of [...appEvents, ...alertEvents]) {
    byId.set(event.id, event);
    if (event.kind === 'deploy') {
      deployKeys.add(`${String(event.appId)}:${String(event.ts)}`);
    }
  }
  for (const deploy of rowDeploys) {
    if (!deployKeys.has(`${String(deploy.appId)}:${String(deploy.ts)}`)) {
      byId.set(deploy.id, deploy);
    }
  }
  return [...byId.values()]
    .sort((a, b) => b.ts - a.ts || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0))
    .slice(0, Math.max(0, limit));
}
