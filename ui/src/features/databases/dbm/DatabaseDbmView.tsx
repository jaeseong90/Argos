// SPDX-License-Identifier: Apache-2.0
//
// A monitored database's tabs (docs/26 §2.2, docs/21 §8 (2), docs/15 §9.22, ADR-0011 C-306, C-323,
// C-326): a facts line (server version, address, collection state with a link to the collection
// tab when it is reduced, the replication role, the cluster with its members and the newest
// failover) and twelve tabs in incident order, the tab in the URL (`tab=`) so a link opens the
// same view (the old tab names open their replacement, urlState LEGACY_DATABASE_TABS). Overview
// carries the stage-1 summary cards (identity, related services, tags) under its charts. Sessions
// and locks holds the former sessions, blocking and deadlocks tabs (now or a snapshot; history);
// plan changes replaces plans; changes and events lists setting changes and deadlocks with the
// role, plan cost and cloud events. Recommendations are always there, saying when the server last
// computed them when it found nothing. Everything runs on the global time range; the sessions tab
// has its own "now" and snapshot time (`at=`) and view, the sample explorer its filters and view,
// the events tab its type.
import { useMemo, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import type { DatabaseEntity } from '../../../api/databases';
import {
  getDbmRecommendations,
  useDatabaseMonitoring,
  useDbmRead,
  type DbmSampleDimension,
  type DbmSampleFilters,
} from '../../../api/dbm';
import { untrusted } from '../../../api/untrusted';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { hrefWithState } from '../../../routes/navigation';
import { useCan } from '../../../state/permissions';
import { DatabaseQ, type DatabaseTab } from '../../../state/urlState';
import { useClock, useTimeRange } from '../../../state/useTimeRange';
import { useUrlState } from '../../../state/useUrlState';

import { ClusterFacts } from './ClusterFacts';
import { capabilityOf, worstCapability } from './collection';
import { collectionItemsOf } from './CollectionStatusPanel';
import { EventsTab } from './EventsTab';
import {
  CallersWithPools,
  CollectionTab,
  MetricsTab,
  RecommendationsTab,
  SettingsTab,
} from './InfoTabs';
import { OverviewTab } from './OverviewTab';
import { AlertNote, DbmTabs, type DbmTab } from './parts';
import { databasePath, databaseQueryPath, databaseSamplePath, withParam } from './paths';
import { PlanChangesTab } from './PlanChangesTab';
import { QueriesTab, WaitsTab } from './QueryTabs';
import { SamplesTab } from './SamplesTab';
import { SessionsTab } from './SessionsTab';

import './dbm.css';

/** The integrations administration (the collection tab's fix link for administrators). */
const MANAGE_PATH = '/admin/integrations';

export function DatabaseDbmView({
  database,
  summary,
}: {
  readonly database: DatabaseEntity;
  /** The stage-1 summary cards, shown on the overview tab. */
  readonly summary: ReactNode;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const { state, set } = useUrlState(DatabaseQ);
  const time = useTimeRange();
  const now = useClock(30_000);
  const canManage = useCan('integrations.manage');
  const range = time.queryRange;
  const monitoring = useDatabaseMonitoring(database.id);
  const recommendations = useDbmRead(database.id, 'recommendations', {}, (id, signal) =>
    getDbmRecommendations(id, signal),
  );
  const instance = monitoring.data?.data.instances[0] ?? null;
  const items = useMemo(
    () => (monitoring.data?.data.instances ?? []).flatMap((i) => collectionItemsOf(i)),
    [monitoring.data],
  );
  const worst = worstCapability(items);
  const reducedCount = items.filter((i) => {
    const c = capabilityOf(i);
    return c === 'reduced' || c === 'unavailable';
  }).length;
  const tab: DatabaseTab = state.tab;
  // Incident order (docs/26 §0.3): now, cause, change, after the fact, prevention.
  const tabs: DbmTab<DatabaseTab>[] = [
    { id: 'overview', label: t('dbm:tab.overview') },
    { id: 'sessions', label: t('dbm:tab.sessions') },
    { id: 'queries', label: t('dbm:tab.queries') },
    { id: 'waits', label: t('dbm:tab.waits') },
    { id: 'plan-changes', label: t('dbm:tab.planChanges') },
    { id: 'samples', label: t('dbm:tab.samples') },
    { id: 'callers', label: t('dbm:tab.callers') },
    { id: 'metrics', label: t('dbm:tab.metrics') },
    { id: 'events', label: t('dbm:tab.events') },
    { id: 'settings', label: t('dbm:tab.settings') },
    {
      id: 'recommendations',
      label: t('dbm:tab.recommendations'),
      count: recommendations.data?.data.length ?? null,
    },
    { id: 'collection', label: t('dbm:tab.collection'), count: reducedCount },
  ];
  const queryHref = (signature: string): string =>
    hrefWithState(databaseQueryPath(database.id, signature), state);
  const hrefOf = (path: string): string => hrefWithState(path, state);
  // The sample explorer's filters (URL keys wait, sstate, user, db, appname, client, sig).
  const sampleFilters: DbmSampleFilters = {
    wait_group: state.wait === 'all' ? null : state.wait,
    state: state.sstate === 'all' ? null : state.sstate,
    user: state.user ?? null,
    database: state.db ?? null,
    application: state.appname ?? null,
    client: state.client ?? null,
    signature: state.sig ?? null,
  };
  const setSampleFilter = (dimension: DbmSampleDimension, value: string | null): void => {
    const text = value === null || value === '' ? undefined : untrusted(value);
    switch (dimension) {
      case 'wait_group':
        set({ wait: (value ?? 'all') as typeof state.wait });
        break;
      case 'state':
        set({ sstate: (value ?? 'all') as typeof state.sstate });
        break;
      case 'user':
        set({ user: text });
        break;
      case 'database':
        set({ db: text });
        break;
      case 'application':
        set({ appname: text });
        break;
      case 'client':
        set({ client: text });
        break;
      case 'signature':
        set({ sig: value ?? undefined });
        break;
    }
  };
  // A tab's own keys do not follow to another tab: `view` is the sample explorer's on samples and
  // now/history on sessions, `focus` only scrolls the sessions history.
  const openTab = (next: DatabaseTab, extra: Partial<typeof state> = {}): void => {
    const keepView =
      (next === 'samples' && state.view !== 'now' && state.view !== 'history') ||
      (next === 'sessions' && (state.view === 'now' || state.view === 'history'));
    set({
      ...(keepView ? {} : { view: 'list' }),
      focus: 'none',
      ...extra,
      tab: next,
    });
  };
  const sessionsView = state.view === 'history' ? 'history' : 'now';
  const sampleView =
    state.view === 'now' || state.view === 'history' ? ('list' as const) : state.view;
  // The address and the URL filters as plain text props: the tabs query with them and render
  // them only through SafeText or as input values.
  const address: string = database.address;
  const q: string | null = state.q ?? null;
  const dbFilter: string | null = state.db ?? null;
  const userFilter: string | null = state.user ?? null;
  let panel: ReactNode;
  switch (tab) {
    case 'overview':
      panel = (
        <>
          <OverviewTab
            entityId={database.id}
            address={address}
            range={range}
            refetchMs={time.live ? 10_000 : false}
            onPickSnapshot={(ts) => {
              openTab('sessions', { at: ts });
            }}
            compare={state.cmp}
            onCompareChange={(cmp) => {
              set({ cmp }, { replace: true });
            }}
            onOpenEvents={(etype) => {
              openTab('events', { etype });
            }}
          />
          {summary}
        </>
      );
      break;
    case 'queries':
      panel = (
        <QueriesTab
          entityId={database.id}
          range={range}
          queryHref={queryHref}
          vendor={database.vendor}
          q={q}
          group={state.group ?? null}
          onGroupChange={(group) => {
            set({ group: group ?? undefined });
          }}
          db={dbFilter}
          user={userFilter}
          onFilterChange={(filter) => {
            set({
              db: filter.db === null ? undefined : untrusted(filter.db),
              user: filter.user === null ? undefined : untrusted(filter.user),
              ...(filter.group === null ? { group: undefined } : {}),
            });
          }}
        />
      );
      break;
    case 'sessions':
      panel = (
        <SessionsTab
          view={sessionsView}
          onView={(view) => {
            set({ view: view === 'now' ? 'list' : view, focus: 'none' });
          }}
          onOpenSnapshot={(ts) => {
            set({ view: 'list', focus: 'none', at: ts });
          }}
          focus={state.focus}
          vendor={database.vendor}
          address={address}
          entityId={database.id}
          range={range}
          at={state.at ?? null}
          onAtChange={(at) => {
            set({ at: at ?? undefined });
          }}
          db={dbFilter}
          user={userFilter}
          q={q}
          onFilterChange={(filter) => {
            const text = (v: string | null | undefined) =>
              v === null || v === undefined || v === '' ? undefined : untrusted(v);
            set({
              ...('db' in filter ? { db: text(filter.db) } : {}),
              ...('user' in filter ? { user: text(filter.user) } : {}),
            });
          }}
          queryHref={queryHref}
        />
      );
      break;
    case 'samples':
      panel = (
        <SamplesTab
          entityId={database.id}
          range={range}
          filters={sampleFilters}
          onFilter={setSampleFilter}
          onClear={() => {
            set({
              wait: 'all',
              sstate: 'all',
              user: undefined,
              db: undefined,
              appname: undefined,
              client: undefined,
              sig: undefined,
            });
          }}
          view={sampleView}
          onView={(view) => {
            set({ view });
          }}
          top={state.top}
          onTop={(top) => {
            set({ top });
          }}
          by={state.by}
          onBy={(by) => {
            set({ by });
          }}
          sampleHref={(sample) =>
            withParam(
              hrefWithState(databaseSamplePath(database.id, sample.session_id), state),
              'ts',
              String(sample.ts),
            )
          }
          queryHref={queryHref}
        />
      );
      break;
    case 'waits':
      panel = <WaitsTab entityId={database.id} range={range} queryHref={queryHref} />;
      break;
    case 'metrics':
      panel = <MetricsTab address={address} vendor={database.vendor} range={range} />;
      break;
    case 'plan-changes':
      panel = <PlanChangesTab entityId={database.id} range={range} queryHref={queryHref} />;
      break;
    case 'callers':
      panel = <CallersWithPools entityId={database.id} range={range} now={now} />;
      break;
    case 'settings':
      panel = (
        <SettingsTab
          entityId={database.id}
          range={range}
          mode={state.settings}
          onModeChange={(mode) => {
            set({ settings: mode });
          }}
          q={q}
        />
      );
      break;
    case 'recommendations':
      panel = <RecommendationsTab entityId={database.id} queryHref={queryHref} />;
      break;
    case 'events':
      panel = (
        <EventsTab
          entityId={database.id}
          vendor={database.vendor}
          address={address}
          range={range}
          type={state.etype}
          onTypeChange={(etype) => {
            set({ etype });
          }}
          queryHref={queryHref}
          hrefOf={hrefOf}
          deadlocksHref={withParam(
            withParam(
              withParam(hrefOf(databasePath(database.id)), 'tab', 'sessions'),
              'view',
              'history',
            ),
            'focus',
            'deadlocks',
          )}
        />
      );
      break;
    case 'collection':
      panel = (
        <CollectionTab
          entityId={database.id}
          vendor={database.vendor}
          now={now}
          canManage={canManage}
          manageHref={MANAGE_PATH}
        />
      );
      break;
  }
  return (
    <div className="dbm-panel" data-testid="dbm-view" data-tab={tab}>
      <AlertNote alertId={state.alert} />
      <div className="dbm-facts dbm-facts--bar" data-testid="dbm-facts">
        <span className="dbm-fact">
          <span className="dbm-fact__label">{t('dbm:header.address')}</span>
          <SafeText value={database.address} mono />
        </span>
        {instance?.server_version !== null && instance?.server_version !== undefined && (
          <span className="dbm-fact" data-testid="dbm-version">
            <span className="dbm-fact__label">{t('dbm:header.version')}</span>
            <SafeText value={instance.server_version} mono />
          </span>
        )}
        {instance !== null && (
          <span className="dbm-fact">
            <span className="dbm-fact__label">{t('dbm:header.variant')}</span>
            <span>{instance.variant}</span>
          </span>
        )}
        {worst !== null && (
          <span className="dbm-fact" data-testid="dbm-collection-summary" data-capability={worst}>
            <span className="dbm-fact__label">{t('dbm:header.collection')}</span>
            {worst === 'available' ? (
              <span className="dbm-cap dbm-cap--available">
                {t('dbm:collection.cap.available')}
              </span>
            ) : (
              <button
                type="button"
                className={`dbm-text-button dbm-cap dbm-cap--${worst}`}
                onClick={() => {
                  openTab('collection');
                }}
                data-testid="dbm-collection-open"
              >
                {t('dbm:header.reducedItems', { count: reducedCount })}
              </button>
            )}
          </span>
        )}
        {instance?.last_check_at !== null && instance?.last_check_at !== undefined && (
          <span className="dbm-fact">
            <span className="dbm-fact__label">{t('dbm:collection.lastCheck')}</span>
            <span>{format.relative(Date.parse(instance.last_check_at), now)}</span>
          </span>
        )}
        <ClusterFacts
          database={database}
          now={now}
          hrefOf={hrefOf}
          onOpenRoleChanges={() => {
            openTab('events', { etype: 'role_change' });
          }}
        />
      </div>
      <DbmTabs
        tabs={tabs}
        value={tab}
        onChange={(next) => {
          openTab(next);
        }}
        label={t('dbm:tab.label')}
        idPrefix="dbm"
      />
      <div
        role="tabpanel"
        id="dbm-panel"
        aria-labelledby={`dbm-tab-${tab}`}
        className="dbm-panel dbm-tabpanel"
      >
        {panel}
      </div>
    </div>
  );
}
