// SPDX-License-Identifier: Apache-2.0
//
// A monitored database's tabs (docs/21 §8 (2), docs/15 §9.22, ADR-0011 C-306): a facts line (server
// version, address, collection state with a link to the collection tab when it is reduced) and the
// twelve tabs, the tab in the URL (`tab=`) so a link opens the same view. Overview carries the
// stage-1 summary cards (identity, related services, tags) under its charts. Deadlocks is a SQL
// Server tab (shown elsewhere only when linked to), recommendations appear when the server has
// some. Everything runs on the global time range; the activity tab has its own "now" and
// snapshot time (`at=`).
import { useMemo, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import type { DatabaseEntity } from '../../../api/databases';
import { getDbmRecommendations, useDatabaseMonitoring, useDbmRead } from '../../../api/dbm';
import { untrusted } from '../../../api/untrusted';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { hrefWithState } from '../../../routes/navigation';
import { useCan } from '../../../state/permissions';
import { DatabaseQ, type DatabaseTab } from '../../../state/urlState';
import { useClock, useTimeRange } from '../../../state/useTimeRange';
import { useUrlState } from '../../../state/useUrlState';

import { ActivityTab } from './ActivityTab';
import { capabilityOf, worstCapability } from './collection';
import { collectionItemsOf } from './CollectionStatusPanel';
import {
  CallersTab,
  CollectionTab,
  DeadlocksTab,
  MetricsTab,
  RecommendationsTab,
  SettingsTab,
} from './InfoTabs';
import { OverviewTab } from './OverviewTab';
import { DbmTabs, type DbmTab } from './parts';
import { databaseQueryPath } from './paths';
import { BlockingTab, PlansTab, QueriesTab, WaitsTab } from './QueryTabs';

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
  const showDeadlocks = database.vendor === 'sqlserver' || tab === 'deadlocks';
  const showRecommendations =
    (recommendations.data?.data.length ?? 0) > 0 || tab === 'recommendations';
  const tabs: DbmTab<DatabaseTab>[] = [
    { id: 'overview', label: t('dbm:tab.overview') },
    { id: 'queries', label: t('dbm:tab.queries') },
    { id: 'activity', label: t('dbm:tab.activity') },
    { id: 'blocking', label: t('dbm:tab.blocking') },
    { id: 'waits', label: t('dbm:tab.waits') },
    { id: 'metrics', label: t('dbm:tab.metrics') },
    { id: 'plans', label: t('dbm:tab.plans') },
    ...(showDeadlocks ? [{ id: 'deadlocks' as const, label: t('dbm:tab.deadlocks') }] : []),
    { id: 'callers', label: t('dbm:tab.callers') },
    { id: 'settings', label: t('dbm:tab.settings') },
    ...(showRecommendations
      ? [
          {
            id: 'recommendations' as const,
            label: t('dbm:tab.recommendations'),
            count: recommendations.data?.data.length ?? null,
          },
        ]
      : []),
    { id: 'collection', label: t('dbm:tab.collection'), count: reducedCount },
  ];
  const queryHref = (signature: string): string =>
    hrefWithState(databaseQueryPath(database.id, signature), state);
  const openTab = (next: DatabaseTab, extra: Partial<typeof state> = {}): void => {
    set({ ...extra, tab: next });
  };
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
              openTab('activity', { at: ts });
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
        />
      );
      break;
    case 'activity':
      panel = (
        <ActivityTab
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
    case 'blocking':
      panel = <BlockingTab entityId={database.id} range={range} queryHref={queryHref} />;
      break;
    case 'waits':
      panel = <WaitsTab entityId={database.id} range={range} queryHref={queryHref} />;
      break;
    case 'metrics':
      panel = <MetricsTab address={address} vendor={database.vendor} range={range} />;
      break;
    case 'plans':
      panel = <PlansTab entityId={database.id} range={range} queryHref={queryHref} />;
      break;
    case 'deadlocks':
      panel = <DeadlocksTab entityId={database.id} range={range} queryHref={queryHref} />;
      break;
    case 'callers':
      panel = <CallersTab entityId={database.id} range={range} />;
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
      <div className="dbm-facts" data-testid="dbm-facts">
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
      <div role="tabpanel" id="dbm-panel" aria-labelledby={`dbm-tab-${tab}`} className="dbm-panel">
        {panel}
      </div>
    </div>
  );
}
