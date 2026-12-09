// SPDX-License-Identifier: Apache-2.0
//
// Facts of the dashboard header (docs/15 §9.13 "머리: 앱 이름·상태 알약(사유)·인스턴스 UP·버전·최근
// 배포"), all from existing answers (nothing is guessed):
//   - status: the application's state as the overview shows it (audit A-03: the same application
//     read "Warning" there and "Suspected down" here): the worst state of the application's
//     instances that are not archived (`GET /apps/{id}/instances`, DOWN > STALE > WARN > UP, the
//     rule of GET /overview `status`, docs/14 §4.2; DOWN without instances) — appStatus. Its WARN
//     reasons are the server's `warn_reasons` of the dashboard's WARN instances (ADR-0010 C-216
//     (2)). Until the instance list answers, the dashboard's own instances stand in (headerStatus);
//   - instances up of total: UP and WARN instances count as up (the overview's rule);
//   - version: the application version the running instances report (`GET /apps/{id}/instances`
//     `version`), the most common one and how many other versions run beside it;
//   - last deploy: the newest deploy event of the last 30 days (`GET /apps/{id}/events`);
//   - firing: the FIRING and ACKED alerts of the response (`firing[]`), critical first.
import type { DashboardInstance } from '../../../api/dashboard';
import type { Instance, InstanceEvent } from '../../../api/instances';
import { untrusted, type Untrusted } from '../../../api/untrusted';
import { normalizeStatus, type InstanceStatus } from '../../../components/StatusBadge';
import type { FiringRow } from '../sections/sectionsModel';

/** Window of the "last deploy" question. */
export const LAST_DEPLOY_WINDOW_MS = 30 * 24 * 60 * 60_000;

// Worst first (docs/15 §6.4, ADR-0011 C-321): DOWN > STALE > BUSY > WARN > UP.
const RANK: Readonly<Record<InstanceStatus | 'UNKNOWN', number>> = {
  DOWN: 0,
  STALE: 1,
  BUSY: 2,
  WARN: 3,
  UNKNOWN: 4,
  UP: 5,
};

export interface HeaderStatus {
  readonly status: InstanceStatus | 'UNKNOWN';
  /** WARN reason codes of the WARN instances (distinct, in order of appearance). */
  readonly warnReasons: readonly string[];
  /** Instances in DOWN or STALE. */
  readonly notUp: number;
  readonly up: number;
  readonly total: number;
}

/** The status of the dashboard's instances, or null without instances. */
export function headerStatus(instances: readonly DashboardInstance[]): HeaderStatus | null {
  if (instances.length === 0) {
    return null;
  }
  let worst: InstanceStatus | 'UNKNOWN' = 'UP';
  let up = 0;
  const reasons: string[] = [];
  for (const instance of instances) {
    const status = normalizeStatus(instance.state);
    if (RANK[status] < RANK[worst]) {
      worst = status;
    }
    if (status === 'UP' || status === 'WARN') {
      up += 1;
    }
    if (status === 'WARN') {
      for (const reason of instance.warn_reasons) {
        if (!reasons.includes(reason)) {
          reasons.push(reason);
        }
      }
    }
  }
  const notUp = instances.filter((instance) => {
    const status = normalizeStatus(instance.state);
    // "Not up" = DOWN, STALE and BUSY (docs/15 §6.4, C-321).
    return status === 'DOWN' || status === 'STALE' || status === 'BUSY';
  }).length;
  return { status: worst, warnReasons: reasons, notUp, up, total: instances.length };
}

/**
 * The application's state the way GET /overview reports it (OverviewService): the worst state of
 * the instances that are not archived, up = UP and WARN ones, DOWN without instances. The WARN
 * reasons come from the dashboard's instances (the instance list has none).
 */
export function appStatus(
  instances: readonly Instance[],
  dashboardInstances: readonly DashboardInstance[] = [],
): HeaderStatus {
  const live = instances.filter((instance) => instance.archived_at === null);
  if (live.length === 0) {
    return { status: 'DOWN', warnReasons: [], notUp: 0, up: 0, total: 0 };
  }
  let worst: InstanceStatus | 'UNKNOWN' = 'UP';
  let up = 0;
  let notUp = 0;
  for (const instance of live) {
    const status = normalizeStatus(instance.state);
    if (RANK[status] < RANK[worst]) {
      worst = status;
    }
    if (status === 'UP' || status === 'WARN') {
      up += 1;
    } else if (status === 'DOWN' || status === 'STALE' || status === 'BUSY') {
      notUp += 1;
    }
  }
  const reasons: string[] = [];
  if (worst === 'WARN') {
    for (const instance of dashboardInstances) {
      if (normalizeStatus(instance.state) !== 'WARN') {
        continue;
      }
      for (const reason of instance.warn_reasons) {
        if (!reasons.includes(reason)) {
          reasons.push(reason);
        }
      }
    }
  }
  return { status: worst, warnReasons: reasons, notUp, up, total: live.length };
}

export interface HeaderVersion {
  readonly version: Untrusted;
  /** Other versions running beside it (a rolling deploy). */
  readonly others: number;
}

/**
 * The application version of the running instances (not archived; UP or WARN when any is, else
 * all): the most common one (ties: the first in the list), or null when none reports one.
 */
export function headerVersion(instances: readonly Instance[]): HeaderVersion | null {
  const live = instances.filter((instance) => instance.archived_at === null);
  const running = live.filter((instance) => {
    const status = normalizeStatus(instance.state);
    return status === 'UP' || status === 'WARN';
  });
  const counts = new Map<string, number>();
  for (const instance of running.length > 0 ? running : live) {
    const version = instance.version;
    if (version !== null && version !== '') {
      counts.set(version, (counts.get(version) ?? 0) + 1);
    }
  }
  let best: string | null = null;
  let bestCount = 0;
  for (const [version, count] of counts) {
    if (count > bestCount) {
      best = version;
      bestCount = count;
    }
  }
  return best === null ? null : { version: untrusted(best), others: counts.size - 1 };
}

export interface HeaderDeploy {
  readonly ts: number;
  readonly version: Untrusted | null;
  readonly title: Untrusted | null;
}

/** The newest deploy of the events (the API answers newest first; sorted again to be sure). */
export function lastDeploy(events: readonly InstanceEvent[]): HeaderDeploy | null {
  let best: HeaderDeploy | null = null;
  for (const event of events) {
    if (event.type !== 'deploy') {
      continue;
    }
    const ts = Date.parse(event.ts);
    if (!Number.isFinite(ts) || (best !== null && ts <= best.ts)) {
      continue;
    }
    best = { ts, version: event.version, title: event.title };
  }
  return best;
}

export interface HeaderFiring {
  readonly critical: number;
  readonly warn: number;
  /** The first firing row (critical first, then the newest): its rule and deep link. */
  readonly top: FiringRow | null;
}

/** Counts by severity and the most severe firing row, or null when the server sends none. */
export function headerFiring(rows: readonly FiringRow[] | null): HeaderFiring | null {
  if (rows === null) {
    return null;
  }
  const critical = rows.filter((row) => row.severity === 'critical').length;
  const warn = rows.length - critical;
  const ordered = [...rows].sort(
    (a, b) =>
      (a.severity === 'critical' ? 0 : 1) - (b.severity === 'critical' ? 0 : 1) ||
      (b.since ?? 0) - (a.since ?? 0),
  );
  return { critical, warn, top: ordered[0] ?? null };
}
