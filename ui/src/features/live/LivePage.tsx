// SPDX-License-Identifier: Apache-2.0
//
// Live console /live (docs/15 §9.24, ADR-0011 C-329): the screen after sign-in, the operations
// room's first screen. On one page without scrolling (1366×768; a wider layout at 1920×1080 and up):
//   - status strip: each chosen application worst first, its instances as chips, its firing alerts;
//   - active equalizer: one bar per instance in the viewer's elapsed bands, 30-second average line,
//     a click opens that instance's running transactions in a drawer;
//   - live XLog: the transactions as they finish (drag opens the analysis);
//   - four one-second lines over the last 10 minutes: TPS, average response time, errors, running;
//     per application (up to 12) or one total (`lines=total`);
//   - resources (CPU, heap, GC pause from the `counter` topic), firing alerts and recent events.
// Applications: the `apps` key, else every visible application by recent TPS, the first 12.
// Data: GET /live/pulse fills 10 minutes, then the `pulse` topic adds a window a second; a second
// without a window is a gap; the badge says "No update for N s" after 10 s without one. The screen
// is dark while the theme preference is "system" (the wall-display rule, docs/15 §13.2); a theme
// the viewer fixed wins. Kiosk (`?kiosk=1`) keeps the same layout without the shell.
import { useQueries } from '@tanstack/react-query';
import { useCallback, useMemo, useState, useSyncExternalStore } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { errorInfo } from '../../api/errors';
import { instanceKeys, listInstances } from '../../api/instances';
import { useOverviewQuery, type OverviewApp } from '../../api/overview';
import { untrusted, type Untrusted } from '../../api/untrusted';
import { Card } from '../../components/Card';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { Segmented } from '../../components/Segmented';
import { hrefWithState } from '../../routes/navigation';
import { screenById, screenPath } from '../../routes/screens';
import {
  LIVE_COLOR_MODES,
  LiveQ,
  type LiveColorMode,
  type LiveLineMode,
} from '../../state/liveUrlState';
import { seesAllApps, useAppAccess, useCan } from '../../state/permissions';
import { useTeamFilter } from '../../state/teamFilter';
import { useWallDisplayTheme } from '../../state/theme';
import { AlertsQ, carriedState, defaultState, writeQuery } from '../../state/urlState';
import { useUrlState } from '../../state/useUrlState';
import { BandLegend } from '../active/bands';
import { DEFAULT_THRESHOLDS } from '../active/model';
import { readThresholds } from '../active/thresholdPreference';
import { FiringPanel } from '../overview/FiringPanel';
import { finite } from '../overview/model';
import { RecentEvents, useRecentEvents } from '../overview/RecentEvents';
import { LiveXLogPanel, liveAnalysisHref, type LiveXLogAnalysis } from '../xlog/live/LiveXLogPanel';

import { AppPicker } from './AppPicker';
import { liveAppChoice } from './appSelection';
import { Equalizer } from './Equalizer';
import { InstanceActiveDrawer } from './InstanceActiveDrawer';
import { LiveLines } from './LiveLines';
import { equalizerBars, lineEnd, liveLines, type EqualizerBar } from './pulseModel';
import { ResourcesPanel } from './ResourcesPanel';
import { StatusStrip, type StripApp } from './StatusStrip';
import { usePulse } from './usePulse';

import '../active/activePage.css';
import '../overview/overviewPage.css';
import './livePage.css';

/** The wall layout (docs/15 §9.24): a 1920×1080 screen or larger. */
export const WALL_QUERY = '(min-width: 1800px) and (min-height: 1000px)';

function subscribeWall(onChange: () => void): () => void {
  if (typeof window.matchMedia !== 'function') {
    return () => undefined;
  }
  const media = window.matchMedia(WALL_QUERY);
  media.addEventListener('change', onChange);
  return () => {
    media.removeEventListener('change', onChange);
  };
}

function wallNow(): boolean {
  return typeof window.matchMedia === 'function' && window.matchMedia(WALL_QUERY).matches;
}

/** Follows the window size against the wall layout (no matchMedia, e.g. tests: standard). */
export function useWallLayout(): boolean {
  return useSyncExternalStore(subscribeWall, wallNow, () => false);
}

const LINE_MODES = ['apps', 'total'] as const satisfies readonly LiveLineMode[];

const NO_APPS: readonly OverviewApp[] = [];

export function LivePage() {
  useWallDisplayTheme();
  const { t } = useTranslation(['common', 'live', 'shell']);
  const navigate = useNavigate();
  const appAccess = useAppAccess();
  const canAdmin = useCan('admin.view');
  const wall = useWallLayout();
  const { state, set } = useUrlState(LiveQ);
  // The environment goes out as a query and topic parameter only, never rendered (like the top
  // bar's EnvSelect): a plain string from here on.
  const env: string | undefined = state.env;
  const teamFilter = useTeamFilter();
  const overview = useOverviewQuery(
    { env, kind: state.kind, team: teamFilter.param },
    teamFilter.ready,
  );
  const rows = overview.data?.data.apps ?? NO_APPS;
  const choice = useMemo(() => liveAppChoice(state.apps, rows), [state.apps, rows]);
  const appIds = choice.appIds;
  const rowsById = useMemo(() => new Map(rows.map((row) => [row.app_id, row])), [rows]);
  const slots = useMemo(() => new Map(appIds.map((id, index) => [id, index])), [appIds]);

  const pulse = usePulse(appIds);
  const newest = pulse.ring.windows[pulse.ring.windows.length - 1];

  // Instance names of the chosen applications (the instances list, cached like other screens).
  const instanceQueries = useQueries({
    queries: appIds.map((appId) => ({
      queryKey: instanceKeys.list(appId),
      queryFn: ({ signal }: { signal: AbortSignal }) => listInstances(appId, signal),
      staleTime: 60_000,
    })),
  });
  // At most 12 lists of at most 1,000 instances: rebuilt on every render (cheap).
  const instanceNames = new Map<number, Untrusted>();
  for (const query of instanceQueries) {
    for (const instance of query.data?.data ?? []) {
      instanceNames.set(instance.instance_id, instance.name);
    }
  }

  // Elapsed bands: the viewer's thresholds (the active screen's preference), else 1/3/8 s.
  const [thresholds] = useState(() => readThresholds(DEFAULT_THRESHOLDS));
  const bars = useMemo(
    () => equalizerBars(pulse.ring, appIds, thresholds),
    [pulse.ring, appIds, thresholds],
  );
  const bandTotals = useMemo(() => {
    const totals: [number, number, number, number] = [0, 0, 0, 0];
    for (const bar of bars) {
      bar.bands.forEach((count, band) => {
        totals[band] = (totals[band] ?? 0) + count;
      });
    }
    return totals;
  }, [bars]);
  const [drawer, setDrawer] = useState<EqualizerBar | null>(null);

  const end = lineEnd(pulse.ring, pulse.now);
  const lines = useMemo(
    () => liveLines(pulse.ring, appIds, state.lines, end),
    [pulse.ring, appIds, state.lines, end],
  );

  const appMeta = useMemo(
    () =>
      new Map(
        appIds.map((id) => [
          id,
          { name: rowsById.get(id)?.name ?? untrusted(String(id)), slot: slots.get(id) ?? 0 },
        ]),
      ),
    [appIds, rowsById, slots],
  );
  const chartNames = useMemo(
    () => new Map(appIds.map((id) => [id, String(rowsById.get(id)?.name ?? id)])),
    [appIds, rowsById],
  );
  // The live XLog panel (C-331 lane) renders these names as text in its legend.
  const xlogNames = useMemo(() => {
    const out: Record<number, string> = {};
    for (const [id, name] of chartNames) {
      out[id] = name;
    }
    return out;
  }, [chartNames]);
  // A drag over the live points opens the XLog analysis of the application with the most points
  // in the selection (C-331), in the same window, live off.
  const openAnalysis = useCallback(
    (analysis: LiveXLogAnalysis) => {
      const target = analysis.apps[0]?.appId;
      if (target !== undefined) {
        void navigate(liveAnalysisHref(target, analysis));
      }
    },
    [navigate],
  );
  const dashboardHref = useCallback(
    (appId: number) => hrefWithState(screenPath(screenById('dashboard'), appId), state),
    [state],
  );
  const stripApps: StripApp[] = appIds.map((appId) => {
    const row = rowsById.get(appId);
    return {
      appId,
      slot: slots.get(appId) ?? 0,
      name: row?.name ?? null,
      pulse: newest?.apps.find((app) => app.app_id === appId),
      firing: row?.firing ?? null,
      href: dashboardHref(appId),
    };
  });

  const firingTotal = finite(overview.data?.data.alerts_firing_total);
  const events = useRecentEvents(
    rows.filter((row) => appIds.includes(row.app_id)),
    env,
    firingTotal !== null,
  );
  const historyHref = useCallback(
    (alertId: string | null, rowState?: string | null) => {
      const alert =
        alertId !== null && AlertsQ.alert.schema.safeParse(alertId).success ? alertId : undefined;
      const filter = rowState?.toUpperCase() === 'ACKED' ? 'acked' : 'firing';
      return `/alerts?${writeQuery(AlertsQ, {
        ...defaultState(AlertsQ),
        ...carriedState(state),
        state: filter,
        alert,
      })}`;
    },
    [state],
  );
  const eventAlertHref = useCallback(
    (alertId: string) => {
      const alert = AlertsQ.alert.schema.safeParse(alertId).success ? alertId : undefined;
      return `/alerts?${writeQuery(AlertsQ, { ...defaultState(AlertsQ), ...carriedState(state), alert })}`;
    },
    [state],
  );

  const stale = pulse.staleSeconds;
  const header = (
    <PageHeader
      title={t('live:page.title')}
      inlineDescription
      description={t('live:page.description')}
      meta={
        <>
          {stale === null ? null : (
            <span className="live-stale" role="status" data-testid="live-stale">
              {t('live:page.stale', { count: stale })}
            </span>
          )}
          {choice.truncated ? (
            <span className="live-cap" data-testid="live-cap">
              {t('live:page.capped', { count: appIds.length, total: rows.length })}
            </span>
          ) : null}
        </>
      }
      actions={
        <div className="live-actions">
          <Segmented<LiveLineMode>
            ariaLabel={t('live:lines.mode')}
            value={state.lines}
            dense
            onChange={(next) => {
              set({ lines: next });
            }}
            options={LINE_MODES.map((mode) => ({
              value: mode,
              label: mode === 'apps' ? t('live:lines.perApp') : t('live:lines.totalMode'),
              'data-testid': `live-lines-${mode}`,
            }))}
            data-testid="live-lines-mode"
          />
          <AppPicker
            apps={rows}
            selected={appIds}
            chosen={choice.chosen}
            onChange={(next) => {
              set(
                { apps: next === undefined || next.length === 0 ? undefined : next },
                { replace: false },
              );
            }}
          />
        </div>
      }
      data-testid="live-header"
    />
  );

  let body;
  if (overview.isError && overview.data === undefined) {
    body = (
      <ErrorState
        error={errorInfo(overview.error)}
        onRetry={() => {
          void overview.refetch();
        }}
        data-testid="live-error"
      />
    );
  } else if (overview.data === undefined) {
    body = <LoadingState variant="chart" data-testid="live-loading" />;
  } else if (rows.length === 0) {
    const assigned = seesAllApps(appAccess);
    body = (
      <Card className="live-empty" data-testid="live-no-apps">
        <EmptyState
          title={assigned ? t('live:empty.noApps.title') : t('shell:noApps.title')}
          description={
            assigned
              ? canAdmin
                ? t('live:empty.noApps.admin')
                : t('live:empty.noApps.viewer')
              : t('shell:noApps.description')
          }
          actions={
            assigned && canAdmin
              ? [
                  {
                    label: t('live:empty.noApps.register'),
                    primary: true,
                    onClick: () => {
                      void navigate('/admin/apps');
                    },
                    'data-testid': 'live-register-app',
                  },
                ]
              : []
          }
        />
      </Card>
    );
  } else if (appIds.length === 0) {
    body = (
      <Card className="live-empty" data-testid="live-no-choice">
        <EmptyState
          title={t('live:empty.noChoice.title')}
          description={t('live:empty.noChoice.description')}
          actions={[
            {
              label: t('live:picker.default'),
              primary: true,
              onClick: () => {
                set({ apps: undefined }, { replace: false });
              },
              'data-testid': 'live-choice-default',
            },
          ]}
        />
      </Card>
    );
  } else if (
    rows.every((row) => row.instances.total === 0) &&
    pulse.status !== 'loading' &&
    bars.length === 0
  ) {
    body = (
      <Card className="live-empty" data-testid="live-no-agents">
        <EmptyState
          title={t('live:empty.noAgents.title')}
          description={canAdmin ? t('live:empty.noAgents.admin') : t('live:empty.noAgents.viewer')}
          actions={
            canAdmin
              ? [
                  {
                    label: t('live:empty.noAgents.install'),
                    primary: true,
                    onClick: () => {
                      void navigate('/admin/apps');
                    },
                    'data-testid': 'live-install-agent',
                  },
                ]
              : []
          }
        />
      </Card>
    );
  } else {
    body = (
      <div
        className={`live-grid${wall ? ' live-grid--wall' : ''}`}
        data-testid="live-grid"
        data-layout={wall ? 'wall' : 'standard'}
      >
        {choice.unknown.length > 0 ? (
          <Notice tone="warn" className="live-grid__notice" data-testid="live-unknown-apps">
            {t('live:page.unknownApps', { count: choice.unknown.length })}
          </Notice>
        ) : null}
        {pulse.topicError === null ? null : (
          <Notice tone="warn" className="live-grid__notice" data-testid="live-topic-error">
            {pulse.topicError === 'forbidden'
              ? t('live:page.topicForbidden')
              : t('live:page.topicError', { code: pulse.topicError })}
          </Notice>
        )}
        <section className="live-grid__strip" aria-label={t('live:strip.label')}>
          <StatusStrip apps={stripApps} instanceNames={instanceNames} />
        </section>
        <Card
          className="live-grid__eq"
          title={t('live:equalizer.title')}
          titleAs="h2"
          compact
          actions={<BandLegend thresholds={thresholds} totals={bandTotals} />}
          data-testid="live-equalizer-card"
        >
          {pulse.status === 'error' ? (
            <ErrorState
              error={errorInfo(pulse.error)}
              onRetry={pulse.refetch}
              data-testid="live-pulse-error"
            />
          ) : pulse.status === 'loading' ? (
            <LoadingState variant="chart" data-testid="live-pulse-loading" />
          ) : bars.length === 0 ? (
            <p className="live-muted" data-testid="live-equalizer-empty">
              {t('live:equalizer.empty')}
            </p>
          ) : (
            <Equalizer
              bars={bars}
              thresholds={thresholds}
              apps={appMeta}
              instanceNames={instanceNames}
              onOpen={setDrawer}
            />
          )}
        </Card>
        <Card
          className="live-grid__xlog"
          title={t('live:xlog.title')}
          titleAs="h2"
          compact
          description={t('live:xlog.description')}
          actions={
            <Segmented<LiveColorMode>
              ariaLabel={t('live:xlog.color')}
              value={state.color}
              dense
              onChange={(next) => {
                set({ color: next });
              }}
              options={LIVE_COLOR_MODES.map((mode) => ({
                value: mode,
                label: mode === 'app' ? t('live:xlog.colorApp') : t('live:xlog.colorStatus'),
                'data-testid': `live-xlog-color-${mode}`,
              }))}
              data-testid="live-xlog-color"
            />
          }
          data-testid="live-xlog-card"
        >
          {appIds.length === 0 ? null : (
            <LiveXLogPanel
              appIds={appIds}
              appColors={state.color === 'app'}
              height={wall ? 300 : 190}
              env={env}
              kind={state.kind}
              appNames={xlogNames}
              onAnalyze={openAnalysis}
            />
          )}
        </Card>
        <Card
          className="live-grid__lines"
          title={t('live:lines.title')}
          titleAs="h2"
          compact
          data-testid="live-lines-card"
        >
          {pulse.status === 'loading' ? (
            <LoadingState variant="chart" data-testid="live-lines-loading" />
          ) : (
            <LiveLines lines={lines} names={chartNames} slots={slots} height={wall ? 150 : 92} />
          )}
        </Card>
        <Card
          className="live-grid__resources"
          title={t('live:resources.title')}
          titleAs="h2"
          compact
          data-testid="live-resources-card"
        >
          <ResourcesPanel
            apps={appIds.map((appId) => ({
              appId,
              name: rowsById.get(appId)?.name ?? null,
              slot: slots.get(appId) ?? 0,
            }))}
            env={env}
          />
        </Card>
        <div className="live-grid__firing">
          <FiringPanel
            total={firingTotal}
            env={env}
            team={teamFilter.param}
            historyHref={historyHref}
            summary={false}
          />
        </div>
        <div className="live-grid__events">
          <RecentEvents
            data={events}
            variant={wall ? 'panel' : 'strip'}
            appHref={dashboardHref}
            alertHref={eventAlertHref}
            now={pulse.now}
          />
        </div>
      </div>
    );
  }

  const drawerApp = drawer === null ? null : rowsById.get(drawer.appId);
  return (
    <div className={`live-page${wall ? ' live-page--wall' : ''}`} data-testid="live-page">
      {header}
      {body}
      {drawer === null ? null : (
        <InstanceActiveDrawer
          appId={drawer.appId}
          instanceId={drawer.instanceId}
          app={drawerApp ?? null}
          instanceNames={instanceNames}
          thresholds={thresholds}
          current={state}
          onClose={() => {
            setDrawer(null);
          }}
        />
      )}
    </div>
  );
}
