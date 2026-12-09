// SPDX-License-Identifier: Apache-2.0
//
// Active transactions /apps/:appId/active (docs/15 §9.6, 05 §2.6, F-U04, WO-35): what runs right
// now on every live instance of the application. Top: the summary (running, top band, busiest
// instance, alert rule link), "as of N s ago", pause and the "updates stopped" badge. Then the
// per-instance bars with the four elapsed bands (thresholds per browser), and the list of running
// transactions with the nine required columns, sorted by elapsed (longest first) by default. A
// selected row offers this thread's stack and the instance's thread dump (remote commands, operator
// role; WO-37), the instance detail and the recent completions of the same service (XLog).
//
// Data: `GET /apps/{appId}/active?kind=ALL`, then the `active` topic replaces the snapshot every
// 5 s (useActiveSnapshot). Filters (URL, docs/14 §6): `f.instance`, `f.service` (service key),
// `f.state` and the global kind apply to the list only; the bars and the summary stay app-wide.
import { useCallback, useEffect, useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import {
  ACTIVE_MAX_ITEMS,
  ACTIVE_STATES,
  type ActiveInstance,
  type ActiveItem,
  type ActiveState,
} from '../../api/active';
import { errorInfo } from '../../api/errors';
import { useInstances } from '../../api/instances';
import { untrusted, type Untrusted } from '../../api/untrusted';
import { Card } from '../../components/Card';
import { DataTable, type SortSpec } from '../../components/DataTable';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import type { FilterValueLabel } from '../../components/FilterChipBar';
import { addCellFilter, type CellFilter, type FilterSpec } from '../../components/filters';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { Segmented } from '../../components/Segmented';
import { normalizeStatus } from '../../components/StatusBadge';
import { useFormat } from '../../i18n/format';
import { useRegisterFilterLabels } from '../../routes/filterLabels';
import { useAppId } from '../../routes/navigation';
import { screenById, screenPath } from '../../routes/screens';
import { toUrlFilters } from '../../state/filters';
import { useUiStore } from '../../state/uiStore';
import { ActiveQ, carriedQuery, FILTER_MAX, type Filter } from '../../state/urlState';
import { useUrlState } from '../../state/useUrlState';

import { ActiveDetailPanel } from './ActiveDetailPanel';
import { ActiveGuide } from './ActiveGuide';
import { ActiveSummary, RuleLink } from './ActiveSummary';
import { BandLegend } from './bands';
import { activeColumns } from './columns';
import { InstanceBars, OfflineInstances, type OfflineInstance } from './InstanceBars';
import { activeState, STATE_LABEL_KEYS } from './labels';
import {
  asOfSeconds,
  bandOf,
  DEFAULT_THRESHOLDS,
  filterItems,
  instanceBands,
  itemKey,
  selectedInstances,
  selectedState,
  summarize,
  toggleInstanceFilter,
  withStateFilter,
  type InstanceBands,
  type Thresholds,
} from './model';
import { instanceHref, RowActions } from './RowActions';
import {
  ACTIVE_VIEWS,
  groupRunning,
  httpColumns,
  lacksStepDetail,
  sqlColumns,
  viewItems,
  type ActiveView,
} from './runningViews';
import {
  operatorThresholds,
  readStoredThresholds,
  sameThresholds,
  writeThresholds,
} from './thresholdPreference';
import { ThresholdSettings } from './ThresholdSettings';
import { useActiveSnapshot } from './useActiveSnapshot';
import { useActivePeak } from './usePeak';

import './activePage.css';

/** The age above which "as of" turns into a warning (docs/15 §5: 10 s). */
const AS_OF_WARN_S = 10;
const DEFAULT_SORT: SortSpec = { id: 'elapsed_ms', desc: true };
const EMPTY_INSTANCES: readonly ActiveInstance[] = [];
const EMPTY_ITEMS: readonly ActiveItem[] = [];

/**
 * A sortable instance name: an API has sent null for a name its schema says is always there, and
 * sorting must not break the screen on it.
 */
function sortName(name: unknown): string {
  return typeof name === 'string' ? name : '';
}

/** Choices of the state filter: every state, then the five states. */
type StateChoice = 'all' | ActiveState;
const STATE_CHOICES: readonly StateChoice[] = ['all', ...ACTIVE_STATES];

function urlFilter(field: string, value: string): Filter {
  return { field, op: 'eq', value: untrusted(value) };
}

/** URL filters of component filters (invalid ones dropped, at most FILTER_MAX). */
function toUrlFilterList(specs: readonly FilterSpec[]): Filter[] {
  const out: Filter[] = [];
  for (const spec of specs) {
    out.push(...(toUrlFilters(spec) ?? []));
  }
  return out.slice(0, FILTER_MAX);
}

/** The table sort of the URL (`field:asc|desc`), or the default elapsed descending. */
function tableSort(sort: string | undefined): SortSpec {
  if (sort === undefined) {
    return DEFAULT_SORT;
  }
  const colon = sort.lastIndexOf(':');
  return { id: sort.slice(0, colon), desc: sort.slice(colon + 1) === 'desc' };
}

export function ActivePage() {
  const { t } = useTranslation(['common', 'active']);
  const format = useFormat();
  const navigate = useNavigate();
  const appId = useAppId();
  const { state, set } = useUrlState(ActiveQ);
  const view: ActiveView = state.view;
  const [grouped, setGrouped] = useState(false);
  const filters = state.filters;
  const kind = state.kind;
  const snapshot = useActiveSnapshot(appId);
  const { shown, paused, setPaused, now, staleSeconds, polling, query } = snapshot;

  // The viewer's thresholds (this browser), else the operator default the REST snapshot carries
  // (`default_thresholds_ms`, ADR-0010 C-225 (3)), else 1/3/8 s.
  const operatorDefault = useMemo(
    () => operatorThresholds(query.data?.data) ?? DEFAULT_THRESHOLDS,
    [query.data],
  );
  const [stored, setStored] = useState<Thresholds | null>(readStoredThresholds);
  const thresholds = stored ?? operatorDefault;
  const applyThresholds = useCallback(
    (next: Thresholds) => {
      setStored(sameThresholds(next, operatorDefault) ? null : next);
      writeThresholds(next, operatorDefault);
    },
    [operatorDefault],
  );

  const data = shown?.data;
  const instances = data?.per_instance ?? EMPTY_INSTANCES;
  const items = data?.items ?? EMPTY_ITEMS;
  const instanceMap = useMemo(
    () => new Map(instances.map((instance) => [instance.instance_id, instance] as const)),
    [instances],
  );
  const bands = useMemo(() => {
    const out = new Map<number, InstanceBands>();
    for (const instance of instances) {
      out.set(instance.instance_id, instanceBands(instance, items, thresholds));
    }
    return out;
  }, [instances, items, thresholds]);
  const summary = useMemo(() => summarize([...bands.values()]), [bands]);
  const bandTotals = useMemo(() => {
    const totals = [0, 0, 0, 0];
    for (const entry of bands.values()) {
      entry.bands.forEach((value, index) => {
        totals[index] = (totals[index] ?? 0) + value;
      });
    }
    return totals;
  }, [bands]);

  // The global kind filter offers the kinds of this snapshot too (C-225 (7)): a running BATCH
  // transaction makes Batch selectable although the app recorded no finished batch job yet.
  const setSnapshotKinds = useUiStore((ui) => ui.setSnapshotKinds);
  const kindsKey = useMemo(
    () => [...new Set(items.map((item) => item.kind))].sort().join(','),
    [items],
  );
  useEffect(() => {
    setSnapshotKinds(
      appId === null ? null : { appId, kinds: kindsKey === '' ? [] : kindsKey.split(',') },
    );
  }, [appId, kindsKey, setSnapshotKinds]);
  useEffect(
    () => () => {
      setSnapshotKinds(null);
    },
    [setSnapshotKinds],
  );

  const filtered = useMemo(() => filterItems(items, filters, kind), [items, filters, kind]);
  // docs/15 §9.6 (C-319): the view narrows the list to running SQL or running external calls.
  const rows = useMemo(() => viewItems(filtered.items, view), [filtered.items, view]);
  const oldAgents = view !== 'all' && lacksStepDetail(rows);
  const groups = useMemo(
    () => (view === 'all' || !grouped ? null : groupRunning(rows, view)),
    [rows, view, grouped],
  );

  // Chip names: instance ids and service keys are keys (docs/14 §6), states are codes.
  const serviceNames = useMemo(() => {
    const names = new Map<string, Untrusted>();
    for (const item of items) {
      if (item.service_id !== null && item.service !== null) {
        names.set(item.service_id, item.service);
      }
    }
    return names;
  }, [items]);
  const valueLabel = useCallback<FilterValueLabel>(
    (filter) => {
      if (filter.field === 'instance') {
        return instanceMap.get(Number(filter.value))?.name ?? null;
      }
      if (filter.field === 'service') {
        return serviceNames.get(filter.value) ?? null;
      }
      if (filter.field === 'state') {
        const code = activeState(filter.value);
        return code === null ? null : untrusted(t(STATE_LABEL_KEYS[code]));
      }
      return null;
    },
    [instanceMap, serviceNames, t],
  );
  useRegisterFilterLabels(valueLabel);

  const writeFilters = useCallback(
    (next: readonly Filter[]) => {
      set({ filters: [...next].slice(0, FILTER_MAX) }, { replace: false });
    },
    [set],
  );
  const toggleInstance = useCallback(
    (instanceId: number) => {
      writeFilters(
        toggleInstanceFilter(filters, instanceId, (value) => urlFilter('instance', value)),
      );
    },
    [filters, writeFilters],
  );
  const chooseState = (next: string | null): void => {
    writeFilters(withStateFilter(filters, next, (value) => urlFilter('state', value)));
  };
  const onCellFilter = (filter: CellFilter): void => {
    writeFilters(toUrlFilterList(addCellFilter(filters, filter)));
  };
  const onFiltersChange = (next: FilterSpec[]): void => {
    writeFilters(toUrlFilterList(next));
  };
  const clearFilters =
    filters.length > 0
      ? () => {
          set({ filters: [] }, { replace: false });
        }
      : undefined;
  // Running transactions of other kinds are hidden by the global kind (default HTTP).
  const otherKinds = kind !== 'ALL' && items.some((item) => item.kind !== kind);

  const sort = tableSort(state.sort);
  const onSortChange = (next: SortSpec | null): void => {
    set({ sort: next === null ? undefined : `${next.id}:${next.desc ? 'desc' : 'asc'}` });
  };

  // Selection: kept by key across snapshots; the last seen row stays while it is gone.
  const [selection, setSelection] = useState<{ key: string; item: ActiveItem } | null>(null);
  const selectedNow = useMemo(
    () => (selection === null ? null : (items.find((i) => itemKey(i) === selection.key) ?? null)),
    [items, selection],
  );
  const selectedItem = selectedNow ?? selection?.item ?? null;

  // Instance names link to the instance detail (WO-37), keeping the carried keys (docs/15 §5).
  const { time, live, kind: carriedKind, env, kiosk } = state;
  const instanceLink = useMemo(
    () =>
      appId === null
        ? undefined
        : (instanceId: number) =>
            instanceHref(appId, instanceId, { time, live, kind: carriedKind, env, kiosk }),
    [appId, time, live, carriedKind, env, kiosk],
  );

  const columns = useMemo(() => {
    if (view === 'sql') {
      return sqlColumns({ t, format, thresholds, instances: instanceMap });
    }
    if (view === 'http') {
      return httpColumns({ t, format, thresholds, instances: instanceMap });
    }
    return activeColumns({
      t,
      format,
      thresholds,
      instances: instanceMap,
      ...(instanceLink === undefined ? {} : { instanceHref: instanceLink }),
    });
  }, [view, t, format, thresholds, instanceMap, instanceLink]);

  const currentState = selectedState(filters);
  const stateChoice: StateChoice =
    (currentState === null ? null : activeState(currentState)) ?? 'all';
  const instanceSelection = selectedInstances(filters);

  const reportingCount = instances.filter((instance) => {
    const status = normalizeStatus(instance.state);
    return status === 'UP' || status === 'WARN';
  }).length;
  // Instances of the application without a live session in the snapshot (stopped, not
  // responding): listed under the bars with "no agent connected", never as a zero bar of a live
  // instance (the bars are the snapshot's per_instance, 05 §2.6-1).
  const appInstances = useInstances(appId);
  const offline = useMemo<readonly OfflineInstance[]>(() => {
    const listed = new Set(instances.map((instance) => instance.instance_id));
    return (appInstances.data?.data ?? [])
      .filter((instance) => instance.archived_at === null && !listed.has(instance.instance_id))
      .map((instance) => ({
        instanceId: instance.instance_id,
        name: instance.name,
        state: instance.state,
      }))
      .sort((a, b) =>
        sortName(a.name).localeCompare(sortName(b.name), undefined, { numeric: true }),
      );
  }, [appInstances.data, instances]);

  // As of / pause / stale.
  // Without a reporting instance a snapshot says nothing new: no green "as of just now".
  const reporting = reportingCount > 0;
  const asOf = shown === null || !reporting ? null : asOfSeconds(shown, now);
  // "Just now" below one second, never "0s ago".
  const asOfText =
    shown !== null && !reporting
      ? t('active:asOf.noInstance')
      : asOf === null
        ? t('active:asOf.none')
        : asOf < 1
          ? paused
            ? t('active:asOf.pausedJustNow')
            : t('active:asOf.justNow')
          : paused
            ? t('active:asOf.paused', { seconds: asOf })
            : t('active:asOf.label', { seconds: asOf });
  const liveState =
    shown === null || !reporting
      ? 'none'
      : paused
        ? 'paused'
        : staleSeconds !== null
          ? 'stale'
          : 'live';

  // Requests of the last hour, kind ALL: the busiest minute (usePeak.ts).
  const { peak } = useActivePeak(appId);
  const openXLog = (): void => {
    if (appId === null) {
      return;
    }
    const path = screenPath(screenById('xlog'), appId);
    const carried = carriedQuery(state);
    void navigate(carried === '' ? path : `${path}?${carried}`);
  };
  const refetch = query.refetch;
  let body: ReactNode;
  let pageState: 'loading' | 'error' | 'empty' | 'ready';
  if (appId === null) {
    pageState = 'empty';
    body = null;
  } else if (shown === null) {
    pageState = query.isError ? 'error' : 'loading';
    body = query.isError ? (
      <ErrorState
        error={errorInfo(query.error)}
        onRetry={() => {
          void refetch();
        }}
        data-testid="active-error"
      />
    ) : (
      <LoadingState variant="table" rows={8} slowHint="wait" data-testid="active-loading" />
    );
  } else if (instances.length === 0) {
    pageState = 'empty';
    body = (
      <>
        {offline.length === 0 ? null : (
          <Card
            className="active-page__bars"
            title={t('active:bars.label')}
            description={t('active:bars.description')}
          >
            <OfflineInstances
              instances={offline}
              {...(instanceLink === undefined ? {} : { instanceHref: instanceLink })}
            />
          </Card>
        )}
        {/* A compact notice, not a tall empty card (round 4): the stopped instances are listed
            above, this says why nothing runs and where to look. */}
        <Notice
          tone="info"
          className="active-page__empty-notice"
          title={t('active:page.empty.noInstance.title')}
          actions={
            <button
              type="button"
              className="control-button"
              onClick={() => {
                const path = screenPath(screenById('instances'), appId);
                const carried = carriedQuery(state);
                void navigate(carried === '' ? path : `${path}?${carried}`);
              }}
              data-testid="active-empty-instances"
            >
              {t('active:page.empty.noInstance.instances')}
            </button>
          }
          data-testid="active-empty"
        >
          {t('active:page.empty.noInstance.description')}
        </Notice>
      </>
    );
  } else {
    pageState = 'ready';
    const idle = items.length === 0 && summary.total === 0;
    body = (
      <>
        <Card
          className="active-page__bars"
          title={t('active:bars.label')}
          description={t('active:bars.description')}
          toolbar={
            <div className="active-page__bars-toolbar">
              <BandLegend thresholds={thresholds} totals={bandTotals} />
              <ThresholdSettings
                thresholds={thresholds}
                defaults={operatorDefault}
                onApply={applyThresholds}
              />
            </div>
          }
        >
          <InstanceBars
            instances={instances}
            bands={bands}
            thresholds={thresholds}
            selected={instanceSelection}
            onToggle={toggleInstance}
            {...(instanceLink === undefined ? {} : { instanceHref: instanceLink })}
          />
          <OfflineInstances
            instances={offline}
            {...(instanceLink === undefined ? {} : { instanceHref: instanceLink })}
          />
        </Card>
        {filtered.ignored.length > 0 ? (
          <Notice data-testid="active-ignored-filters">
            {t('active:page.ignoredFilters', {
              fields: [...new Set(filtered.ignored.map((f) => f.field))].join(', '),
            })}
          </Notice>
        ) : null}
        {idle ? (
          <Card className="active-page__idle" aria-label={t('active:page.empty.idle.title')}>
            <EmptyState
              title={t('active:page.empty.idle.title')}
              description={t('active:page.empty.idle.description')}
              actions={[
                {
                  label: t('active:page.empty.idle.xlog'),
                  onClick: openXLog,
                  'data-testid': 'active-empty-xlog',
                },
              ]}
              data-testid="active-empty"
            />
            <p className="active-page__alive" data-testid="active-alive">
              {reportingCount === 0
                ? t('active:page.empty.idle.aliveNone')
                : asOf === null
                  ? t('active:page.empty.idle.aliveNoAge', { count: reportingCount })
                  : asOf < 1
                    ? t('active:page.empty.idle.aliveJustNow', { count: reportingCount })
                    : t('active:page.empty.idle.alive', { count: reportingCount, seconds: asOf })}
            </p>
          </Card>
        ) : (
          <>
            <Card
              className="active-page__list"
              title={t('active:table.caption')}
              description={t('active:table.description')}
              toolbar={
                <div className="active-page__list-toolbar">
                  <Segmented<ActiveView>
                    ariaLabel={t('active:view.label')}
                    value={view}
                    onChange={(next) => {
                      setGrouped(false);
                      set({ view: next }, { replace: false });
                    }}
                    options={ACTIVE_VIEWS.map((code) => ({
                      value: code,
                      label: t(`active:view.${code}`),
                      'data-testid': `active-view-${code}`,
                    }))}
                    data-testid="active-view"
                  />
                  {view === 'all' ? (
                    <Segmented<StateChoice>
                      ariaLabel={t('active:state.filterLabel')}
                      value={stateChoice}
                      onChange={(next) => {
                        chooseState(next === 'all' ? null : next);
                      }}
                      options={STATE_CHOICES.map((code) => ({
                        value: code,
                        label: code === 'all' ? t('active:state.all') : t(STATE_LABEL_KEYS[code]),
                        'data-testid': `active-state-filter-${code}`,
                      }))}
                      className="active-page__states"
                      data-testid="active-state-filter"
                    />
                  ) : (
                    <label className="active-page__group">
                      <input
                        type="checkbox"
                        checked={grouped}
                        onChange={(event) => {
                          setGrouped(event.target.checked);
                        }}
                        data-testid="active-group-toggle"
                      />
                      {view === 'sql' ? t('active:view.groupSql') : t('active:view.groupHost')}
                    </label>
                  )}
                </div>
              }
              flush
            >
              {oldAgents ? (
                <Notice tone="muted" data-testid="active-old-agent">
                  {t('active:view.oldAgent')}
                </Notice>
              ) : null}
              {selectedItem === null ? null : (
                <>
                  <RowActions
                    appId={appId}
                    item={selectedItem}
                    running={selectedNow !== null}
                    current={state}
                    onClear={() => {
                      setSelection(null);
                    }}
                  />
                  <ActiveDetailPanel
                    key={itemKey(selectedItem)}
                    appId={appId}
                    item={selectedItem}
                    running={selectedNow !== null}
                  />
                </>
              )}
              {groups === null ? null : (
                <table className="active-groups" data-testid="active-groups">
                  <thead>
                    <tr>
                      <th scope="col">
                        {view === 'sql' ? t('active:running.statement') : t('active:running.host')}
                      </th>
                      <th scope="col">{t('active:view.groupCount')}</th>
                      <th scope="col">{t('active:view.groupLongest')}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {groups.map((group, index) => (
                      <tr key={group.key} data-testid={`active-group-${String(index)}`}>
                        <td>
                          <SafeText value={group.label} mono={view === 'sql'} />
                        </td>
                        <td data-value={group.count}>{format.number(group.count)}</td>
                        <td data-value={group.longestMs}>{format.duration(group.longestMs)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              )}
              <div data-testid="active-table" hidden={groups !== null}>
                <DataTable<ActiveItem>
                  // A view has its own columns: a new table keeps no column state of another.
                  key={view}
                  tableId={view === 'all' ? 'active' : `active-${view}`}
                  caption={t('active:table.caption')}
                  columns={columns}
                  rows={rows}
                  rowKey={itemKey}
                  sort={sort}
                  onSortChange={onSortChange}
                  dataComplete
                  filters={filters}
                  onFiltersChange={onFiltersChange}
                  onCellFilter={onCellFilter}
                  onRowOpen={(item) => {
                    setSelection({ key: itemKey(item), item });
                  }}
                  empty={{
                    title: t('active:page.empty.filtered.title'),
                    description: t('active:page.empty.filtered.description'),
                    onClearFilters: clearFilters,
                    actions: otherKinds
                      ? [
                          {
                            label: t('active:page.empty.filtered.allKinds'),
                            onClick: () => {
                              set({ kind: 'ALL' }, { replace: false });
                            },
                            'data-testid': 'active-empty-all-kinds',
                          },
                        ]
                      : [],
                  }}
                  rowAttributes={(item) => ({
                    'data-testid': `active-row-${item.tx_id}`,
                    'data-elapsed-band': String(bandOf(item.elapsed_ms, thresholds)),
                    'data-selected': selection?.key === itemKey(item) ? 'true' : undefined,
                  })}
                />
              </div>
            </Card>
          </>
        )}
      </>
    );
  }

  // The server lists at most 2,000 items (meta.truncated on REST; a push has no meta).
  const listTruncated = items.length >= ACTIVE_MAX_ITEMS;

  const liveFacts = (
    <>
      <span className="active-live" data-state={liveState}>
        <span className="active-live__dot" aria-hidden="true" />
        <span
          className={`active-asof${asOf !== null && asOf > AS_OF_WARN_S ? ' active-asof--warn' : ''}`}
          title={t('active:asOf.title')}
          data-seconds={asOf ?? undefined}
          data-testid="active-asof"
        >
          {asOfText}
        </span>
      </span>
      {staleSeconds === null ? null : (
        <span
          className="active-stale"
          role="status"
          title={t('active:stale.title')}
          data-seconds={staleSeconds}
          data-testid="active-stale-badge"
        >
          {t('active:stale.badge', { seconds: staleSeconds })}
        </span>
      )}
      {polling ? (
        <span className="active-muted" data-testid="active-polling">
          {t('active:asOf.polling')}
        </span>
      ) : null}
    </>
  );

  return (
    <section
      className="active-page"
      data-testid="active-page"
      data-state={pageState}
      data-paused={String(paused)}
      data-source={shown?.source}
      data-snapshot-at={data?.snapshot_at ?? undefined}
      aria-labelledby="active-title"
    >
      <PageHeader
        titleId="active-title"
        title={t('active:page.title')}
        meta={liveFacts}
        actions={
          <>
            <ActiveGuide />
            <button
              type="button"
              className="control-button"
              aria-pressed={paused}
              // Nothing to freeze while no instance reports (a paused screen can still resume).
              disabled={shown === null || (!reporting && !paused)}
              title={t('active:pause.hint')}
              onClick={() => {
                setPaused(!paused);
              }}
              data-testid="active-pause"
            >
              {paused ? t('active:pause.resume') : t('active:pause.pause')}
            </button>
            {appId === null ? null : <RuleLink appId={appId} current={state} />}
          </>
        }
        description={t('active:page.description')}
      />
      {listTruncated ? (
        <Notice tone="muted" data-testid="active-truncated">
          {t('active:page.truncatedList', { count: items.length })}
        </Notice>
      ) : null}
      {appId === null || shown === null ? null : (
        <ActiveSummary
          summary={summary}
          instances={instanceMap}
          thresholds={thresholds}
          peak={peak}
          offline={offline.length}
        />
      )}
      {body}
    </section>
  );
}
