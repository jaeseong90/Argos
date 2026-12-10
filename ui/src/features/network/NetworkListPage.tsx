// SPDX-License-Identifier: Apache-2.0
//
// Network devices `/network` (docs/24 §12.2, ADR-0011 C-307): the first screen of the
// Infrastructure area, built to answer "which device is in trouble" at a glance. On top the summary
// tiles (devices, down, SNMP not responding, critical links down, collection errors, traps in the
// last hour), each of them a filter, and the devices down right now as direct links; under them
// the device table (state, name, address, vendor and model, type, profile, CPU, memory, uptime,
// interfaces up of total, response time, last poll, teams), worst state first by default. The
// search (`q`: name, address, sysName) and the state, vendor, type and namespace filters go to the
// server and live in the URL; the team filter is the top bar's (or a team name in the URL, the
// link of the team administration screen). Everything refreshes every 15 seconds (docs/24 §12.1,
// no WebSocket in v1). Pages of 200 load on demand up to 1,000 rows.
//
// Visibility (PD-5) is the server's: the lists hold the devices the user may see. Names, sysName,
// vendor, model and team names are device- or operator-typed strings: SafeText only (SEC-124).
import { useInfiniteQuery } from '@tanstack/react-query';
import { useEffect, useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { errorInfo } from '../../api/errors';
import {
  listNetworkDevices,
  NETWORK_LIST_MAX,
  NETWORK_REFRESH_MS,
  networkKeys,
  useNetworkSummary,
  type NetworkDeviceRow,
  type NetworkSummary,
} from '../../api/network';
import { untrusted } from '../../api/untrusted';
import { Card } from '../../components/Card';
import {
  COLUMN_WIDTH,
  DataTable,
  type DataTableColumn,
  type SortSpec,
} from '../../components/DataTable';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { Segmented } from '../../components/Segmented';
import { Select } from '../../components/Select';
import { useFormat } from '../../i18n/format';
import { hrefWithState } from '../../routes/navigation';
import {
  NETWORK_LIST_GROUPS,
  NETWORK_STATE_FILTERS,
  NetworkListQ,
} from '../../state/networkUrlState';
import { useCan } from '../../state/permissions';
import { useTeamFilter } from '../../state/teamFilter';
import { useClock } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { formatPercent } from '../../utils/format';
import { MISSING_DASH } from '../../utils/missing';

import { DeviceGroups, groupDevices } from './DeviceGroups';
import { LocationText, SeverityTag } from './fleetParts';
import { addressText } from './model';
import { Ago, DeviceStateBadge } from './parts';
import { ADMIN_NETWORK_PATH, devicePath, PROFILES_PATH } from './paths';
import { SavedViews } from './SavedViews';

import '../../components/controls.css';
import './network.css';

/** Delay between the last key of the search and the request. */
export const NETWORK_SEARCH_DEBOUNCE_MS = 300;
/** Devices down shown as links in the "down now" line before "+N more". */
export const DOWN_LINKS_SHOWN = 8;

/** The list sorts the server offers (docs/14 §4.27), with the direction it applies. */
const SERVER_SORTS: Readonly<Record<string, { readonly key: string; readonly desc: boolean }>> = {
  state: { key: 'state', desc: false },
  name: { key: 'name', desc: false },
  address: { key: 'address', desc: false },
  cpu: { key: 'cpu', desc: true },
  memory: { key: 'memory', desc: true },
  response: { key: 'response', desc: true },
  uptime: { key: 'uptime', desc: true },
  lastPoll: { key: 'last_poll', desc: true },
  alerts: { key: 'alerts', desc: true },
  location: { key: 'location', desc: false },
};

/** The default order: worst state first (down, SNMP not responding, unknown, up). */
export const DEFAULT_SORT = 'state';

/** The column id of a URL `sort` value (`state:asc`), or the default. */
export function sortColumnOf(sort: string | undefined): string {
  const key = sort?.split(':')[0];
  const found = Object.entries(SERVER_SORTS).find(([, s]) => s.key === key);
  return found?.[0] ?? DEFAULT_SORT;
}

type StateFilter = (typeof NETWORK_STATE_FILTERS)[number];

export function NetworkListPage() {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const navigate = useNavigate();
  const { state, set } = useUrlState(NetworkListQ);
  const team = useTeamFilter();
  const canManage = useCan('network.manage');
  const now = useClock(10_000);
  const q = state.q === undefined ? null : String(state.q);
  const sortColumn = sortColumnOf(state.sort);
  const serverSort = SERVER_SORTS[sortColumn] ?? { key: DEFAULT_SORT, desc: false };
  // The devices API filters by one team name; "My teams" with several teams keeps the loaded rows
  // of any of them (the server's visibility already holds a member to their teams, PD-5). A `team`
  // in the URL (the team administration screen's link) stands for the top bar's filter.
  const urlTeam = state.team === undefined ? undefined : String(state.team);
  const teamNames = useMemo(
    () => (urlTeam === undefined ? teamNamesOf(team.param, team.teams) : [urlTeam]),
    [urlTeam, team.param, team.teams],
  );
  const teamName = teamNames?.length === 1 ? teamNames[0] : undefined;

  // The search box writes `q` to the URL 300 ms after the last key.
  const [typed, setTyped] = useState(q ?? '');
  useEffect(() => {
    const next = typed.trim();
    if (next === (q ?? '')) {
      return undefined;
    }
    const timer = window.setTimeout(() => {
      set({ q: next === '' ? undefined : untrusted(next) }, { replace: true });
    }, NETWORK_SEARCH_DEBOUNCE_MS);
    return () => {
      window.clearTimeout(timer);
    };
  }, [typed, q, set]);

  const filters = {
    q: q ?? null,
    state: state.state === 'all' ? null : state.state,
    vendor: state.vendor ?? null,
    type: state.type ?? null,
    namespace: state.namespace ?? null,
    tag: state.tag ?? null,
    team: teamName ?? null,
    sort: serverSort.key,
  };
  const summary = useNetworkSummary(team.ready);
  const list = useInfiniteQuery({
    queryKey: networkKeys.devices(filters),
    queryFn: ({ pageParam, signal }) =>
      listNetworkDevices(
        {
          q: filters.q ?? undefined,
          state: filters.state ?? undefined,
          vendor: filters.vendor ?? undefined,
          type: filters.type ?? undefined,
          namespace: filters.namespace ?? undefined,
          tag: filters.tag ?? undefined,
          team: filters.team ?? undefined,
          sort: filters.sort,
          cursor: pageParam ?? undefined,
        },
        signal,
      ),
    enabled: team.ready,
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.meta.next_cursor ?? null,
    refetchInterval: NETWORK_REFRESH_MS,
    placeholderData: (previous) => previous,
    retry: false,
  });
  const rows = useMemo(() => {
    const all = list.data?.pages.flatMap((page) => page.data) ?? [];
    if (teamNames === null || teamNames.length <= 1) {
      return all;
    }
    const wanted = new Set(teamNames.map((name) => name.toLowerCase()));
    return all.filter((row) => row.teams.some((name) => wanted.has(name.toLowerCase())));
  }, [list.data, teamNames]);
  const capped = rows.length >= NETWORK_LIST_MAX;
  const hasMore = list.hasNextPage && !capped;
  const filtered =
    q !== null ||
    state.state !== 'all' ||
    filters.vendor !== null ||
    filters.type !== null ||
    filters.namespace !== null ||
    filters.tag !== null ||
    urlTeam !== undefined;
  const screenState: 'loading' | 'error' | 'empty' | 'ready' =
    !team.ready || list.isPending
      ? 'loading'
      : list.isError && list.data === undefined
        ? 'error'
        : rows.length === 0 && !filtered
          ? 'empty'
          : 'ready';
  const updatedAt = list.dataUpdatedAt > 0 ? list.dataUpdatedAt : null;

  const clearFilters = (): void => {
    setTyped('');
    set(
      {
        q: undefined,
        state: 'all',
        vendor: undefined,
        type: undefined,
        namespace: undefined,
        tag: undefined,
        team: undefined,
      },
      { replace: false },
    );
  };

  // The selected filter values as plain option keys (the options render the text with SafeText).
  const vendorValue: string = filters.vendor ?? '';
  const typeValue: string = filters.type ?? '';
  const namespaceValue: string = filters.namespace ?? '';
  // The filter choices come from the loaded rows (plus the current choice); the compiler memoizes.
  const vendorOptions = optionsOf(
    rows.map((row) => row.vendor),
    filters.vendor,
  );
  const typeOptions = optionsOf(
    rows.map((row) => row.type),
    filters.type,
  );
  const namespaceOptions = optionsOf(
    rows.map((row) => row.namespace),
    filters.namespace,
  );

  const columns = useDeviceColumns(state, now);

  const toolbar = (
    <span className="ndm-toolbar">
      <input
        className="ndm-input ndm-search"
        type="search"
        maxLength={256}
        value={typed}
        placeholder={t('network:list.searchPlaceholder')}
        aria-label={t('network:list.search')}
        onChange={(event) => {
          setTyped(event.target.value);
        }}
        data-testid="ndm-search"
      />
      <Select<StateFilter>
        ariaLabel={t('network:list.filter.state')}
        value={state.state}
        options={NETWORK_STATE_FILTERS.map((value) => ({
          value,
          label:
            value === 'all'
              ? t('network:list.filter.allStates')
              : t(`network:state.device.${value}`),
        }))}
        width="md"
        onChange={(next) => {
          set({ state: next }, { replace: false });
        }}
        data-testid="ndm-filter-state"
      />
      {vendorOptions.length > 0 && (
        <Select<string>
          ariaLabel={t('network:list.filter.vendor')}
          value={vendorValue}
          options={[
            { value: '', label: t('network:list.filter.allVendors') },
            ...vendorOptions.map((v) => ({ value: v, label: <SafeText value={untrusted(v)} /> })),
          ]}
          width="md"
          onChange={(next) => {
            set({ vendor: next === '' ? undefined : untrusted(next) }, { replace: false });
          }}
          data-testid="ndm-filter-vendor"
        />
      )}
      {typeOptions.length > 0 && (
        <Select<string>
          ariaLabel={t('network:list.filter.type')}
          value={typeValue}
          options={[
            { value: '', label: t('network:list.filter.allTypes') },
            ...typeOptions.map((v) => ({ value: v, label: <DeviceType type={v} /> })),
          ]}
          width="md"
          onChange={(next) => {
            set({ type: next === '' ? undefined : untrusted(next) }, { replace: false });
          }}
          data-testid="ndm-filter-type"
        />
      )}
      {(namespaceOptions.length > 1 || filters.namespace !== null) && (
        <Select<string>
          ariaLabel={t('network:list.filter.namespace')}
          value={namespaceValue}
          options={[
            { value: '', label: t('network:list.filter.allNamespaces') },
            ...namespaceOptions.map((v) => ({
              value: v,
              label: <SafeText value={untrusted(v)} />,
            })),
          ]}
          width="md"
          onChange={(next) => {
            set({ namespace: next === '' ? undefined : untrusted(next) }, { replace: false });
          }}
          data-testid="ndm-filter-namespace"
        />
      )}
      <Segmented
        ariaLabel={t('network:area.devices.group')}
        value={state.group}
        options={NETWORK_LIST_GROUPS.map((value) => ({
          value,
          label: t(`network:area.devices.groups.${value}`),
          'data-testid': `netarea-group-${value}`,
        }))}
        dense
        onChange={(next) => {
          set({ group: next }, { replace: false });
        }}
        data-testid="netarea-group"
      />
    </span>
  );

  return (
    <section
      className="ndm"
      aria-labelledby="ndm-title"
      data-testid="ndm-list-page"
      data-state={screenState}
      aria-busy={list.isFetching}
    >
      <PageHeader
        title={t('network:list.title')}
        titleId="ndm-title"
        description={t('network:list.description')}
        actions={
          <>
            <Link
              className="control-button"
              to={hrefWithState(PROFILES_PATH, state)}
              data-testid="ndm-profiles-link"
            >
              {t('network:list.profiles')}
            </Link>
            {canManage && (
              <Link
                className="control-button control-button--primary"
                to={ADMIN_NETWORK_PATH}
                data-testid="ndm-register"
              >
                {t('network:list.register')}
              </Link>
            )}
          </>
        }
      />
      <SummaryTiles
        summary={summary.data?.data ?? null}
        failed={summary.isError}
        active={state.state}
        onState={(next) => {
          set({ state: next }, { replace: false });
        }}
      />
      {summary.data !== undefined && summary.data.data.down_devices.length > 0 && (
        <DownNow
          summary={summary.data.data}
          hrefOf={(id) => hrefWithState(devicePath(id), state)}
        />
      )}
      <SavedViews />
      <Card
        title={t('network:list.caption')}
        description={
          updatedAt === null ? undefined : (
            <span data-testid="ndm-updated">
              {t('network:list.updated', { ago: format.relative(updatedAt, now) })}
            </span>
          )
        }
        actions={screenState === 'ready' ? toolbar : undefined}
        flush={screenState === 'ready' && rows.length > 0}
        data-testid="ndm-list"
      >
        {screenState === 'loading' ? (
          <LoadingState variant="table" rows={6} />
        ) : screenState === 'error' ? (
          <ErrorState
            error={errorInfo(list.error)}
            onRetry={() => {
              void list.refetch();
            }}
          />
        ) : screenState === 'empty' ? (
          team.param !== undefined ? (
            <EmptyState
              title={t('network:list.teamEmpty.title')}
              description={t('network:list.teamEmpty.description')}
              actions={[
                {
                  label: t('network:list.teamEmpty.action'),
                  onClick: () => {
                    team.set('all');
                  },
                  'data-testid': 'ndm-team-all',
                },
              ]}
              data-testid="ndm-team-empty"
            />
          ) : (
            <EmptyState
              title={t('network:list.empty.title')}
              description={
                canManage
                  ? t('network:list.empty.descriptionAdmin')
                  : t('network:list.empty.description')
              }
              actions={
                canManage
                  ? [
                      {
                        label: t('network:list.register'),
                        primary: true,
                        onClick: () => {
                          void navigate(ADMIN_NETWORK_PATH);
                        },
                        'data-testid': 'ndm-register-empty',
                      },
                    ]
                  : []
              }
              data-testid="ndm-empty"
            />
          )
        ) : (
          <>
            {list.isError && (
              <Notice tone="warn" className="ndm-notice" data-testid="ndm-refresh-error">
                {t('network:list.refreshError')}
              </Notice>
            )}
            {state.group !== 'none' ? (
              <DeviceGroups
                groups={groupDevices(rows, state.group)}
                columns={columns}
                onOpen={(row) => {
                  void navigate(hrefWithState(devicePath(row.entity_id), state));
                }}
              />
            ) : (
              <DataTable
                tableId="network-devices"
                caption={t('network:list.caption')}
                columns={columns}
                rows={rows}
                rowKey={(row) => row.entity_id}
                sort={{ id: sortColumn, desc: serverSort.desc }}
                onSortChange={(next: SortSpec | null) => {
                  const id = next?.id ?? DEFAULT_SORT;
                  const target = SERVER_SORTS[id];
                  set(
                    {
                      sort:
                        target === undefined || id === DEFAULT_SORT
                          ? undefined
                          : `${target.key}:${target.desc ? 'desc' : 'asc'}`,
                    },
                    { replace: false },
                  );
                }}
                visibleColumns={state.cols?.split(',')}
                onVisibleColumnsChange={(ids) => {
                  set({ cols: ids.join(',') }, { replace: true });
                }}
                onRowOpen={(row) => {
                  void navigate(hrefWithState(devicePath(row.entity_id), state));
                }}
                empty={{
                  title: t('network:list.noMatch.title'),
                  description: t('network:list.noMatch.description'),
                  onClearFilters: clearFilters,
                }}
                rowAttributes={(row) => ({
                  'data-entity-id': row.entity_id,
                  'data-state': row.state,
                })}
              />
            )}
            {list.isFetchNextPageError && (
              <Notice tone="error" className="ndm-notice" data-testid="ndm-more-error">
                {t('network:list.moreError')}
              </Notice>
            )}
            {hasMore && (
              <div className="ndm-more">
                <button
                  type="button"
                  className="control-button"
                  disabled={list.isFetchingNextPage}
                  onClick={() => {
                    void list.fetchNextPage();
                  }}
                  data-testid="ndm-load-more"
                >
                  {list.isFetchingNextPage
                    ? t('network:list.loadingMore')
                    : t('network:list.loadMore')}
                </button>
              </div>
            )}
            {capped && list.hasNextPage && (
              <Notice tone="warn" className="ndm-notice" data-testid="ndm-cap">
                {t('network:list.cap', { count: NETWORK_LIST_MAX })}
              </Notice>
            )}
          </>
        )}
      </Card>
    </section>
  );
}

/**
 * The team names of the top bar's team filter: null for "All teams", the caller's teams for "My
 * teams", the one team otherwise (an id not in the list: no names, so nothing is filtered).
 */
export function teamNamesOf(
  param: string | undefined,
  teams: readonly { readonly id: string; readonly name: string; readonly mine: boolean }[],
): readonly string[] | null {
  if (param === undefined) {
    return null;
  }
  const names =
    param === 'mine'
      ? teams.filter((team) => team.mine).map((team) => team.name)
      : teams.filter((team) => team.id === param).map((team) => team.name);
  return names.length === 0 ? null : names;
}

/** Distinct non-empty values, sorted, with the current filter value kept. */
function optionsOf(values: readonly (string | null)[], current: string | null): string[] {
  const set = new Set<string>();
  for (const value of values) {
    if (value !== null && value !== '') set.add(value);
  }
  if (current !== null) set.add(current);
  return [...set].sort((a, b) => a.localeCompare(b));
}

/** The device types of the built-in profiles (`type:`), shown in words. */
export const KNOWN_TYPES = [
  'router',
  'switch',
  'firewall',
  'load_balancer',
  'wireless',
  'ups',
  'printer',
  'server',
  'storage',
] as const;

/** A device type in words when the UI knows it, else the profile's key. */
export function DeviceType({ type }: { readonly type: string | null }) {
  const { t } = useTranslation(['common', 'network']);
  if (type === null) {
    return <span className="ndm-muted">{MISSING_DASH}</span>;
  }
  return (KNOWN_TYPES as readonly string[]).includes(type) ? (
    <>{t(`network:type.${type as (typeof KNOWN_TYPES)[number]}`)}</>
  ) : (
    <SafeText value={untrusted(type)} />
  );
}

function useDeviceColumns(
  state: Parameters<typeof hrefWithState>[1],
  now: number,
): DataTableColumn<NetworkDeviceRow>[] {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const percent = (value: number | null): ReactNode =>
    value === null ? (
      <span className="ndm-muted">{MISSING_DASH}</span>
    ) : (
      <span
        className={`ndm-num${value >= 90 ? ' ndm-num--critical' : value >= 70 ? ' ndm-num--warn' : ''}`}
      >
        {formatPercent(value / 100, format.locale, 1)}
      </span>
    );
  return [
    {
      id: 'state',
      header: t('network:list.col.state'),
      value: (row) => row.state,
      sortable: true,
      width: 168,
      render: (row) => <DeviceStateBadge state={row.state} data-testid="ndm-row-state" />,
    },
    {
      id: 'name',
      header: t('network:list.col.name'),
      value: (row) => row.name,
      sortable: true,
      grow: 2,
      minWidth: 160,
      render: (row) => (
        <span className="ndm-name-cell">
          <Link
            className="ndm-name-link"
            to={hrefWithState(devicePath(row.entity_id), state)}
            data-testid="ndm-row-link"
          >
            <SafeText value={row.name} />
          </Link>
          {row.collection === 'critical' && (
            <span className="pill pill--warn" data-testid="ndm-row-collection">
              {t('network:list.collectionProblem')}
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'alerts',
      header: t('network:area.col.alerts'),
      value: (row) => row.open_alerts,
      sortable: true,
      width: 128,
      render: (row) =>
        row.open_alerts === 0 ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <span className="ndm-name-cell" data-testid="netarea-row-alerts">
            <span className="ndm-num">{row.open_alerts}</span>
            {row.alert_severity !== null && <SeverityTag severity={row.alert_severity} />}
          </span>
        ),
    },
    {
      id: 'location',
      header: t('network:area.col.location'),
      value: (row) => row.location?.rack ?? null,
      sortable: true,
      grow: 1,
      minWidth: 160,
      render: (row) => <LocationText location={row.location ?? null} />,
    },
    {
      id: 'address',
      header: t('network:list.col.address'),
      value: (row) => addressText(row.address, row.port),
      sortable: true,
      width: 136,
      render: (row) => <span className="ndm-mono">{addressText(row.address, row.port)}</span>,
    },
    {
      id: 'model',
      header: t('network:list.col.model'),
      value: (row) => [row.vendor, row.model].filter((v) => v !== null).join(' '),
      grow: 1,
      minWidth: 140,
      render: (row) =>
        row.vendor === null && row.model === null ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <span className="ndm-vendor-model">
            {row.vendor !== null && <SafeText value={row.vendor} />}
            {row.model !== null && (
              <span className="ndm-muted">
                <SafeText value={row.model} />
              </span>
            )}
          </span>
        ),
    },
    {
      id: 'type',
      header: t('network:list.col.type'),
      value: (row) => row.type,
      width: 120,
      defaultHidden: true,
      render: (row) => <DeviceType type={row.type} />,
    },
    {
      id: 'profile',
      header: t('network:list.col.profile'),
      value: (row) => row.profile,
      width: 140,
      defaultHidden: true,
      render: (row) =>
        row.profile === null ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <span className="ndm-mono">{row.profile}</span>
        ),
    },
    {
      id: 'cpu',
      header: t('network:list.col.cpu'),
      value: (row) => row.cpu_percent,
      sortable: true,
      width: COLUMN_WIDTH.number,
      align: 'end',
      render: (row) => percent(row.cpu_percent),
    },
    {
      id: 'memory',
      header: t('network:list.col.memory'),
      value: (row) => row.memory_percent,
      sortable: true,
      width: COLUMN_WIDTH.number + 8,
      align: 'end',
      render: (row) => percent(row.memory_percent),
    },
    {
      id: 'uptime',
      header: t('network:list.col.uptime'),
      value: (row) => row.uptime_seconds,
      sortable: true,
      width: COLUMN_WIDTH.number + 8,
      align: 'end',
      render: (row) =>
        row.uptime_seconds === null ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <span className="ndm-num">{format.duration(row.uptime_seconds * 1000)}</span>
        ),
    },
    {
      id: 'interfaces',
      header: t('network:list.col.interfaces'),
      value: (row) => row.interfaces_up,
      width: COLUMN_WIDTH.number + 12,
      align: 'end',
      render: (row) =>
        row.interfaces_total === 0 ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <span className="ndm-num" data-testid="ndm-row-interfaces">
            {t('network:list.interfacesUp', {
              up: row.interfaces_up,
              total: row.interfaces_total,
            })}
          </span>
        ),
    },
    {
      id: 'response',
      header: t('network:list.col.response'),
      value: (row) => row.response_ms,
      sortable: true,
      width: COLUMN_WIDTH.number + 8,
      align: 'end',
      render: (row) =>
        row.response_ms === null ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <span className="ndm-num">{format.duration(row.response_ms)}</span>
        ),
    },
    {
      id: 'lastPoll',
      header: t('network:list.col.lastPoll'),
      value: (row) => (row.last_poll_at === null ? null : Date.parse(row.last_poll_at)),
      sortable: true,
      width: 116,
      timeZone: false,
      render: (row) => <Ago iso={row.last_poll_at} now={now} />,
    },
    {
      id: 'teams',
      header: t('network:list.col.teams'),
      value: (row) => row.teams.join(', '),
      width: 140,
      defaultHidden: true,
      render: (row) =>
        row.teams.length === 0 ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <span className="ndm-teams">
            {row.teams.map((name) => (
              <SafeText key={name} value={name} />
            ))}
          </span>
        ),
    },
  ];
}

/** One summary tile: a count, red or yellow when it is a problem, a filter when clicked. */
function Tile({
  id,
  label,
  value,
  tone,
  pressed,
  onClick,
  note,
}: {
  readonly id: string;
  readonly label: string;
  readonly value: number | null;
  readonly tone: 'neutral' | 'down' | 'warn';
  readonly pressed?: boolean;
  readonly onClick?: () => void;
  readonly note?: string;
}) {
  const format = useFormat();
  const problem = value !== null && value > 0 && tone !== 'neutral';
  const body = (
    <>
      <span className="ndm-tile__label">{label}</span>
      <span className="ndm-tile__value" data-testid={`ndm-tile-${id}-value`}>
        {value === null ? MISSING_DASH : format.number(value)}
      </span>
      {note !== undefined && <span className="ndm-tile__note">{note}</span>}
    </>
  );
  const className = `ndm-tile ndm-tile--${problem ? tone : 'neutral'}`;
  return onClick === undefined ? (
    <div className={className} data-testid={`ndm-tile-${id}`} data-value={value ?? 'null'}>
      {body}
    </div>
  ) : (
    <button
      type="button"
      className={className}
      aria-pressed={pressed ?? false}
      onClick={onClick}
      data-testid={`ndm-tile-${id}`}
      data-value={value ?? 'null'}
    >
      {body}
    </button>
  );
}

/**
 * The summary tiles (docs/24 §12.2): devices, down, SNMP not responding, critical links down,
 * collection errors and traps in the last hour ("Off" until trap reception is on). Down and SNMP
 * not responding filter the table; pressing the active one again clears the filter.
 */
export function SummaryTiles({
  summary,
  failed,
  active,
  onState,
}: {
  readonly summary: NetworkSummary | null;
  readonly failed: boolean;
  readonly active: StateFilter;
  readonly onState: (state: StateFilter) => void;
}) {
  const { t } = useTranslation(['common', 'network']);
  if (summary === null) {
    return failed ? (
      <Notice tone="warn" data-testid="ndm-summary-error">
        {t('network:summary.error')}
      </Notice>
    ) : (
      <LoadingState variant="tiles" />
    );
  }
  const byState = (key: string): number => summary.devices_by_state[key] ?? 0;
  const toggle = (state: StateFilter) => () => {
    onState(active === state ? 'all' : state);
  };
  return (
    <div
      className="ndm-tiles"
      role="group"
      aria-label={t('network:summary.label')}
      data-testid="ndm-summary"
    >
      <Tile
        id="devices"
        label={t('network:summary.devices')}
        value={summary.devices_total}
        tone="neutral"
        pressed={active === 'all'}
        onClick={() => {
          onState('all');
        }}
      />
      <Tile
        id="down"
        label={t('network:summary.down')}
        value={byState('down')}
        tone="down"
        pressed={active === 'down'}
        onClick={toggle('down')}
      />
      <Tile
        id="unresponsive"
        label={t('network:summary.unresponsive')}
        value={byState('unresponsive')}
        tone="warn"
        pressed={active === 'unresponsive'}
        onClick={toggle('unresponsive')}
      />
      <Tile
        id="critical-links"
        label={t('network:summary.criticalLinks')}
        value={summary.critical_links_down}
        tone="down"
      />
      <Tile
        id="collection-errors"
        label={t('network:summary.collectionErrors')}
        value={summary.collection_errors}
        tone="warn"
      />
      <Tile
        id="traps"
        label={t('network:summary.traps')}
        value={summary.traps_1h}
        tone="neutral"
        {...(summary.traps_1h === null ? { note: t('network:summary.trapsOff') } : {})}
      />
    </div>
  );
}

/** The devices down now as direct links (the first few, then "+N more" filters the table). */
function DownNow({
  summary,
  hrefOf,
}: {
  readonly summary: NetworkSummary;
  readonly hrefOf: (entityId: string) => string;
}) {
  const { t } = useTranslation(['common', 'network']);
  const shown = summary.down_devices.slice(0, DOWN_LINKS_SHOWN);
  const more = (summary.devices_by_state.down ?? summary.down_devices.length) - shown.length;
  return (
    <div className="ndm-down-now" role="status" data-testid="ndm-down-now">
      <span className="ndm-down-now__label">{t('network:list.downNow')}</span>
      <ul className="ndm-down-now__list">
        {shown.map((device) => (
          <li key={device.entity_id}>
            <Link to={hrefOf(device.entity_id)} data-testid="ndm-down-link">
              <SafeText value={device.name} />
            </Link>
            <span className="ndm-muted ndm-mono">{device.address}</span>
          </li>
        ))}
      </ul>
      {more > 0 && (
        <span className="ndm-muted" data-testid="ndm-down-more">
          {t('network:list.downMore', { count: more })}
        </span>
      )}
    </div>
  );
}
