// SPDX-License-Identifier: Apache-2.0
//
// "Recent events" of the overview (docs/15 §9.13 "최근 이벤트 띠"): deploys, restarts, configuration
// changes and alert transitions of the last 24 hours, newest first (recentEventsModel.ts for the
// sources). The tile view shows them as a strip under the tiles (up to 8, four per line); the
// table view, whose 30 rows must fit 1366×768 without a scroll (T-E2E-090), shows the newest 3 in
// the right column. An application event opens the application's dashboard, an alert transition
// that alert in the history. Every request goes through the API wrappers (api/instances,
// api/alerts) and refreshes once a minute; a failed source leaves the others on screen.
import { useQueries, useQuery, type UseQueryResult } from '@tanstack/react-query';
import { useMemo, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { listAlertEvents } from '../../api/alerts';
import type { Enveloped } from '../../api/client';
import { instanceKeys, listInstanceEvents, type InstanceEvent } from '../../api/instances';
import type { OverviewApp } from '../../api/overview';
import { ruleDisplayName } from '../../components/ruleName';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { useClock } from '../../state/useTimeRange';

import {
  alertEventItems,
  appEventItems,
  mergeRecentEvents,
  RECENT_ALERT_EVENTS,
  RECENT_EVENT_APPS,
  RECENT_EVENT_WINDOW_MS,
  rowDeployItems,
  type RecentEvent,
  type RecentEventKind,
} from './recentEventsModel';

/** Refresh of the strip (events are minutes apart; the overview's 10 s poll is for values). */
const EVENTS_REFRESH_MS = 60_000;
const MINUTE = 60_000;
/** Events kept for the strip (two lines of four) and the right column. */
export const STRIP_EVENTS = 8;
export const PANEL_EVENTS = 3;

export interface RecentEventsData {
  readonly events: readonly RecentEvent[];
  readonly status: 'loading' | 'ready' | 'failed';
  /** Applications beyond RECENT_EVENT_APPS: only their last deploy is listed. */
  readonly partial: boolean;
}

/**
 * The events of the visible applications (`apps` in display order) of the environment. Alert
 * transitions are asked only while the server evaluates alerts (`alertsAvailable`).
 */
export function useRecentEvents(
  apps: readonly OverviewApp[],
  env: string | undefined,
  alertsAvailable: boolean,
): RecentEventsData {
  const clock = useClock(EVENTS_REFRESH_MS);
  const to = Math.ceil(clock / MINUTE) * MINUTE;
  const from = to - RECENT_EVENT_WINDOW_MS;
  const asked = apps.slice(0, RECENT_EVENT_APPS);
  const appResults = useQueries({
    queries: asked.map((app) => ({
      queryKey: instanceKeys.events(app.app_id, { from, to }),
      queryFn: ({ signal }: { signal: AbortSignal }) =>
        listInstanceEvents(app.app_id, { from, to }, signal),
      staleTime: EVENTS_REFRESH_MS,
      retry: false,
    })),
    combine: combineAppEvents,
  });
  const alertResult = useQuery({
    queryKey: ['overview', 'recent-alert-events', env ?? null, from, to] as const,
    queryFn: ({ signal }) =>
      listAlertEvents(
        {
          from,
          to,
          appId: null,
          env: env ?? null,
          severity: 'all',
          state: 'all',
          ruleId: null,
          failedOnly: false,
          limit: RECENT_ALERT_EVENTS,
        },
        null,
        signal,
      ),
    enabled: alertsAvailable,
    staleTime: EVENTS_REFRESH_MS,
    retry: false,
  });

  const lists = appResults.lists;
  const alertData = alertResult.data;
  const events = useMemo(() => {
    const own = apps
      .slice(0, RECENT_EVENT_APPS)
      .flatMap((app, index) => appEventItems(app, lists[index] ?? []));
    return mergeRecentEvents(
      own,
      rowDeployItems(apps, from, to),
      alertEventItems(alertData?.data ?? []),
      STRIP_EVENTS,
    );
  }, [apps, lists, from, to, alertData]);

  const alertFailed = alertsAvailable && alertResult.isError;
  const alertPending = alertsAvailable && alertResult.isPending && !alertResult.isError;
  const sources = asked.length + (alertsAvailable ? 1 : 0);
  const failed =
    sources > 0 && appResults.failed === asked.length && (!alertsAvailable || alertFailed);
  const loading = appResults.pending > 0 || alertPending;
  let status: RecentEventsData['status'] = 'ready';
  if (events.length === 0 && failed) {
    status = 'failed';
  } else if (events.length === 0 && loading) {
    status = 'loading';
  }
  return { events, status, partial: apps.length > RECENT_EVENT_APPS };
}

interface CombinedAppEvents {
  /** The events of each asked application, in order (empty until its answer arrives). */
  readonly lists: readonly (readonly InstanceEvent[])[];
  readonly failed: number;
  readonly pending: number;
}

/**
 * Combines the per-application answers (a module-level function, so TanStack Query keeps the
 * combined object while the answers are unchanged and the merge below runs only on new data).
 */
function combineAppEvents(
  results: readonly UseQueryResult<Enveloped<InstanceEvent[]>>[],
): CombinedAppEvents {
  return {
    lists: results.map((result) => result.data?.data ?? []),
    failed: results.filter((result) => result.isError).length,
    pending: results.filter((result) => result.isPending && !result.isError).length,
  };
}

export interface RecentEventsProps {
  readonly data: RecentEventsData;
  /** 'strip' under the tiles, 'panel' in the right column (the table view). */
  readonly variant: 'strip' | 'panel';
  readonly appHref: (appId: number) => string;
  readonly alertHref: (alertId: string) => string;
  readonly now: number;
}

const KIND_TONE: Readonly<Record<RecentEventKind, string>> = {
  deploy: 'deploy',
  start: 'neutral',
  stop: 'neutral',
  config: 'neutral',
  firing: 'firing',
  resolved: 'resolved',
};

export function RecentEvents({ data, variant, appHref, alertHref, now }: RecentEventsProps) {
  const { t } = useTranslation(['common', 'overview']);
  const shown = data.events.slice(0, variant === 'strip' ? STRIP_EVENTS : PANEL_EVENTS);
  let body: ReactNode;
  if (data.status === 'loading') {
    body = (
      <div className="overview-events__skeleton" role="status" aria-busy="true">
        <span className="visually-hidden">{t('component.loading.label')}</span>
        {Array.from({ length: variant === 'strip' ? 4 : PANEL_EVENTS }, (_, index) => (
          <span key={index} className="overview-skeleton overview-skeleton--event" />
        ))}
      </div>
    );
  } else if (data.status === 'failed') {
    body = (
      <p className="overview-panel__note" data-testid="overview-events-failed">
        {t('overview:events.failed')}
      </p>
    );
  } else if (shown.length === 0) {
    body = (
      <p className="overview-panel__note" data-testid="overview-events-empty">
        {t('overview:events.empty')}
      </p>
    );
  } else {
    body = (
      <ul className="overview-events__list" data-testid="overview-events-list">
        {shown.map((event) => {
          const href =
            event.alertId !== null
              ? alertHref(event.alertId)
              : event.appId === null
                ? null
                : appHref(event.appId);
          const content = <EventContent event={event} now={now} />;
          return (
            <li
              key={event.id}
              className={`overview-event overview-event--${KIND_TONE[event.kind]}${event.kind === 'firing' && event.severity === 'critical' ? ' overview-event--critical' : ''}`}
              data-testid="overview-event"
              data-kind={event.kind}
              data-ts={new Date(event.ts).toISOString()}
            >
              {href === null ? (
                <span className="overview-event__body">{content}</span>
              ) : (
                <Link to={href} className="overview-event__body">
                  {content}
                </Link>
              )}
            </li>
          );
        })}
      </ul>
    );
  }
  return (
    <section
      className={`overview-panel overview-events overview-events--${variant}`}
      aria-labelledby={`overview-events-title-${variant}`}
      data-testid="overview-events"
      data-state={data.status}
      data-variant={variant}
    >
      <div className="overview-panel__head">
        <h2 id={`overview-events-title-${variant}`} className="overview-panel__title">
          {t('overview:events.title')}
        </h2>
        {variant === 'strip' ? (
          <span className="overview-panel__hint">{t('overview:events.kinds')}</span>
        ) : null}
      </div>
      {body}
      {data.partial && variant === 'strip' && data.status === 'ready' ? (
        <p className="overview-panel__note" data-testid="overview-events-partial">
          {t('overview:events.partial', { count: RECENT_EVENT_APPS })}
        </p>
      ) : null}
    </section>
  );
}

function EventContent({ event, now }: { readonly event: RecentEvent; readonly now: number }) {
  const { t } = useTranslation(['common', 'overview']);
  const format = useFormat();
  let text: ReactNode;
  switch (event.kind) {
    case 'deploy':
      text =
        event.version !== null ? (
          <>
            {t('overview:events.deployed')} <SafeText value={event.version} showTitle={false} />
          </>
        ) : event.title !== null ? (
          <SafeText value={event.title} showTitle={false} />
        ) : (
          t('overview:events.deployedNoVersion')
        );
      break;
    case 'start':
      text = t('overview:events.started');
      break;
    case 'stop':
      text = t('overview:events.stopped');
      break;
    case 'config':
      text =
        event.title !== null ? (
          <SafeText value={event.title} showTitle={false} />
        ) : (
          t('overview:events.config')
        );
      break;
    case 'firing':
    case 'resolved':
      text = (
        <>
          {event.kind === 'firing' ? t('overview:events.firing') : t('overview:events.resolved')}{' '}
          {/* A rule with its template name reads in the screen language (round 4). */}
          {event.title === null ? null : (
            <SafeText value={ruleDisplayName(t, event.title)} showTitle={false} />
          )}
        </>
      );
      break;
  }
  return (
    <>
      <span className="overview-event__mark" aria-hidden="true">
        <EventIcon kind={event.kind} />
      </span>
      <span className="overview-event__text">
        <span className="overview-event__meta">
          <time
            dateTime={new Date(event.ts).toISOString()}
            title={format.dateTimeWithOffset(event.ts)}
          >
            {format.relative(event.ts, now)}
          </time>
          {event.appName === null ? null : (
            <>
              <span aria-hidden="true"> · </span>
              <SafeText value={event.appName} showTitle={false} />
            </>
          )}
        </span>
        <span className="overview-event__title">{text}</span>
      </span>
    </>
  );
}

/** 16 px line icon of an event kind (decorative; the text says what happened). */
function EventIcon({ kind }: { readonly kind: RecentEventKind }) {
  let path: string;
  switch (kind) {
    case 'deploy':
      path = 'M12 16V4M7 9l5-5 5 5M5 20h14';
      break;
    case 'start':
    case 'stop':
      path = 'M20 12a8 8 0 1 1-2.34-5.66M20 4v5h-5';
      break;
    case 'config':
      path = 'M4 7h10M18 7h2M4 17h4M12 17h8M14 5v4M8 15v4';
      break;
    case 'firing':
      path = 'M6 16v-5a6 6 0 0 1 12 0v5l2 2H4zM10 21h4';
      break;
    case 'resolved':
      path = 'M5 12l5 5 9-10';
      break;
  }
  return (
    <svg
      width="14"
      height="14"
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="2"
      strokeLinecap="round"
      strokeLinejoin="round"
      focusable="false"
    >
      <path d={path} />
    </svg>
  );
}
