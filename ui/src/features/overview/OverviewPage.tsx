// SPDX-License-Identifier: Apache-2.0
//
// Overview /overview (docs/15 §9.1, §9.13, 05 §2.10, F-U17, WO-31, ADR-0010 C-264 (1)): every
// application of the environment and group filter with its status (worst instance), instances
// up/total, TPS, p95, error rate, active and running batches, firing alerts by severity, last
// deploy and one-hour trends, as tiles or as the dense table; the status summary pills; the
// all-application firing panel, the running batches and the collection server on the right; the
// recent events (deploys, restarts, configuration changes, alert transitions). The screen after
// sign-in (route `/`), also the kiosk status board (`?kiosk=1`, F-U21).
//
// Views: without a stored choice the tiles show up to 12 visible applications and the table above
// (viewPreference.ts); a click on the view switch is remembered per browser. The table keeps the
// 1366×768 rule of 30 rows without any scroll (T-E2E-090): it has no header row of its own, so the
// status summary sits at the top of the right column and the recent events below the server panel
// (the newest 3); the tile view has the header row (title, summary) and the events strip below.
//
// Data: `GET /overview` (last 5 minutes and the last hour per minute; the API takes no time range)
// every 10 s while the tab is visible, and in live mode or kiosk the `overview` topic every 5 s on
// top of it (mergeLive, ADR-0010 C-213 (3)), with exactly the parameters of the shell's own live
// subscription (routes/liveStatus.ts), so WsManager shares one server subscription. Abnormal
// applications are pinned on top whatever the sort (sortOverview). A row or tile opens the
// application's dashboard with the global keys (time range, live, kind, env, kiosk). Shared state
// is URL state (OverviewQ: env, group, kind, sort); the tile/table choice is a browser preference.
import { useQuery } from '@tanstack/react-query';
import { useCallback, useEffect, useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { listApps } from '../../api/apps';
import { errorInfo } from '../../api/errors';
import { useFiringAlertsQuery, useOverviewQuery } from '../../api/overview';
import { queryKeys } from '../../api/queryKeys';
import { untrusted } from '../../api/untrusted';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState, SLOW_LOADING_MS } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { Segmented } from '../../components/Segmented';
import type { PushFrame } from '../../realtime/frames';
import { useTopic } from '../../realtime/hooks';
import { hrefWithState } from '../../routes/navigation';
import { screenById, screenPath } from '../../routes/screens';
import { seesAllApps, useAppAccess } from '../../state/permissions';
import { useTeamFilter } from '../../state/teamFilter';
import { AlertsQ, carriedState, defaultState, OverviewQ, writeQuery } from '../../state/urlState';
import { useClock } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';

import { BatchPanel } from './BatchPanel';
import { DatabaseStatusLine } from './DatabaseStatusLine';
import { firingAlerts } from './firingAlerts';
import { FiringPanel } from './FiringPanel';
import { GroupSelect } from './GroupSelect';
import { mergeLive, parseOverviewPush, type OverviewPush } from './mergeLive';
import { finite, statusSummary } from './model';
import { NetworkStatusLine } from './NetworkStatusLine';
import { OverviewCards } from './OverviewCards';
import { OverviewKpis } from './OverviewKpis';
import { OverviewTable } from './OverviewTable';
import { RecentEvents, useRecentEvents } from './RecentEvents';
import { ServerHealthPanel } from './ServerHealthPanel';
import {
  DEFAULT_OVERVIEW_SORT,
  nextOverviewSort,
  OVERVIEW_SORT_IDS,
  overviewSortFromUrl,
  sortOverview,
  type OverviewSort,
  type OverviewSortId,
} from './sortOverview';
import { StatusSummary } from './StatusSummary';
import {
  defaultOverviewView,
  readOverviewView,
  writeOverviewView,
  type OverviewView,
} from './viewPreference';

import './overviewPage.css';

/** The two views of the overview, tiles first (the default for up to 12 applications). */
const VIEW_OPTIONS = ['cards', 'table'] as const satisfies readonly OverviewView[];

const SORT_ASC_MARK = '▲';
const SORT_DESC_MARK = '▼';

const SORT_LABEL_KEYS = {
  status: 'overview:sort.status',
  error_rate: 'overview:sort.errorRate',
  p95: 'overview:sort.p95',
  firing: 'overview:sort.firing',
} as const satisfies Record<OverviewSortId, string>;

/** Tiles of the loading skeleton (two lines at 1366 px). */
const SKELETON_TILES = 6;

/** Testid suffix of a sort field (error_rate → error-rate). */
export function sortTestId(id: OverviewSortId): string {
  return `overview-sort-${id.replace('_', '-')}`;
}

interface PushState {
  readonly key: string | null;
  readonly push: OverviewPush | null;
}

export function OverviewPage() {
  const { t } = useTranslation(['common', 'overview', 'shell']);
  const appAccess = useAppAccess();
  const navigate = useNavigate();
  const { state, set } = useUrlState(OverviewQ);
  const env = state.env;
  const group = state.group;
  const kind = state.kind;
  // The viewer's team filter (ADR-0010 C-284 (3)): the server keeps the team's applications.
  const teamFilter = useTeamFilter();
  const team = teamFilter.param;
  const query = useOverviewQuery({ env, group, kind, team }, teamFilter.ready);
  const now = useClock(30_000);

  // Group options: the distinct groups of the applications (the shell's cached app list).
  const appsQuery = useQuery({
    queryKey: queryKeys.apps.list(),
    queryFn: () => listApps(),
    staleTime: 60_000,
  });
  const groups = useMemo(() => {
    const names = new Set<string>();
    for (const app of appsQuery.data?.data ?? []) {
      if (app.group !== null && (env === undefined || app.env === env)) {
        names.add(app.group);
      }
    }
    if (group !== undefined) {
      names.add(group);
    }
    // Only groups the URL can carry (OverviewQ group pattern); the server takes the same value.
    return [...names].filter((name) => OverviewQ.group.schema.safeParse(name).success);
  }, [appsQuery.data, env, group]);

  // Live: the overview topic with the shell's parameters (shared subscription).
  const realtime = state.live || state.kiosk;
  const pushKey = realtime ? `overview:${env ?? ''}` : null;
  const [pushState, setPushState] = useState<PushState>({ key: null, push: null });
  const push = pushState.key === pushKey ? pushState.push : null;
  const refetch = query.refetch;
  useTopic('overview', realtime ? (env === undefined ? {} : { env }) : null, {
    onData: (frame: PushFrame) => {
      const parsed = parseOverviewPush(frame.t, frame.data);
      if (parsed !== null) {
        setPushState({ key: pushKey, push: parsed });
      }
    },
    onResync: () => {
      void refetch();
    },
  });

  const data = query.data;
  const restAt = data === undefined ? null : Date.parse(data.meta.generated_at);
  const apps = useMemo(
    () =>
      mergeLive(
        data?.data.apps ?? [],
        push,
        restAt === null || Number.isNaN(restAt) ? null : restAt,
      ),
    [data, push, restAt],
  );
  const urlSort = overviewSortFromUrl(state.sort);
  const sort: OverviewSort = urlSort ?? DEFAULT_OVERVIEW_SORT;
  const sortedRows = useMemo(() => sortOverview(apps, urlSort), [apps, urlSort]);
  // "Need attention" key figure (tile view): only the pinned (abnormal) applications, screen state.
  const [attentionOnly, setAttentionOnly] = useState(false);
  const attentionCount = useMemo(() => sortedRows.filter((row) => row.pinned).length, [sortedRows]);
  const ordered = useMemo(() => sortedRows.map((row) => row.app), [sortedRows]);
  const summary = useMemo(() => statusSummary(apps), [apps]);

  // The stored choice, else the default for the number of visible applications (C-264 (1)).
  const [stored, setStored] = useState<OverviewView | null>(readOverviewView);
  const view: OverviewView =
    stored ?? (data === undefined ? 'cards' : defaultOverviewView(sortedRows.length));
  const chooseView = (next: OverviewView): void => {
    setStored(next);
    writeOverviewView(next);
  };
  const filterAttention = view === 'cards' && attentionOnly && attentionCount > 0;
  const rows = useMemo(
    () => (filterAttention ? sortedRows.filter((row) => row.pinned) : sortedRows),
    [filterAttention, sortedRows],
  );

  const applySort = useCallback(
    (next: OverviewSort) => {
      set({ sort: `${next.id}:${next.desc ? 'desc' : 'asc'}` });
    },
    [set],
  );

  // Links carry the global keys (docs/15 §5): time range, live, kind, env, kiosk.
  const hrefOf = useCallback(
    (appId: number) => hrefWithState(screenPath(screenById('dashboard'), appId), state),
    [state],
  );
  const activeHref = useCallback(
    (appId: number) =>
      hrefWithState(screenPath(screenById('active'), appId), { ...state, kind: 'BATCH' }),
    [state],
  );
  const openApp = useCallback(
    (appId: number) => {
      void navigate(hrefOf(appId));
    },
    [hrefOf, navigate],
  );
  const historyHref = useCallback(
    (alertId: string | null, rowState?: string | null) => {
      // An event id the URL cannot carry opens the firing list without the highlight.
      const alert =
        alertId !== null && AlertsQ.alert.schema.safeParse(alertId).success ? alertId : undefined;
      // An acknowledged row opens the acknowledged alerts (ADR-0010 C-226 (8)); every other row
      // and the panel link open the firing ones.
      const filter = rowState?.toUpperCase() === 'ACKED' ? 'acked' : 'firing';
      const search = writeQuery(AlertsQ, {
        ...defaultState(AlertsQ),
        ...carriedState(state),
        state: filter,
        alert,
      });
      return `/alerts?${search}`;
    },
    [state],
  );
  // An alert transition of the events opens that event in the full history (any state).
  const eventAlertHref = useCallback(
    (alertId: string) => {
      const alert = AlertsQ.alert.schema.safeParse(alertId).success ? alertId : undefined;
      const search = writeQuery(AlertsQ, {
        ...defaultState(AlertsQ),
        ...carriedState(state),
        alert,
      });
      return `/alerts?${search}`;
    },
    [state],
  );

  // GroupSelect offers only names of the URL pattern and FiringPanel sends the environment as a
  // query parameter only: both are passed as plain strings (like the top bar's EnvSelect).
  const groupValue: string | null = group ?? null;
  const envParam: string | undefined = env;

  // The active alert list of the firing panel (the same query, shared): its severity split is
  // the firing key figure's (round 4: one strip says it, the panel lists the alerts).
  const firingQuery = useFiringAlertsQuery(
    envParam,
    finite(data?.data.alerts_firing_total) !== null,
    team,
  );
  const firingSplit = useMemo(
    () => (firingQuery.data === undefined ? null : firingAlerts(firingQuery.data)),
    [firingQuery.data],
  );

  // Alert transitions only while the server evaluates alerts (the firing total is not null).
  const events = useRecentEvents(
    ordered,
    envParam,
    finite(data?.data.alerts_firing_total) !== null,
  );

  const filtered = env !== undefined || group !== undefined;
  const clearFilters = (): void => {
    set({ env: undefined, group: undefined }, { replace: false });
  };

  const viewSwitch = (
    <Segmented<OverviewView>
      ariaLabel={t('overview:view.label')}
      value={view}
      onChange={chooseView}
      options={VIEW_OPTIONS.map((option) => ({
        value: option,
        label: option === 'table' ? t('overview:view.table') : t('overview:view.cards'),
        'data-testid': `overview-view-${option}`,
      }))}
      data-testid="overview-view"
    />
  );

  const toolbar = (
    <div className="overview-toolbar">
      <GroupSelect
        groups={groups}
        value={groupValue}
        onChange={(next) => {
          set({ group: next === null ? undefined : untrusted(next) }, { replace: false });
        }}
      />
      <div className="overview-toolbar__group" role="group" aria-label={t('overview:sort.label')}>
        <span className="overview-toolbar__label" aria-hidden="true">
          {t('overview:sort.label')}
        </span>
        <span className="segmented" title={t('overview:sort.pinnedHint')}>
          {OVERVIEW_SORT_IDS.map((id) => {
            const active = sort.id === id;
            return (
              <button
                key={id}
                type="button"
                className={`segmented__option${active ? ' segmented__option--checked' : ''}`}
                aria-pressed={active}
                onClick={() => {
                  applySort(nextOverviewSort(sort, id));
                }}
                data-testid={sortTestId(id)}
                data-desc={active ? String(sort.desc) : undefined}
              >
                {t(SORT_LABEL_KEYS[id])}
                {active ? (
                  <span className="overview-toolbar__mark" aria-hidden="true">
                    {sort.desc ? SORT_DESC_MARK : SORT_ASC_MARK}
                  </span>
                ) : null}
              </button>
            );
          })}
        </span>
      </div>
      {view === 'table' ? viewSwitch : null}
    </div>
  );

  let body: ReactNode;
  let pageState: 'loading' | 'error' | 'empty' | 'ready';
  if (data === undefined) {
    pageState = query.isError ? 'error' : 'loading';
    body = query.isError ? (
      <ErrorState
        error={errorInfo(query.error)}
        onRetry={() => {
          void refetch();
        }}
        onClearFilters={filtered ? clearFilters : undefined}
        data-testid="overview-error"
      />
    ) : view === 'table' ? (
      <LoadingState variant="table" rows={12} slowHint="wait" data-testid="overview-loading" />
    ) : (
      <TileSkeleton />
    );
  } else if (rows.length === 0 && !filtered && !seesAllApps(appAccess)) {
    // A listed user with nothing assigned (ADR-0010 C-276): who to ask, not "install an agent".
    pageState = 'empty';
    body = (
      <EmptyState
        title={t('shell:noApps.title')}
        description={t('shell:noApps.description')}
        data-testid="overview-no-apps"
      />
    );
  } else if (rows.length === 0) {
    pageState = 'empty';
    // The team filter of the top bar narrows the list (C-284 (3)): say so and offer every team,
    // instead of "no application has connected yet" while applications exist.
    const teamNarrowed = teamFilter.param !== undefined;
    let description = t('overview:page.empty.noFilter');
    if (teamNarrowed) {
      description = t('overview:page.empty.team');
    } else if (filtered) {
      description = t('overview:page.empty.description');
    }
    body = (
      <>
        {toolbar}
        <EmptyState
          title={t('overview:page.empty.title')}
          description={description}
          onClearFilters={filtered ? clearFilters : undefined}
          actions={
            teamNarrowed
              ? [
                  {
                    label: t('overview:page.empty.allTeams'),
                    onClick: () => {
                      teamFilter.set('all');
                    },
                    primary: true,
                    'data-testid': 'overview-empty-all-teams',
                  },
                ]
              : undefined
          }
          data-testid="overview-empty"
        />
      </>
    );
  } else {
    pageState = 'ready';
    body =
      view === 'table' ? (
        <OverviewTable
          rows={rows}
          sort={sort}
          onSort={applySort}
          hrefOf={hrefOf}
          onOpen={openApp}
          toolbar={toolbar}
          now={now}
        />
      ) : (
        <>
          <div className="overview-page__cards-toolbar">{toolbar}</div>
          <OverviewCards rows={rows} hrefOf={hrefOf} now={now} />
        </>
      );
  }

  const ready = data !== undefined;
  return (
    <section
      className="overview-page"
      data-testid="overview-page"
      data-state={pageState}
      data-view={view}
      data-view-source={stored === null ? 'default' : 'stored'}
      data-live={push === null ? undefined : new Date(push.t).toISOString()}
      aria-labelledby="overview-title"
    >
      {view === 'cards' ? (
        <div className="overview-page__header">
          <PageHeader
            titleId="overview-title"
            title={t('overview:page.title')}
            actions={viewSwitch}
            description={
              <span title={t('overview:page.basisTitle')} data-testid="overview-basis">
                {t('overview:page.description')}
              </span>
            }
            inlineDescription
          />
          {data !== undefined ? (
            <OverviewKpis
              apps={apps}
              summary={summary}
              attention={attentionCount}
              firingTotal={finite(data.data.alerts_firing_total)}
              firingSplit={firingSplit}
              attentionOnly={filterAttention}
              onAttention={() => {
                setAttentionOnly(!filterAttention);
              }}
              firingHref={historyHref(null)}
              mapHref={hrefWithState(screenPath(screenById('global-map')), state)}
              onSortErrorRate={() => {
                applySort({ id: 'error_rate', desc: true });
              }}
              onSortStatus={() => {
                applySort({ id: 'status', desc: false });
              }}
            />
          ) : null}
        </div>
      ) : (
        <h1 id="overview-title" className="visually-hidden">
          {t('overview:page.title')}
        </h1>
      )}
      <div className="overview-page__main">
        {data !== undefined && query.isError ? (
          <ErrorState
            compact
            error={errorInfo(query.error)}
            onRetry={() => {
              void refetch();
            }}
            data-testid="overview-refresh-error"
          />
        ) : null}
        {data?.meta.truncated === true ? (
          <Notice tone="muted" data-testid="overview-truncated">
            {t('overview:page.truncated', { count: data.data.apps.length })}
          </Notice>
        ) : null}
        {filterAttention ? (
          <Notice
            data-testid="overview-attention-filter"
            actions={
              <button
                type="button"
                className="control-button"
                onClick={() => {
                  setAttentionOnly(false);
                }}
                data-testid="overview-attention-clear"
              >
                {t('overview:kpi.attention.showAll')}
              </button>
            }
          >
            {t('overview:kpi.attention.showing', { count: rows.length })}
          </Notice>
        ) : null}
        {body}
      </div>
      <aside className="overview-page__side">
        {view === 'table' && ready ? (
          <StatusSummary summary={summary} className="overview-summary--side" />
        ) : null}
        {view === 'table' ? (
          <p
            className="overview-page__basis"
            title={t('overview:page.basisTitle')}
            data-testid="overview-basis"
          >
            {t('overview:page.basis')}
          </p>
        ) : null}
        <DatabaseStatusLine />
        <NetworkStatusLine />
        {data === undefined ? (
          query.isError ? null : (
            <PanelSkeleton />
          )
        ) : (
          <>
            <FiringPanel
              total={data.data.alerts_firing_total}
              env={envParam}
              team={team}
              historyHref={historyHref}
              // The tile view's key figures carry the severity counts (round 4).
              summary={view === 'table'}
            />
            <BatchPanel apps={ordered} activeHref={activeHref} />
            <ServerHealthPanel server={data.data.server} />
            {view === 'table' ? (
              <RecentEvents
                data={events}
                variant="panel"
                appHref={hrefOf}
                alertHref={eventAlertHref}
                now={now}
              />
            ) : null}
          </>
        )}
      </aside>
      {view === 'cards' && ready && rows.length > 0 ? (
        <div className="overview-page__events">
          <RecentEvents
            data={events}
            variant="strip"
            appHref={hrefOf}
            alertHref={eventAlertHref}
            now={now}
          />
        </div>
      ) : null}
    </section>
  );
}

/**
 * Loading tiles in the shape of the tile view (docs/15 §13.1 "카드 모양 그대로의 스켈레톤"), with
 * the "still loading" hint after 2 s like the shared LoadingState (the overview has no range to
 * narrow, ADR-0010 C-218 (4)).
 */
function TileSkeleton() {
  const { t } = useTranslation(['common', 'overview']);
  const [slow, setSlow] = useState(false);
  useEffect(() => {
    const timer = setTimeout(() => {
      setSlow(true);
    }, SLOW_LOADING_MS);
    return () => {
      clearTimeout(timer);
    };
  }, []);
  return (
    <div
      className="overview-tile-loading"
      role="status"
      aria-busy="true"
      aria-live="polite"
      data-testid="overview-loading"
      data-slow={slow ? 'true' : undefined}
    >
      <span className="visually-hidden">{t('component.loading.label')}</span>
      <div className="overview-cards" aria-hidden="true">
        {Array.from({ length: SKELETON_TILES }, (_, index) => (
          <div key={index} className="overview-card overview-card--skeleton">
            <span className="overview-skeleton overview-skeleton--pill" />
            <span className="overview-skeleton overview-skeleton--name" />
            <span className="overview-skeleton overview-skeleton--values" />
            <span className="overview-skeleton overview-skeleton--trend" />
          </div>
        ))}
      </div>
      {slow ? (
        <p className="state__hint" data-testid="loading-state-slow">
          {t('component.loading.slowWait')}
        </p>
      ) : null}
    </div>
  );
}

/** Loading panels of the right column. */
function PanelSkeleton() {
  return (
    <>
      {[0, 1].map((index) => (
        <div key={index} className="overview-panel overview-panel--skeleton" aria-hidden="true">
          <span className="overview-skeleton overview-skeleton--title" />
          <span className="overview-skeleton overview-skeleton--line" />
          <span className="overview-skeleton overview-skeleton--line" />
        </div>
      ))}
    </>
  );
}
