// SPDX-License-Identifier: Apache-2.0
//
// The wall display (TV) mode of user-defined dashboards (docs/25 §4.2, ADR-0011 C-322): one
// dashboard full screen without the shell (`/dashboards/:id?tv=1`) or a rotation of several
// (`/dashboards/tv?ids=<id>,<id>…&interval=<s>`). A corner bar shows the dashboard's title, the
// rotation position, a clock and the last successful refresh; a band says "Disconnected" after two
// refreshes in a row failed (the dashboard is re-read every 15 seconds, the widgets keep their own
// 15-second refresh); a button switches the browser to full screen; the cursor hides after
// 3 seconds without a move. The session rules are unchanged: a signed-out wall display goes to
// the sign-in page and comes back to the same address (AuthGate `?next=`). Every title is user
// content and renders through SafeText (docs/16 §9).
import { useQuery } from '@tanstack/react-query';
import { useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useLocation } from 'react-router';

import { listApps } from '../../api/apps';
import { customDashboardKeys, getCustomDashboard } from '../../api/customDashboards';
import { errorInfo, isApiError } from '../../api/errors';
import { queryKeys } from '../../api/queryKeys';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import { carriedQuery } from '../../state/urlState';
import { useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';

import { DashboardGrid } from './DashboardGrid';
import { definitionVariables, parseDefinition, type Widget } from './definition';
import {
  cursorHidden,
  parseTvIds,
  parseTvInterval,
  rotationIndex,
  showDisconnected,
  untilNext,
} from './tv';
import type { WidgetEnv } from './widgets/data';
import { WidgetBody } from './widgets/WidgetBody';
import { useWidgetTitle } from './widgetTitle';

import './customDashboards.css';

/** How often the wall display re-reads the dashboard (the connection check). */
export const TV_REFRESH_MS = 15_000;

/** The glyph of the disconnection band (with its words, never colour alone). */
const BAND_GLYPH = '✕';

function noop(): void {
  // The wall display is read-only.
}

/** The clock of the corner bar, once a second. */
function useSecondClock(): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const timer = window.setInterval(() => {
      setNow(Date.now());
    }, 1_000);
    return () => {
      window.clearInterval(timer);
    };
  }, []);
  return now;
}

/** Moves closer together than this do not re-render the board. */
const MOVE_RESOLUTION_MS = 500;

/** Hides the cursor over the board after 3 seconds without a move. */
function useIdleCursor(now: number): { hidden: boolean; onPointerMove: () => void } {
  const [lastMove, setLastMove] = useState(() => Date.now());
  return {
    hidden: cursorHidden(now, lastMove),
    onPointerMove: () => {
      const at = Date.now();
      if (at - lastMove >= MOVE_RESOLUTION_MS) {
        setLastMove(at);
      }
    },
  };
}

/**
 * Refreshes that failed in a row since the last good one: the errors counted after the last
 * success (TanStack Query keeps both counts and times; the count at the last success is kept in
 * state, adjusted while rendering when a new success arrives).
 */
function useFailuresInARow(query: {
  readonly dataUpdatedAt: number;
  readonly errorUpdatedAt: number;
  readonly errorUpdateCount: number;
}): number {
  const [mark, setMark] = useState({ dataAt: 0, errors: 0 });
  if (query.dataUpdatedAt !== mark.dataAt) {
    setMark({ dataAt: query.dataUpdatedAt, errors: query.errorUpdateCount });
  }
  return query.errorUpdatedAt > query.dataUpdatedAt
    ? Math.max(0, query.errorUpdateCount - mark.errors)
    : 0;
}

function useFullscreen(): {
  readonly available: boolean;
  readonly active: boolean;
  toggle: () => void;
} {
  const [active, setActive] = useState(() => document.fullscreenElement != null);
  useEffect(() => {
    const onChange = (): void => {
      setActive(document.fullscreenElement != null);
    };
    document.addEventListener('fullscreenchange', onChange);
    return () => {
      document.removeEventListener('fullscreenchange', onChange);
    };
  }, []);
  const element = document.documentElement as Partial<Pick<HTMLElement, 'requestFullscreen'>>;
  const available = typeof element.requestFullscreen === 'function';
  return {
    available,
    active,
    toggle: () => {
      if (document.fullscreenElement != null) {
        void document.exitFullscreen().catch(() => undefined);
      } else {
        void element.requestFullscreen?.call(document.documentElement).catch(() => undefined);
      }
    },
  };
}

export interface TvBoardProps {
  readonly dashboardId: string;
  /** Position in a rotation (1-based) and its length, with the seconds until the next one. */
  readonly rotation?: { readonly position: number; readonly count: number; readonly nextS: number };
}

/** One dashboard on the wall. */
export function TvBoard({ dashboardId, rotation }: TvBoardProps) {
  const { t } = useTranslation(['common', 'dashboards']);
  const format = useFormat();
  const now = useSecondClock();
  const cursor = useIdleCursor(now);
  const fullscreen = useFullscreen();
  const { queryRange, live } = useTimeRange();
  const { state } = useUrlState();
  const carried = carriedQuery(state);
  const titleOf = useWidgetTitle();
  const query = useQuery({
    queryKey: customDashboardKeys.detail(dashboardId),
    queryFn: ({ signal }) => getCustomDashboard(dashboardId, signal),
    refetchInterval: TV_REFRESH_MS,
    refetchIntervalInBackground: true,
    retry: false,
  });
  const apps = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
  });
  const appsById = useMemo(
    () => new Map((apps.data?.data ?? []).map((app) => [app.app_id, app])),
    [apps.data],
  );

  // Refresh outcomes in a row: the disconnection band and the last update.
  const failures = useFailuresInARow(query);
  const lastOk = query.dataUpdatedAt > 0 ? query.dataUpdatedAt : null;

  const definition = query.data === undefined ? null : parseDefinition(query.data.definition);
  const variables = useMemo(
    () =>
      definition === null
        ? { apps: [], env: null, instance: null }
        : definitionVariables(definition),
    [definition],
  );
  const env: WidgetEnv = {
    range: queryRange,
    kind: state.kind,
    variables,
    appsById,
    live,
    carried,
  };
  const disconnected = showDisconnected(failures);
  const exitHref = `/dashboards/${encodeURIComponent(dashboardId)}`;

  let body;
  if (query.isPending) {
    body = <LoadingState variant="chart" slowHint="wait" />;
  } else if (query.data === undefined) {
    const notFound =
      isApiError(query.error) && (query.error.status === 404 || query.error.status === 400);
    body = notFound ? (
      <EmptyState
        title={t('dashboards:view.notFound.title')}
        description={t('dashboards:view.notFound.description')}
        data-testid="tv-not-found"
      />
    ) : (
      <ErrorState
        error={errorInfo(query.error)}
        onRetry={() => {
          void query.refetch();
        }}
      />
    );
  } else if (definition === null) {
    body = (
      <EmptyState
        title={t('dashboards:view.unreadable.title')}
        description={t('dashboards:view.unreadable.description')}
      />
    );
  } else {
    body = (
      <DashboardGrid
        widgets={definition.widgets}
        editing={false}
        selectedId={null}
        onLayoutChange={noop}
        onSelect={noop}
        onRemove={noop}
        announce={noop}
        titleOf={titleOf}
        typeLabel={(widget: Widget) => t(`dashboards:types.${widget.type}`)}
        renderBody={(widget, height) => (
          <WidgetBody widget={widget} title={titleOf(widget)} env={env} height={height} />
        )}
      />
    );
  }

  return (
    <section
      className={`tv-board${cursor.hidden ? ' tv-board--idle' : ''}`}
      data-testid="tv-board"
      data-dashboard={dashboardId}
      data-disconnected={disconnected ? 'true' : 'false'}
      aria-labelledby="tv-board-title"
      onPointerMove={cursor.onPointerMove}
    >
      <header className="tv-bar">
        <h1 id="tv-board-title" className="tv-bar__title" data-testid="tv-title">
          {query.data === undefined ? (
            t('dashboards:view.fallbackTitle')
          ) : (
            <SafeText value={query.data.title} />
          )}
        </h1>
        {rotation === undefined ? null : (
          <span className="tv-bar__rotation" data-testid="tv-rotation">
            {t('dashboards:tv.rotation', {
              position: rotation.position,
              total: rotation.count,
              next: rotation.nextS,
            })}
          </span>
        )}
        <span className="tv-bar__spacer" />
        <span className="tv-bar__updated" data-testid="tv-updated">
          {lastOk === null
            ? t('dashboards:tv.waiting')
            : t('dashboards:tv.updated', { time: format.time(lastOk) })}
        </span>
        <time
          className="tv-bar__clock"
          dateTime={new Date(now).toISOString()}
          data-testid="tv-clock"
        >
          {format.time(now)}
        </time>
        {fullscreen.available ? (
          <button
            type="button"
            className="control-button tv-bar__button"
            onClick={fullscreen.toggle}
            data-testid="tv-fullscreen"
          >
            {fullscreen.active ? t('dashboards:tv.exitFullscreen') : t('dashboards:tv.fullscreen')}
          </button>
        ) : null}
        <Link to={exitHref} className="control-button tv-bar__button" data-testid="tv-exit">
          {t('dashboards:tv.exit')}
        </Link>
      </header>
      {disconnected ? (
        <div className="tv-band" role="alert" data-testid="tv-disconnected">
          <span aria-hidden="true">{BAND_GLYPH}</span> {t('dashboards:tv.disconnected')}
          {lastOk === null
            ? null
            : ` ${t('dashboards:tv.lastGood', { time: format.time(lastOk) })}`}
        </div>
      ) : null}
      <div className="tv-board__body">{body}</div>
    </section>
  );
}

/** `/dashboards/:id?tv=1`: one dashboard on the wall. */
export function TvDashboard({ dashboardId }: { readonly dashboardId: string }) {
  return <TvBoard dashboardId={dashboardId} />;
}

/** `/dashboards/tv?ids=…&interval=…`: several dashboards in turn. */
export function TvRotationPage() {
  const { t } = useTranslation(['common', 'dashboards']);
  const location = useLocation();
  const params = new URLSearchParams(location.search);
  const ids = parseTvIds(params.get('ids'));
  const interval = parseTvInterval(params.get('interval'));
  const [started] = useState(() => Date.now());
  const now = useSecondClock();
  if (ids.length === 0) {
    return (
      <section className="tv-board" data-testid="tv-board" data-state="empty">
        <EmptyState
          title={t('dashboards:tv.noIds.title')}
          description={t('dashboards:tv.noIds.description')}
          actions={[]}
          data-testid="tv-no-ids"
        />
        <Link to="/dashboards" className="control-button">
          {t('dashboards:view.back')}
        </Link>
      </section>
    );
  }
  const elapsed = now - started;
  const index = rotationIndex(elapsed, interval, ids.length);
  const id = ids[index] ?? ids[0] ?? '';
  return (
    <TvBoard
      key={id}
      dashboardId={id}
      rotation={
        ids.length > 1
          ? {
              position: index + 1,
              count: ids.length,
              nextS: Math.ceil(untilNext(elapsed, interval) / 1000),
            }
          : undefined
      }
    />
  );
}
