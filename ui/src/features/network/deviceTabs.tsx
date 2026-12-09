// SPDX-License-Identifier: Apache-2.0
//
// The tabs of one network device (docs/24 §12.2): overview, interfaces, hardware, neighbours,
// events, metrics, settings (administrators) and collection state. Each tab reads on its own and
// fails on its own; the device header stays. Strings the device reported are SafeText only.
import { useInfiniteQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import { useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { errorInfo } from '../../api/errors';
import { metricRequest, useCatalogNames, useMetricQuery } from '../../api/metrics';
import {
  getAdminDevice,
  getNetworkDependencies,
  listNetworkCredentials,
  listNetworkEvents,
  listNetworkHardware,
  listNetworkInterfaces,
  listNetworkNeighbors,
  NETWORK_EVENTS_MAX,
  NETWORK_REFRESH_MS,
  networkKeys,
  overrideNetworkInterface,
  updateNetworkDevice,
  useNetworkAdminRead,
  useNetworkInterfaces,
  useNetworkRead,
  type NetworkCredential,
  type NetworkDependencies,
  type NetworkDeviceDetail,
  type NetworkDeviceSettings,
  type NetworkEvent,
  type NetworkHardware,
  type NetworkInterface,
  type NetworkInterfaceOverrideRequest,
  type NetworkItemHealth,
  type NetworkMonitoring,
  type NetworkNeighbor,
} from '../../api/network';
import { untrusted } from '../../api/untrusted';
import { Card } from '../../components/Card';
import { COLUMN_WIDTH, DataTable, type DataTableColumn } from '../../components/DataTable';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { SafeText } from '../../components/SafeText';
import { Select } from '../../components/Select';
import { Switch } from '../../components/Switch';
import { useFormat } from '../../i18n/format';
import { hrefWithState } from '../../routes/navigation';
import {
  INTERFACE_SORTS,
  INTERFACE_STATE_FILTERS,
  NetworkDeviceQ,
  type InterfaceSort,
} from '../../state/networkUrlState';
import { useCan } from '../../state/permissions';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { formatPercent } from '../../utils/format';
import { MISSING_DASH } from '../../utils/missing';
import { AlertDialog } from '../alerts/common/AlertDialog';
import { MetricResultsView } from '../metrics/MetricResultsView';

import { deviceFilters, NdmCharts, type NdmChartSpec } from './charts';
import { DeviceTeamsField, sameTeamIds } from './DeviceTeamsField';
import { EVENT_KEYS, EVENTS_MAX_RANGE_MS, EventChange, EventTypeBadge } from './events';
import {
  EVENT_TYPES,
  ERROR_PERCENT_WARN,
  formatSpeed,
  hardwareTree,
  isFilterReason,
  lastChangeAgoSeconds,
  ratePair,
  utilizationLevel,
} from './model';
import {
  Ago,
  BitRate,
  InterfaceStateBadge,
  ItemStatusBadge,
  ReadState,
  useItemName,
  useReason,
} from './parts';
import { ADMIN_NETWORK_PATH, devicePath, interfacePath } from './paths';

/** Rows of the overview's busiest interfaces and latest events. */
export const OVERVIEW_TOP = 5;
export const OVERVIEW_EVENTS = 8;
/** Most interfaces one device tab keeps loaded (pages of 200). */
export const INTERFACES_MAX = 2_000;

const DAY_MS = 24 * 60 * 60 * 1000;

// ---------------------------------------------------------------------------------------------
// Overview
// ---------------------------------------------------------------------------------------------

export function OverviewTab({
  detail,
  entityId,
}: {
  readonly detail: NetworkDeviceDetail;
  readonly entityId: string;
}) {
  const { t } = useTranslation(['common', 'network']);
  const time = useTimeRange();
  const range = useMemo(
    () => ({ from: time.queryRange.from, to: time.queryRange.to }),
    [time.queryRange.from, time.queryRange.to],
  );
  const name = String(detail.device.name);
  const namespace = detail.device.namespace;
  const filters = useMemo(() => deviceFilters({ name, namespace }), [name, namespace]);
  const specs = useMemo(
    (): NdmChartSpec[] => [
      {
        id: 'cpu',
        title: t('network:chart.cpu'),
        metric: 'snmp_cpu_utilization_percent',
        unit: 'percent',
        time: 'avg',
        space: 'avg',
      },
      {
        id: 'memory',
        title: t('network:chart.memory'),
        metric: 'snmp_memory_utilization_percent',
        unit: 'percent',
        time: 'avg',
        space: 'max',
      },
      {
        id: 'response',
        title: t('network:chart.response'),
        metric: 'snmp_device_response_ms',
        unit: 'ms',
        time: 'avg',
        space: 'avg',
      },
      {
        id: 'ping',
        title: t('network:chart.ping'),
        metric: 'snmp_device_ping_rtt_ms',
        unit: 'ms',
        groupBy: 'method',
        time: 'avg',
        space: 'avg',
      },
    ],
    [t],
  );
  return (
    <>
      <NdmCharts
        specs={specs}
        filters={filters}
        range={range}
        {...(time.live ? { refetchMs: NETWORK_REFRESH_MS } : {})}
        syncKey={`ndm-device-${entityId}`}
        data-testid="ndm-device-charts"
      />
      <div className="ndm-grid-2">
        <BusiestInterfaces entityId={entityId} />
        <LatestEvents entityId={entityId} />
      </div>
    </>
  );
}

/** The five busiest monitored interfaces (highest of in and out utilisation). */
function BusiestInterfaces({ entityId }: { readonly entityId: string }) {
  const { t } = useTranslation(['common', 'network']);
  const { state } = useUrlState(NetworkDeviceQ);
  const query = useNetworkInterfaces(entityId, {
    sort: 'utilization',
    monitored: 'true',
    limit: OVERVIEW_TOP,
  });
  return (
    <Card title={t('network:device.busiest')} compact data-testid="ndm-device-busiest">
      <ReadState query={query} variant="table" data-testid="ndm-device-busiest">
        {() => {
          const rows = query.data?.data ?? [];
          return rows.length === 0 ? (
            <p className="ndm-muted">{t('network:device.noInterfaces')}</p>
          ) : (
            <ul className="ndm-steps">
              {rows.map((row) => {
                const util = ratePair(row.rates, 'utilization_percent');
                return (
                  <li key={row.if_index} data-testid="ndm-device-busiest-row">
                    <InterfaceStateBadge status={row.status} />
                    <InterfaceName row={row} state={state} />
                    <UtilizationText value={util.in} label={t('network:chart.in')} />
                    <UtilizationText value={util.out} label={t('network:chart.out')} />
                  </li>
                );
              })}
            </ul>
          );
        }}
      </ReadState>
    </Card>
  );
}

function LatestEvents({ entityId }: { readonly entityId: string }) {
  const { t } = useTranslation(['common', 'network']);
  const now = useClock(60_000);
  const query = useNetworkRead<NetworkEvent[]>(entityId, 'events-latest', {}, (signal) =>
    listNetworkEvents(
      entityId,
      { from: now - DAY_MS, to: now },
      { limit: OVERVIEW_EVENTS },
      signal,
    ),
  );
  return (
    <Card title={t('network:device.latestEvents')} compact data-testid="ndm-device-latest-events">
      <ReadState query={query} variant="table" data-testid="ndm-device-latest-events">
        {() => {
          const rows = query.data?.data ?? [];
          return rows.length === 0 ? (
            <p className="ndm-muted">{t('network:events.none24h')}</p>
          ) : (
            <ul className="ndm-steps">
              {rows.map((event, index) => (
                <li key={`${event.ts}-${String(index)}`} data-testid="ndm-device-latest-event">
                  <EventTypeBadge type={event.type} />
                  <Ago iso={event.ts} now={now} />
                  <EventChange event={event} />
                </li>
              ))}
            </ul>
          );
        }}
      </ReadState>
    </Card>
  );
}

function UtilizationText({
  value,
  label,
}: {
  readonly value: number | null;
  readonly label: string;
}) {
  const format = useFormat();
  if (value === null) {
    return <span className="ndm-muted">{MISSING_DASH}</span>;
  }
  const level = utilizationLevel(value);
  return (
    <span className="ndm-num">
      <span className="ndm-muted">{label} </span>
      <span className={level === 'ok' ? '' : `ndm-num--${level}`}>
        {formatPercent(value / 100, format.locale, 1)}
      </span>
    </span>
  );
}

function InterfaceName({
  row,
  state,
}: {
  readonly row: NetworkInterface;
  readonly state: Parameters<typeof hrefWithState>[1];
}) {
  return (
    <span className="ndm-cell-stack">
      {row.entity_id === null ? (
        <SafeText value={row.name} />
      ) : (
        <Link to={hrefWithState(interfacePath(row.entity_id), state)} data-testid="ndm-if-link">
          <SafeText value={row.name} />
        </Link>
      )}
      {row.if_alias !== null && row.if_alias !== '' && (
        <span className="ndm-muted">
          <SafeText value={row.if_alias} />
        </span>
      )}
    </span>
  );
}

// ---------------------------------------------------------------------------------------------
// Interfaces
// ---------------------------------------------------------------------------------------------

/** The interface sorts the server offers and whether it sorts them descending. */
const INTERFACE_SORT_DESC: Readonly<Record<InterfaceSort, boolean>> = {
  index: false,
  name: false,
  status: false,
  utilization: true,
  traffic: true,
  errors: true,
};

/** Which table column each server sort belongs to. */
const SORT_COLUMN: Readonly<Record<InterfaceSort, string>> = {
  index: 'index',
  name: 'name',
  status: 'status',
  utilization: 'utilization',
  traffic: 'traffic',
  errors: 'errors',
};

export function InterfacesTab({
  detail,
  entityId,
}: {
  readonly detail: NetworkDeviceDetail;
  readonly entityId: string;
}) {
  const { t } = useTranslation(['common', 'network']);
  const { state, set } = useUrlState(NetworkDeviceQ);
  const canManage = useCan('network.manage');
  const [editing, setEditing] = useState<NetworkInterface | null>(null);
  const [typed, setTyped] = useState(state.ifq === undefined ? '' : String(state.ifq));
  const params = {
    monitored: state.monitored,
    ...(state.ifstate === 'all' ? {} : { state: state.ifstate }),
    ...(state.critical ? { critical: true } : {}),
    sort: state.ifsort,
  } as const;
  const key: Record<string, string> = {
    monitored: params.monitored,
    state: state.ifstate,
    critical: String(state.critical),
    sort: params.sort,
  };
  const list = useInfiniteQuery({
    queryKey: networkKeys.read(entityId, 'interfaces-tab', key),
    queryFn: ({ pageParam, signal }) =>
      listNetworkInterfaces(
        entityId,
        { ...params, ...(pageParam === null ? {} : { cursor: pageParam }) },
        signal,
      ),
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.meta.next_cursor ?? null,
    refetchInterval: NETWORK_REFRESH_MS,
    placeholderData: (previous) => previous,
    retry: false,
  });
  const all = useMemo(() => list.data?.pages.flatMap((page) => page.data) ?? [], [list.data]);
  const needle = typed.trim().toLowerCase();
  const rows = useMemo(
    () =>
      needle === ''
        ? all
        : all.filter((row) =>
            [row.name, row.if_alias, row.if_descr, row.if_name]
              .filter((v): v is NonNullable<typeof v> => v !== null)
              .some((v) => v.toLowerCase().includes(needle)),
          ),
    [all, needle],
  );
  const columns = useInterfaceColumns(detail, state, canManage ? setEditing : null);
  const capped = all.length >= INTERFACES_MAX;
  const filtered = state.ifstate !== 'all' || state.critical || needle !== '';
  return (
    <Card
      title={t('network:interfaces.title')}
      description={t('network:interfaces.summary', {
        up: detail.device.interfaces_up,
        monitored: detail.device.interfaces_monitored,
        total: detail.device.interfaces_total,
      })}
      flush
      data-testid="ndm-interfaces"
      toolbar={
        <span className="ndm-toolbar">
          <input
            className="ndm-input ndm-search"
            type="search"
            maxLength={128}
            value={typed}
            placeholder={t('network:interfaces.searchPlaceholder')}
            aria-label={t('network:interfaces.search')}
            onChange={(event) => {
              setTyped(event.target.value);
            }}
            onBlur={() => {
              const next = typed.trim();
              set({ ifq: next === '' ? undefined : untrusted(next) }, { replace: true });
            }}
            data-testid="ndm-if-search"
          />
          <Select
            ariaLabel={t('network:interfaces.filter.state')}
            value={state.ifstate}
            options={INTERFACE_STATE_FILTERS.map((value) => ({
              value,
              label:
                value === 'all'
                  ? t('network:interfaces.filter.allStates')
                  : t(`network:state.interface.${value}`),
            }))}
            width="md"
            onChange={(next) => {
              set({ ifstate: next }, { replace: false });
            }}
            data-testid="ndm-if-filter-state"
          />
          <Select
            ariaLabel={t('network:interfaces.filter.monitored')}
            value={state.monitored}
            options={(['true', 'all', 'false'] as const).map((value) => ({
              value,
              label: t(`network:interfaces.monitored.${value}`),
            }))}
            width="md"
            onChange={(next) => {
              set({ monitored: next }, { replace: false });
            }}
            data-testid="ndm-if-filter-monitored"
          />
          <Switch
            checked={state.critical}
            label={t('network:interfaces.criticalOnly')}
            onChange={(next) => {
              set({ critical: next }, { replace: false });
            }}
            data-testid="ndm-if-critical"
          />
        </span>
      }
    >
      {list.data === undefined ? (
        list.isPending ? (
          <LoadingState variant="table" rows={8} slowHint="wait" />
        ) : (
          <ErrorState
            error={errorInfo(list.error)}
            onRetry={() => {
              void list.refetch();
            }}
          />
        )
      ) : (
        <>
          {list.isError && (
            <Notice tone="warn" className="ndm-notice">
              {t('network:list.refreshError')}
            </Notice>
          )}
          <DataTable
            tableId="network-interfaces"
            caption={t('network:interfaces.title')}
            columns={columns}
            rows={rows}
            rowKey={(row) => String(row.if_index)}
            sort={{ id: SORT_COLUMN[state.ifsort], desc: INTERFACE_SORT_DESC[state.ifsort] }}
            onSortChange={(next) => {
              const id = (next?.id ?? 'index') as InterfaceSort;
              set(
                { ifsort: (INTERFACE_SORTS as readonly string[]).includes(id) ? id : 'index' },
                { replace: false },
              );
            }}
            rowAttributes={(row) => ({
              'data-if-index': String(row.if_index),
              'data-status': row.status,
              'data-critical': String(row.critical),
            })}
            empty={
              filtered
                ? {
                    title: t('network:interfaces.noMatch'),
                    onClearFilters: () => {
                      setTyped('');
                      set({ ifstate: 'all', critical: false, ifq: undefined }, { replace: false });
                    },
                  }
                : {
                    title: t('network:interfaces.none'),
                    description: t('network:interfaces.noneHint'),
                  }
            }
          />
          {list.hasNextPage && !capped && (
            <div className="ndm-more">
              <button
                type="button"
                className="control-button"
                disabled={list.isFetchingNextPage}
                onClick={() => {
                  void list.fetchNextPage();
                }}
                data-testid="ndm-if-more"
              >
                {list.isFetchingNextPage
                  ? t('network:list.loadingMore')
                  : t('network:list.loadMore')}
              </button>
            </div>
          )}
        </>
      )}
      {editing !== null && (
        <InterfaceOverrideDialog
          entityId={entityId}
          row={editing}
          onClose={() => {
            setEditing(null);
          }}
        />
      )}
    </Card>
  );
}

function useInterfaceColumns(
  detail: NetworkDeviceDetail,
  state: Parameters<typeof hrefWithState>[1],
  onEdit: ((row: NetworkInterface) => void) | null,
): DataTableColumn<NetworkInterface>[] {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const reasonOf = useFilterReason();
  const percent = (value: number | null, warn: number, critical: number): ReactNode =>
    value === null ? (
      <span className="ndm-muted">{MISSING_DASH}</span>
    ) : (
      <span
        className={`ndm-num${value >= critical ? ' ndm-num--critical' : value >= warn ? ' ndm-num--warn' : ''}`}
      >
        {formatPercent(value / 100, format.locale, value < 1 && value > 0 ? 2 : 1)}
      </span>
    );
  const columns: DataTableColumn<NetworkInterface>[] = [
    {
      id: 'status',
      header: t('network:interfaces.col.status'),
      value: (row) => row.status,
      sortable: true,
      width: COLUMN_WIDTH.status,
      render: (row) => <InterfaceStateBadge status={row.status} data-testid="ndm-if-status" />,
    },
    {
      id: 'index',
      header: t('network:interfaces.col.index'),
      value: (row) => row.if_index,
      sortable: true,
      width: 64,
      align: 'end',
      defaultHidden: true,
    },
    {
      id: 'name',
      header: t('network:interfaces.col.name'),
      value: (row) => row.name,
      sortable: true,
      grow: 2,
      minWidth: 180,
      render: (row) => (
        <span className="ndm-name-cell">
          <InterfaceName row={row} state={state} />
          {row.critical && (
            <span className="pill" data-testid="ndm-if-critical-pill">
              {t('network:interfaces.critical')}
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'speed',
      header: t('network:interfaces.col.speed'),
      value: (row) => row.speed_bps,
      width: 96,
      align: 'end',
      render: (row) => {
        const speed = formatSpeed(row.custom_speed_in ?? row.speed_bps);
        const expected = row.expected_speed ?? row.max_speed_30d;
        const slow =
          row.status === 'up' &&
          row.speed_bps !== null &&
          expected !== null &&
          row.speed_bps < expected;
        return speed === null ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <span
            className={`ndm-num${slow ? ' ndm-num--warn' : ''}`}
            data-testid="ndm-if-speed"
            data-slow={slow ? 'true' : undefined}
          >
            {speed}
            {slow &&
              ` (${t('network:interfaces.expected', { speed: formatSpeed(expected) ?? '' })})`}
          </span>
        );
      },
    },
    {
      id: 'utilization',
      header: t('network:interfaces.col.utilization'),
      value: (row) => ratePair(row.rates, 'utilization_percent').max,
      sortable: true,
      width: 132,
      align: 'end',
      render: (row) => {
        const pair = ratePair(row.rates, 'utilization_percent');
        return (
          <span className="ndm-cell-stack" data-testid="ndm-if-utilization">
            <span>
              <span className="ndm-muted">{t('network:chart.in')} </span>
              {percent(pair.in, 70, 90)}
            </span>
            <span>
              <span className="ndm-muted">{t('network:chart.out')} </span>
              {percent(pair.out, 70, 90)}
            </span>
          </span>
        );
      },
    },
    {
      id: 'traffic',
      header: t('network:interfaces.col.traffic'),
      value: (row) => ratePair(row.rates, 'bps').max,
      sortable: true,
      width: 132,
      align: 'end',
      render: (row) => {
        const pair = ratePair(row.rates, 'bps');
        return (
          <span className="ndm-cell-stack">
            <span>
              <span className="ndm-muted">{t('network:chart.in')} </span>
              <BitRate value={pair.in} />
            </span>
            <span>
              <span className="ndm-muted">{t('network:chart.out')} </span>
              <BitRate value={pair.out} />
            </span>
          </span>
        );
      },
    },
    {
      id: 'errors',
      header: t('network:interfaces.col.errors'),
      value: (row) => ratePair(row.rates, 'error_percent').max,
      sortable: true,
      width: 104,
      align: 'end',
      render: (row) => percent(ratePair(row.rates, 'error_percent').max, ERROR_PERCENT_WARN, 5),
    },
    {
      id: 'discards',
      header: t('network:interfaces.col.discards'),
      value: (row) => ratePair(row.rates, 'discard_percent').max,
      width: 104,
      align: 'end',
      render: (row) => percent(ratePair(row.rates, 'discard_percent').max, ERROR_PERCENT_WARN, 5),
    },
    {
      id: 'lastChange',
      header: t('network:interfaces.col.lastChange'),
      value: (row) => lastChangeAgoSeconds(detail.device.uptime_seconds, row.last_change_ticks),
      width: 112,
      align: 'end',
      render: (row) => {
        const ago = lastChangeAgoSeconds(detail.device.uptime_seconds, row.last_change_ticks);
        return ago === null ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <span className="ndm-num">
            {t('network:interfaces.ago', { duration: format.duration(ago * 1000) })}
          </span>
        );
      },
    },
    {
      id: 'monitored',
      header: t('network:interfaces.col.monitored'),
      value: (row) => (row.monitored ? 1 : 0),
      width: 160,
      render: (row) =>
        row.monitored ? (
          <span>{t('network:interfaces.monitoredYes')}</span>
        ) : (
          <span
            className="ndm-muted"
            data-testid="ndm-if-filter-reason"
            data-reason={row.filter_reason ?? ''}
          >
            {reasonOf(row.filter_reason)}
          </span>
        ),
    },
    {
      id: 'type',
      header: t('network:interfaces.col.type'),
      value: (row) => row.if_type,
      width: 72,
      align: 'end',
      defaultHidden: true,
    },
    {
      id: 'mac',
      header: t('network:interfaces.col.mac'),
      value: (row) => row.mac,
      width: 148,
      defaultHidden: true,
      render: (row) =>
        row.mac === null ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <span className="ndm-mono">
            <SafeText value={row.mac} />
          </span>
        ),
    },
  ];
  if (onEdit !== null) {
    columns.push({
      id: 'actions',
      header: t('network:interfaces.col.actions'),
      value: () => null,
      width: 88,
      hideable: false,
      render: (row) => (
        <button
          type="button"
          className="control-button control-button--dense"
          onClick={() => {
            onEdit(row);
          }}
          data-testid="ndm-if-edit"
        >
          {t('network:interfaces.edit')}
        </button>
      ),
    });
  }
  return columns;
}

/** Why an interface is not monitored, in words. */
function useFilterReason(): (code: string | null) => string {
  const { t } = useTranslation(['common', 'network']);
  return (code) =>
    isFilterReason(code)
      ? t(`network:interfaces.filterReason.${code}`)
      : code === null
        ? t('network:interfaces.notMonitored')
        : code;
}

/**
 * An administrator's interface override (docs/24 §5.3, §6.5): monitor or not, critical or not
 * (or back to automatic), the expected speed of the speed-drop check, the metric groups.
 */
function InterfaceOverrideDialog({
  entityId,
  row,
  onClose,
}: {
  readonly entityId: string;
  readonly row: NetworkInterface;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation(['common', 'network']);
  const client = useQueryClient();
  const [monitor, setMonitor] = useState<'auto' | 'on' | 'off'>(
    row.monitor_override === null ? 'auto' : row.monitor_override ? 'on' : 'off',
  );
  const [critical, setCritical] = useState<'auto' | 'on' | 'off'>(
    row.critical_override === null ? 'auto' : row.critical_override ? 'on' : 'off',
  );
  const [expectedMbps, setExpectedMbps] = useState(
    row.expected_speed === null ? '' : String(row.expected_speed / 1e6),
  );
  const [extended, setExtended] = useState(row.metric_groups !== 'core');
  const expectedValid =
    expectedMbps.trim() === '' || /^\d{1,7}(\.\d{1,3})?$/.test(expectedMbps.trim());
  const save = useMutation({
    mutationFn: () => {
      const body: NetworkInterfaceOverrideRequest = {
        ...(monitor === 'auto' ? {} : { monitor: monitor === 'on' }),
        ...(critical === 'auto' ? {} : { critical: critical === 'on' }),
        ...(expectedMbps.trim() === ''
          ? {}
          : { expected_speed: Math.round(Number(expectedMbps.trim()) * 1e6) }),
        metric_groups: extended ? 'core,extended' : 'core',
      };
      if (row.entity_id === null) {
        throw new Error('interface without entity');
      }
      return overrideNetworkInterface(row.entity_id, body);
    },
    onSuccess: () => {
      void client.invalidateQueries({ queryKey: networkKeys.read(entityId, 'interfaces-tab') });
      void client.invalidateQueries({ queryKey: networkKeys.all() });
      onClose();
    },
  });
  const tri = (
    value: 'auto' | 'on' | 'off',
    onChange: (v: 'auto' | 'on' | 'off') => void,
    label: string,
    testId: string,
  ) => (
    <label className="ndm-field">
      <span>{label}</span>
      <Select
        ariaLabel={label}
        value={value}
        options={(['auto', 'on', 'off'] as const).map((v) => ({
          value: v,
          label: t(`network:override.${v}`),
        }))}
        width="block"
        onChange={onChange}
        data-testid={testId}
      />
    </label>
  );
  const monitorField = tri(
    monitor,
    setMonitor,
    t('network:override.monitor'),
    'ndm-if-override-monitor',
  );
  const criticalField = tri(
    critical,
    setCritical,
    t('network:override.critical'),
    'ndm-if-override-critical',
  );
  return (
    <AlertDialog
      open
      size="narrow"
      title={t('network:override.title')}
      onClose={onClose}
      data-testid="ndm-if-override"
      footer={
        <>
          <button
            type="button"
            className="control-button"
            onClick={onClose}
            data-testid="ndm-if-override-cancel"
          >
            {t('network:common.cancel')}
          </button>
          <button
            type="button"
            className="control-button control-button--primary"
            disabled={save.isPending || !expectedValid || row.entity_id === null}
            onClick={() => {
              save.mutate();
            }}
            data-testid="ndm-if-override-save"
          >
            {t('network:common.save')}
          </button>
        </>
      }
    >
      <div className="ndm-form">
        <p>
          <SafeText value={row.name} />
        </p>
        {row.entity_id === null && (
          <Notice tone="info">{t('network:override.notMonitoredYet')}</Notice>
        )}
        {monitorField}
        {criticalField}
        <p className="ndm-muted">
          {t('network:override.criticalAuto', {
            value: row.critical_auto ? t('network:override.on') : t('network:override.off'),
          })}
        </p>
        <label className="ndm-field">
          <span>{t('network:override.expectedSpeed')}</span>
          <input
            className="ndm-input"
            inputMode="decimal"
            value={expectedMbps}
            aria-invalid={!expectedValid}
            onChange={(event) => {
              setExpectedMbps(event.target.value);
            }}
            data-testid="ndm-if-override-speed"
          />
        </label>
        <Switch
          checked={extended}
          label={t('network:override.extended')}
          onChange={setExtended}
          data-testid="ndm-if-override-extended"
        />
        {save.isError && <ErrorState error={errorInfo(save.error)} compact />}
      </div>
    </AlertDialog>
  );
}

// ---------------------------------------------------------------------------------------------
// Hardware
// ---------------------------------------------------------------------------------------------

export function HardwareTab({ entityId }: { readonly entityId: string }) {
  const { t } = useTranslation(['common', 'network']);
  const query = useNetworkRead<NetworkHardware[]>(
    entityId,
    'hardware',
    {},
    (signal) => listNetworkHardware(entityId, signal),
    { refetchMs: false },
  );
  return (
    <Card title={t('network:hardware.title')} flush data-testid="ndm-hardware">
      <ReadState query={query} variant="table" data-testid="ndm-hardware">
        {() => {
          const nodes = hardwareTree(query.data?.data ?? []);
          return nodes.length === 0 ? (
            <EmptyState
              compact
              title={t('network:hardware.none')}
              description={t('network:hardware.noneHint')}
              data-testid="ndm-hardware-empty"
            />
          ) : (
            <ul className="ndm-tree" data-testid="ndm-hardware-tree">
              {nodes.map((node) => (
                <li
                  key={node.item.index}
                  style={{ paddingInlineStart: `${String(12 + node.depth * 20)}px` }}
                  data-testid="ndm-hardware-row"
                  data-depth={node.depth}
                >
                  <span className="ndm-tree__class">{t(hardwareClassKey(node.item.class))}</span>
                  <strong>
                    {node.item.name !== null ? (
                      <SafeText value={node.item.name} />
                    ) : node.item.descr !== null ? (
                      <SafeText value={node.item.descr} />
                    ) : (
                      `#${String(node.item.index)}`
                    )}
                  </strong>
                  {node.item.model !== null && (
                    <HardwareFact label={t('network:hardware.model')}>
                      <SafeText value={node.item.model} />
                    </HardwareFact>
                  )}
                  {node.item.serial !== null && (
                    <HardwareFact label={t('network:hardware.serial')}>
                      <SafeText value={node.item.serial} />
                    </HardwareFact>
                  )}
                  {node.item.hardware_rev !== null && (
                    <HardwareFact label={t('network:hardware.revision')}>
                      <SafeText value={node.item.hardware_rev} />
                    </HardwareFact>
                  )}
                  {node.item.firmware !== null && (
                    <HardwareFact label={t('network:hardware.firmware')}>
                      <SafeText value={node.item.firmware} />
                    </HardwareFact>
                  )}
                  {node.item.software !== null && (
                    <HardwareFact label={t('network:hardware.software')}>
                      <SafeText value={node.item.software} />
                    </HardwareFact>
                  )}
                  {node.item.fru === true && (
                    <span className="pill">{t('network:hardware.fru')}</span>
                  )}
                </li>
              ))}
            </ul>
          );
        }}
      </ReadState>
    </Card>
  );
}

const HARDWARE_CLASSES = [
  'chassis',
  'backplane',
  'container',
  'powerSupply',
  'fan',
  'sensor',
  'module',
  'port',
  'stack',
  'cpu',
  'other',
  'unknown',
] as const;

function hardwareClassKey(
  value: string,
): `network:hardware.class.${(typeof HARDWARE_CLASSES)[number]}` {
  const known = (HARDWARE_CLASSES as readonly string[]).includes(value)
    ? (value as (typeof HARDWARE_CLASSES)[number])
    : 'other';
  return `network:hardware.class.${known}`;
}

function HardwareFact({
  label,
  children,
}: {
  readonly label: string;
  readonly children: ReactNode;
}) {
  return (
    <span className="ndm-fact">
      <span className="ndm-fact__label">{label}</span>
      {children}
    </span>
  );
}

// ---------------------------------------------------------------------------------------------
// Neighbours
// ---------------------------------------------------------------------------------------------

export function NeighborsTab({ entityId }: { readonly entityId: string }) {
  const { t } = useTranslation(['common', 'network']);
  const { state } = useUrlState(NetworkDeviceQ);
  const now = useClock(60_000);
  const query = useNetworkRead<NetworkNeighbor[]>(entityId, 'neighbors', {}, (signal) =>
    listNetworkNeighbors(entityId, signal),
  );
  const columns: DataTableColumn<NetworkNeighbor>[] = [
    {
      id: 'local',
      header: t('network:neighbors.col.local'),
      value: (row) => row.local_interface ?? String(row.local_if_index),
      minWidth: 120,
      grow: 1,
      render: (row) =>
        row.local_interface === null ? (
          <span className="ndm-num">#{row.local_if_index}</span>
        ) : (
          <SafeText value={row.local_interface} />
        ),
    },
    {
      id: 'protocol',
      header: t('network:neighbors.col.protocol'),
      value: (row) => row.protocol,
      width: 72,
      render: (row) => <span className="ndm-mono">{row.protocol.toUpperCase()}</span>,
    },
    {
      id: 'remote',
      header: t('network:neighbors.col.remote'),
      value: (row) => row.remote_sys_name ?? row.remote_chassis_id,
      minWidth: 180,
      grow: 2,
      render: (row) =>
        row.matched_device !== null ? (
          <Link
            to={hrefWithState(devicePath(row.matched_device.entity_id), state)}
            data-testid="ndm-neighbor-device"
          >
            <SafeText value={row.matched_device.name} />
          </Link>
        ) : row.remote_sys_name !== null ? (
          <SafeText value={row.remote_sys_name} />
        ) : (
          <span className="ndm-muted">{t('network:neighbors.unknownSystem')}</span>
        ),
    },
    {
      id: 'port',
      header: t('network:neighbors.col.port'),
      value: (row) => row.remote_port_id,
      minWidth: 140,
      grow: 1,
      render: (row) => (
        <span className="ndm-cell-stack">
          <SafeText value={row.remote_port_id} />
          {row.remote_port_desc !== null && (
            <span className="ndm-muted">
              <SafeText value={row.remote_port_desc} />
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'chassis',
      header: t('network:neighbors.col.chassis'),
      value: (row) => row.remote_chassis_id,
      width: 160,
      defaultHidden: true,
      render: (row) => (
        <span className="ndm-mono">
          <SafeText value={row.remote_chassis_id} />
        </span>
      ),
    },
    {
      id: 'address',
      header: t('network:neighbors.col.address'),
      value: (row) => row.remote_mgmt_address,
      width: 136,
      render: (row) =>
        row.remote_mgmt_address === null ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <span className="ndm-mono">{row.remote_mgmt_address}</span>
        ),
    },
    {
      id: 'lastSeen',
      header: t('network:neighbors.col.lastSeen'),
      value: (row) => (row.last_seen === null ? null : Date.parse(row.last_seen)),
      width: 112,
      timeZone: false,
      render: (row) => <Ago iso={row.last_seen} now={now} />,
    },
  ];
  return (
    <Card title={t('network:neighbors.title')} flush data-testid="ndm-neighbors">
      <ReadState query={query} variant="table" data-testid="ndm-neighbors">
        {() => (
          <DataTable
            tableId="network-neighbors"
            caption={t('network:neighbors.title')}
            columns={columns}
            rows={query.data?.data ?? []}
            rowKey={(row) =>
              `${row.protocol}:${String(row.local_if_index)}:${row.remote_chassis_id}:${row.remote_port_id}`
            }
            rowAttributes={(row) => ({
              'data-matched': row.matched_device === null ? 'false' : 'true',
            })}
            empty={{
              title: t('network:neighbors.none'),
              description: t('network:neighbors.noneHint'),
            }}
          />
        )}
      </ReadState>
    </Card>
  );
}

// ---------------------------------------------------------------------------------------------
// Events
// ---------------------------------------------------------------------------------------------

export function EventsTab({
  entityId,
  iface,
}: {
  readonly entityId: string;
  readonly iface?: string;
}) {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const { state, set } = useUrlState(NetworkDeviceQ);
  const time = useTimeRange();
  const to = time.queryRange.to;
  const from = Math.max(time.queryRange.from, to - EVENTS_MAX_RANGE_MS);
  const clamped = from > time.queryRange.from;
  const query = useNetworkRead<NetworkEvent[]>(
    entityId,
    'events',
    { from: String(from), to: String(to), iface: iface ?? '' },
    (signal) =>
      listNetworkEvents(
        entityId,
        { from, to },
        { ...(iface === undefined ? {} : { iface }), limit: NETWORK_EVENTS_MAX },
        signal,
      ),
    { refetchMs: time.live ? NETWORK_REFRESH_MS : false },
  );
  const type = state.event;
  const rows = useMemo(
    () => (query.data?.data ?? []).filter((event) => type === undefined || event.type === type),
    [query.data, type],
  );
  const columns: DataTableColumn<NetworkEvent>[] = [
    {
      id: 'ts',
      header: t('network:events.col.time'),
      value: (row) => Date.parse(row.ts),
      kind: 'datetime',
      width: COLUMN_WIDTH.datetime,
    },
    {
      id: 'type',
      header: t('network:events.col.type'),
      value: (row) => row.type,
      width: 176,
      render: (row) => <EventTypeBadge type={row.type} />,
    },
    {
      id: 'change',
      header: t('network:events.col.change'),
      value: (row) => `${row.from ?? ''} ${row.to ?? ''} ${row.detail ?? ''}`,
      grow: 2,
      minWidth: 200,
      render: (row) => <EventChange event={row} />,
    },
    {
      id: 'interface',
      header: t('network:events.col.interface'),
      value: (row) => row.interface_entity_id,
      width: 120,
      render: (row) =>
        row.interface_entity_id === null ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <Link
            to={hrefWithState(interfacePath(row.interface_entity_id), state)}
            data-testid="ndm-event-interface"
          >
            {t('network:events.openInterface')}
          </Link>
        ),
    },
  ];
  return (
    <Card
      title={t('network:events.title')}
      description={t('network:events.range', {
        from: format.dateTime(from),
        to: format.dateTime(to),
      })}
      flush
      data-testid="ndm-events"
      toolbar={
        <span className="ndm-toolbar">
          <Select<string>
            ariaLabel={t('network:events.filter')}
            value={type ?? ''}
            options={[
              { value: '', label: t('network:events.allTypes') },
              ...EVENT_TYPES.map((value) => ({ value, label: t(EVENT_KEYS[value]) })),
            ]}
            width="md"
            onChange={(next) => {
              set({ event: next === '' ? undefined : next }, { replace: false });
            }}
            data-testid="ndm-events-type"
          />
        </span>
      }
    >
      {clamped && (
        <Notice tone="info" className="ndm-notice" data-testid="ndm-events-clamped">
          {t('network:events.clamped')}
        </Notice>
      )}
      <ReadState query={query} variant="table" data-testid="ndm-events">
        {() => (
          <>
            <DataTable
              tableId="network-events"
              caption={t('network:events.title')}
              columns={columns}
              rows={rows}
              rowKey={(row) =>
                `${row.ts}:${row.type}:${row.interface_entity_id ?? ''}:${row.to ?? ''}`
              }
              sort={{ id: 'ts', desc: true }}
              rowAttributes={(row) => ({ 'data-type': row.type })}
              empty={{
                title: t('network:events.none'),
                description: t('network:events.noneHint'),
              }}
            />
            {(query.data?.data.length ?? 0) >= NETWORK_EVENTS_MAX && (
              <Notice tone="warn" className="ndm-notice" data-testid="ndm-events-cap">
                {t('network:events.cap', { count: NETWORK_EVENTS_MAX })}
              </Notice>
            )}
          </>
        )}
      </ReadState>
    </Card>
  );
}

// ---------------------------------------------------------------------------------------------
// Metrics
// ---------------------------------------------------------------------------------------------

/** The metric the metrics tab opens on. */
export const DEFAULT_DEVICE_METRIC = 'snmp_device_response_ms';

export function MetricsTab({ detail }: { readonly detail: NetworkDeviceDetail }) {
  const { t } = useTranslation(['common', 'network', 'metrics']);
  const time = useTimeRange();
  const range = useMemo(
    () => ({ from: time.queryRange.from, to: time.queryRange.to }),
    [time.queryRange.from, time.queryRange.to],
  );
  const catalog = useCatalogNames('snmp_');
  const names = useMemo(
    () =>
      (catalog.data?.data ?? [])
        .map((entry) => ({ name: String(entry.name), kind: entry.kind }))
        .sort((a, b) => a.name.localeCompare(b.name)),
    [catalog.data],
  );
  const [picked, setPicked] = useState<string | null>(null);
  const metric =
    picked ??
    (names.some((n) => n.name === DEFAULT_DEVICE_METRIC)
      ? DEFAULT_DEVICE_METRIC
      : (names[0]?.name ?? null));
  const kind = names.find((n) => n.name === metric)?.kind;
  const name = String(detail.device.name);
  const namespace = detail.device.namespace;
  const body = useMemo(
    () =>
      metric === null
        ? null
        : metricRequest(range, [
            {
              id: 'm',
              name: metric,
              filters: deviceFilters({ name, namespace }),
              time_aggregation: kind === 'counter' ? 'sum' : 'avg',
              space_aggregation: 'avg',
              ...(metric.startsWith('snmp_if_') ? { group_by: ['interface'] } : {}),
            },
          ]),
    [metric, kind, range, name, namespace],
  );
  const results = useMetricQuery(body, time.live ? NETWORK_REFRESH_MS : undefined);
  return (
    <Card
      title={t('network:metrics.title')}
      description={t('network:metrics.hint')}
      data-testid="ndm-metrics"
    >
      <ReadState query={catalog} variant="block" data-testid="ndm-metrics-catalog">
        {() =>
          names.length === 0 || metric === null ? (
            <p className="ndm-muted" data-testid="ndm-metrics-none">
              {t('network:metrics.none')}
            </p>
          ) : (
            <>
              <div className="ndm-toolbar ndm-toolbar--start">
                <Select<string>
                  ariaLabel={t('network:metrics.pick')}
                  value={metric}
                  options={names.map((n) => ({ value: n.name, label: n.name, search: n.name }))}
                  searchable
                  width="lg"
                  onChange={setPicked}
                  data-testid="ndm-metrics-pick"
                />
              </div>
              <ReadState query={results} variant="chart">
                {() => (
                  <MetricResultsView
                    title={metric}
                    results={results.data?.data.results ?? []}
                    range={range}
                    source={null}
                    height={220}
                    legendTable
                    data-testid="ndm-metrics-chart"
                  />
                )}
              </ReadState>
            </>
          )
        }
      </ReadState>
    </Card>
  );
}

// ---------------------------------------------------------------------------------------------
// Settings (administrators)
// ---------------------------------------------------------------------------------------------

export function SettingsTab({ detail }: { readonly detail: NetworkDeviceDetail }) {
  const { t } = useTranslation(['common', 'network']);
  const deviceId = detail.device.device_id;
  const settings = useNetworkAdminRead<NetworkDeviceSettings>('device', deviceId, (signal) =>
    getAdminDevice(deviceId, signal),
  );
  const credentials = useNetworkAdminRead<NetworkCredential[]>('credentials', '', (signal) =>
    listNetworkCredentials(signal),
  );
  const dependencies = useNetworkAdminRead<NetworkDependencies>(
    'dependencies',
    deviceId,
    (signal) => getNetworkDependencies(deviceId, signal),
  );
  const editHref = `${ADMIN_NETWORK_PATH}?tab=devices&edit=${encodeURIComponent(deviceId)}`;
  return (
    <Card
      title={t('network:settings.title')}
      actions={
        <Link className="control-button" to={editHref} data-testid="ndm-settings-edit">
          {t('network:settings.edit')}
        </Link>
      }
      data-testid="ndm-settings"
    >
      <ReadState query={settings} variant="block" data-testid="ndm-settings">
        {() => {
          const s = settings.data?.data;
          if (s === undefined) return null;
          const credential = (credentials.data?.data ?? []).find((c) => c.id === s.credential_id);
          return (
            <div className="ndm-form">
              <div className="ndm-facts">
                <Field label={t('network:settings.enabled')}>
                  {s.enabled ? t('network:common.yes') : t('network:common.no')}
                </Field>
                <Field label={t('network:settings.namespace')}>
                  <span className="ndm-mono">{s.namespace}</span>
                </Field>
                <Field label={t('network:settings.credential')}>
                  <span data-testid="ndm-settings-credential">
                    {s.credential_id === null
                      ? t('network:settings.credentialAuto')
                      : (credential?.name ?? s.credential_id)}
                  </span>
                </Field>
                {s.credential_learnt !== null && (
                  <Field label={t('network:settings.credentialLearnt')}>
                    {(credentials.data?.data ?? []).find((c) => c.id === s.credential_learnt)
                      ?.name ?? s.credential_learnt}
                  </Field>
                )}
                <Field label={t('network:settings.profile')}>
                  {s.profile_pin === null ? (
                    t('network:settings.profileAuto')
                  ) : (
                    <span className="ndm-mono">{s.profile_pin}</span>
                  )}
                </Field>
                <Field label={t('network:settings.ping')}>
                  {t(`network:settings.pingMethod.${s.ping.method}`)}
                  {s.ping.method === 'tcp' && s.ping.tcp_ports.length > 0 && (
                    <span className="ndm-mono"> {s.ping.tcp_ports.join(', ')}</span>
                  )}
                </Field>
                <Field label={t('network:settings.source')}>
                  {t(`network:device.sourceOf.${s.source}`)}
                </Field>
              </div>
              <DeviceTeamsSettings settings={s} />
              <ItemSettingsTable items={s.items} />
              <InterfaceRulesSummary rules={s.interface_rules} />
              {Object.keys(s.tags).length > 0 && (
                <div className="ndm-facts" data-testid="ndm-settings-tags">
                  {Object.entries(s.tags).map(([key, value]) => (
                    <Field key={key} label={key}>
                      <SafeText value={value} />
                    </Field>
                  ))}
                </div>
              )}
              <div data-testid="ndm-settings-parents">
                <strong>{t('network:settings.parents')}</strong>{' '}
                {dependencies.data === undefined ? (
                  <span className="ndm-muted">{MISSING_DASH}</span>
                ) : dependencies.data.data.parents.length === 0 ? (
                  <span className="ndm-muted">{t('network:settings.noParents')}</span>
                ) : (
                  <span className="ndm-teams">
                    {dependencies.data.data.parents.map((parent) => (
                      <Link key={parent.entity_id} to={devicePath(parent.entity_id)}>
                        <SafeText value={parent.name} />
                      </Link>
                    ))}
                  </span>
                )}
              </div>
            </div>
          );
        }}
      </ReadState>
    </Card>
  );
}

/**
 * The device's teams (docs/24 §12.2 settings tab, §13 PD-5): members of these teams see the
 * device, its interfaces and its traps. Changed here or in the device form; saving sends the
 * address (unchanged) and the complete team list, audited as a device change.
 */
function DeviceTeamsSettings({ settings }: { readonly settings: NetworkDeviceSettings }) {
  const { t } = useTranslation(['common', 'network']);
  const client = useQueryClient();
  const current = useMemo(() => settings.teams.map((team) => team.id), [settings.teams]);
  const [chosen, setChosen] = useState<readonly string[] | null>(null);
  const value = chosen ?? current;
  const changed = chosen !== null && !sameTeamIds(chosen, current);
  const save = useMutation({
    mutationFn: () =>
      updateNetworkDevice(settings.device_id, { address: settings.address, teams: [...value] }),
    onSuccess: () => {
      setChosen(null);
      void client.invalidateQueries({ queryKey: networkKeys.all() });
    },
  });
  return (
    <div className="ndm-form" data-testid="ndm-settings-teams">
      <div className="ndm-facts">
        <Field label={t('network:settings.teams')}>
          {settings.teams.length === 0 ? (
            <span className="ndm-muted" data-testid="ndm-settings-teams-none">
              {t('network:settings.noTeams')}
            </span>
          ) : (
            <span className="ndm-teams" data-testid="ndm-settings-teams-current">
              {settings.teams.map((team) => (
                <SafeText key={team.id} value={team.name} />
              ))}
            </span>
          )}
        </Field>
      </div>
      <DeviceTeamsField
        value={value}
        disabled={save.isPending}
        onChange={(next) => {
          save.reset();
          setChosen(next);
        }}
      />
      <div className="admin-actions">
        <button
          type="button"
          className="control-button control-button--primary"
          disabled={!changed || save.isPending}
          onClick={() => {
            save.mutate();
          }}
          data-testid="ndm-settings-teams-save"
        >
          {save.isPending ? t('network:common.saving') : t('network:settings.saveTeams')}
        </button>
      </div>
      {save.isSuccess && !changed ? (
        <Notice tone="success" live="polite" data-testid="ndm-settings-teams-saved">
          {t('network:settings.teamsSaved')}
        </Notice>
      ) : null}
      {save.isError ? (
        <ErrorState compact error={errorInfo(save.error)} data-testid="ndm-settings-teams-error" />
      ) : null}
    </div>
  );
}

function Field({ label, children }: { readonly label: string; readonly children: ReactNode }) {
  return (
    <span className="ndm-fact">
      <span className="ndm-fact__label">{label}</span>
      <span>{children}</span>
    </span>
  );
}

function ItemSettingsTable({ items }: { readonly items: NetworkDeviceSettings['items'] }) {
  const { t } = useTranslation(['common', 'network']);
  const itemName = useItemName();
  const entries = Object.entries(items).sort(([a], [b]) => a.localeCompare(b));
  if (entries.length === 0) {
    return null;
  }
  return (
    <table className="ndm-simple-table" data-testid="ndm-settings-items">
      <caption className="visually-hidden">{t('network:settings.items')}</caption>
      <thead>
        <tr>
          <th scope="col">{t('network:collection.col.item')}</th>
          <th scope="col">{t('network:settings.enabled')}</th>
          <th scope="col">{t('network:collection.col.interval')}</th>
        </tr>
      </thead>
      <tbody>
        {entries.map(([item, setting]) => (
          <tr key={item}>
            <td>{itemName(item)}</td>
            <td>{setting.enabled ? t('network:common.yes') : t('network:common.no')}</td>
            <td className="ndm-num">
              {setting.interval_seconds === null
                ? t('network:settings.intervalDefault')
                : t('network:settings.seconds', { count: setting.interval_seconds })}
            </td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}

function InterfaceRulesSummary({
  rules,
}: {
  readonly rules: NetworkDeviceSettings['interface_rules'];
}) {
  const { t } = useTranslation(['common', 'network']);
  const parts: [string, string][] = [];
  if (rules.include_name !== null) parts.push([t('network:rules.includeName'), rules.include_name]);
  if (rules.exclude_name !== null) parts.push([t('network:rules.excludeName'), rules.exclude_name]);
  if (rules.include_alias !== null)
    parts.push([t('network:rules.includeAlias'), rules.include_alias]);
  if (rules.exclude_alias !== null)
    parts.push([t('network:rules.excludeAlias'), rules.exclude_alias]);
  if (rules.include_types.length > 0)
    parts.push([t('network:rules.includeTypes'), rules.include_types.join(', ')]);
  if (rules.exclude_types.length > 0)
    parts.push([t('network:rules.excludeTypes'), rules.exclude_types.join(', ')]);
  return (
    <div className="ndm-facts" data-testid="ndm-settings-rules">
      <Field label={t('network:rules.title')}>
        {parts.length === 0 ? t('network:rules.default') : null}
      </Field>
      {parts.map(([label, value]) => (
        <Field key={label} label={label}>
          <span className="ndm-mono">{value}</span>
        </Field>
      ))}
      <Field label={t('network:rules.extended')}>
        {rules.extended ? t('network:common.yes') : t('network:common.no')}
      </Field>
    </div>
  );
}

// ---------------------------------------------------------------------------------------------
// Collection state
// ---------------------------------------------------------------------------------------------

export function CollectionTab({
  query,
}: {
  readonly query: {
    readonly data?: { readonly data: NetworkMonitoring } | undefined;
    readonly isPending: boolean;
    readonly isError: boolean;
    readonly error: unknown;
    readonly refetch: () => unknown;
  };
}) {
  const { t } = useTranslation(['common', 'network']);
  const now = useClock(10_000);
  const itemName = useItemName();
  const reasonOf = useReason();
  const format = useFormat();
  const columns: DataTableColumn<NetworkItemHealth>[] = [
    {
      id: 'item',
      header: t('network:collection.col.item'),
      value: (row) => itemName(row.item),
      minWidth: 160,
      grow: 1,
      render: (row) => (
        <span className="ndm-cell-stack">
          <span>{itemName(row.item)}</span>
          {!row.enabled && <span className="ndm-muted">{t('network:collection.off')}</span>}
        </span>
      ),
    },
    {
      id: 'status',
      header: t('network:collection.col.status'),
      value: (row) => row.status,
      width: COLUMN_WIDTH.status,
      render: (row) =>
        row.enabled ? (
          <ItemStatusBadge status={row.status} data-testid="ndm-collection-status" />
        ) : (
          <span className="ndm-muted">{t('network:collection.off')}</span>
        ),
    },
    {
      id: 'reason',
      header: t('network:collection.col.reason'),
      value: (row) => row.reason,
      grow: 3,
      minWidth: 240,
      render: (row) => {
        const reason = reasonOf(row.reason, row.hint);
        return reason.text === null ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <span
            className="ndm-reason"
            data-testid="ndm-collection-reason"
            data-reason={row.reason ?? ''}
          >
            <span>{reason.text}</span>
            {reason.hint !== null && <span className="ndm-reason__hint">{reason.hint}</span>}
            {row.budget_exceeded_in_a_row > 0 && (
              <span className="ndm-reason__hint">
                {t('network:collection.budgetInARow', { count: row.budget_exceeded_in_a_row })}
              </span>
            )}
          </span>
        );
      },
    },
    {
      id: 'lastRun',
      header: t('network:collection.col.lastRun'),
      value: (row) => (row.last_run_at === null ? null : Date.parse(row.last_run_at)),
      width: 112,
      timeZone: false,
      render: (row) => <Ago iso={row.last_run_at} now={now} />,
    },
    {
      id: 'lastSuccess',
      header: t('network:collection.col.lastSuccess'),
      value: (row) => (row.last_success_at === null ? null : Date.parse(row.last_success_at)),
      width: 112,
      timeZone: false,
      render: (row) => <Ago iso={row.last_success_at} now={now} />,
    },
    {
      id: 'duration',
      header: t('network:collection.col.duration'),
      value: (row) => row.duration_ms,
      width: COLUMN_WIDTH.number,
      align: 'end',
      render: (row) => <span className="ndm-num">{format.duration(row.duration_ms)}</span>,
    },
    {
      id: 'interval',
      header: t('network:collection.col.interval'),
      value: (row) => row.interval_seconds,
      width: COLUMN_WIDTH.number,
      align: 'end',
      render: (row) => (
        <span className="ndm-num">{format.duration(row.interval_seconds * 1000)}</span>
      ),
    },
    {
      id: 'requests',
      header: t('network:collection.col.requests'),
      value: (row) => row.requests,
      kind: 'count',
      width: COLUMN_WIDTH.number,
      align: 'end',
    },
    {
      id: 'varbinds',
      header: t('network:collection.col.varbinds'),
      value: (row) => row.varbinds,
      kind: 'count',
      width: COLUMN_WIDTH.number,
      align: 'end',
    },
    {
      id: 'batch',
      header: t('network:collection.col.batch'),
      value: (row) => row.get_batch,
      width: 96,
      align: 'end',
      defaultHidden: true,
      render: (row) => (
        <span className="ndm-num">
          {row.get_batch} / {row.max_repetitions}
        </span>
      ),
    },
    {
      id: 'facts',
      header: t('network:collection.col.facts'),
      value: (row) => Object.keys(row.facts).length,
      minWidth: 160,
      grow: 1,
      defaultHidden: true,
      render: (row) => (
        <span className="ndm-cell-stack">
          {Object.entries(row.facts).map(([key, value]) => (
            <span key={key}>
              <span className="ndm-muted">{key} </span>
              <SafeText value={value} />
            </span>
          ))}
        </span>
      ),
    },
  ];
  return (
    <ReadState query={query} variant="table" data-testid="ndm-collection">
      {() => {
        const data = query.data?.data;
        if (data === undefined) return null;
        return (
          <Card
            title={t('network:collection.title')}
            description={t('network:collection.hint')}
            actions={<ItemStatusBadge status={data.overall} data-testid="ndm-collection-overall" />}
            flush
            data-testid="ndm-collection"
          >
            {!data.runner_enabled && (
              <Notice tone="warn" className="ndm-notice" data-testid="ndm-collection-runner-off">
                {t('network:collection.runnerOff')}
              </Notice>
            )}
            <DataTable
              tableId="network-collection"
              caption={t('network:collection.title')}
              columns={columns}
              rows={data.items}
              rowKey={(row) => row.item}
              rowAttributes={(row) => ({ 'data-item': row.item, 'data-status': row.status })}
              empty={{ title: t('network:collection.none') }}
            />
          </Card>
        );
      }}
    </ReadState>
  );
}
