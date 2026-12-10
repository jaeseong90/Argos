// SPDX-License-Identifier: Apache-2.0
//
// The interfaces of every device `/network/interfaces` (docs/26 §3.1.3, ADR-0011 C-327): every
// monitored interface of the visible devices in one table, with the device pages' last computed
// rates (the same source), the state changes of 24 hours and the last change. Quick filters (down,
// critical only, high utilisation, errors, speed degraded, flapping) apply together; the default
// order is problem first (down, utilisation 90 %, errors 5 %, utilisation 80 %, errors 0.1 %,
// normal). At most 2,000 rows: beyond that the page asks to narrow the filter. Search, filters and
// sort live in the URL; the top bar's team filter narrows the devices. Refreshes every 15 seconds.
import { keepPreviousData, useQuery } from '@tanstack/react-query';
import { useEffect, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { errorInfo } from '../../api/errors';
import { NETWORK_REFRESH_MS } from '../../api/network';
import {
  listFleetInterfaces,
  networkFleetKeys,
  type NetworkFleetInterface,
} from '../../api/networkFleet';
import { untrusted } from '../../api/untrusted';
import { Card } from '../../components/Card';
import { COLUMN_WIDTH, DataTable, type DataTableColumn } from '../../components/DataTable';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { useFormat } from '../../i18n/format';
import {
  INTERFACE_QUICK_FILTERS,
  NetworkInterfacesQ,
  type InterfaceQuickFilter,
} from '../../state/networkUrlState';
import { useClock } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { formatBitRate, formatPercent } from '../../utils/format';
import { MISSING_DASH } from '../../utils/missing';

import { useNetworkTeams } from './fleetParts';
import { NETWORK_SEARCH_DEBOUNCE_MS } from './NetworkListPage';
import { Ago, InterfaceStateBadge } from './parts';
import { devicePath, interfacePath } from './paths';

import '../../components/controls.css';
import './network.css';

/** The column sorts the server offers (`problem` is the default order). */
const SORTS: Readonly<Record<string, string>> = {
  status: 'problem',
  device: 'device',
  name: 'name',
  utilization: 'utilization',
  traffic: 'traffic',
  errors: 'errors',
  changes: 'changes',
};

/** Flaps in 24 hours from which an interface is flapping (the alert template's count). */
export const FLAPPING_CHANGES = 4;

/** The quick filters of a URL value (`down,critical`). */
export function quickFiltersOf(value: string | undefined): InterfaceQuickFilter[] {
  if (value === undefined) return [];
  const all: readonly string[] = INTERFACE_QUICK_FILTERS;
  return value
    .split(',')
    .filter((v): v is InterfaceQuickFilter => all.includes(v))
    .filter((v, i, list) => list.indexOf(v) === i);
}

export function NetworkInterfacesPage() {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const navigate = useNavigate();
  const { state, set } = useUrlState(NetworkInterfacesQ);
  const teams = useNetworkTeams();
  const now = useClock(10_000);
  const q = state.q === undefined ? null : String(state.q);
  const quick = quickFiltersOf(state.filter);
  const sortKey = state.sort?.split(':')[0];
  const sortColumn = Object.entries(SORTS).find(([, key]) => key === sortKey)?.[0] ?? 'status';
  const serverSort = SORTS[sortColumn] ?? 'problem';
  const [typed, setTyped] = useState(q ?? '');
  useEffect(() => {
    const next = typed.trim();
    if (next === (q ?? '')) return undefined;
    const timer = window.setTimeout(() => {
      set({ q: next === '' ? undefined : untrusted(next) }, { replace: true });
    }, NETWORK_SEARCH_DEBOUNCE_MS);
    return () => {
      window.clearTimeout(timer);
    };
  }, [typed, q, set]);
  const params = {
    q: q ?? null,
    device: state.device ?? null,
    filter: quick.join(',') || null,
    team: teams.names.join(',') || null,
    sort: serverSort,
  };
  const list = useQuery({
    queryKey: networkFleetKeys.interfaces(params),
    queryFn: ({ signal }) =>
      listFleetInterfaces(
        {
          ...(q === null ? {} : { q }),
          ...(state.device === undefined ? {} : { device: state.device }),
          filters: quick,
          teams: teams.names,
          sort: serverSort,
        },
        signal,
      ),
    enabled: teams.ready,
    placeholderData: keepPreviousData,
    refetchInterval: NETWORK_REFRESH_MS,
    retry: false,
  });
  const rows = list.data?.data ?? [];
  const toggle = (filter: InterfaceQuickFilter) => {
    const next = quick.includes(filter) ? quick.filter((f) => f !== filter) : [...quick, filter];
    set({ filter: next.length === 0 ? undefined : next.join(',') }, { replace: false });
  };
  const pct = (v: number | null | undefined, digits: number, warn: number, crit: number) =>
    v === null || v === undefined ? (
      <span className="ndm-muted">{MISSING_DASH}</span>
    ) : (
      <span
        className={`ndm-num${v >= crit ? ' ndm-num--critical' : v >= warn ? ' ndm-num--warn' : ''}`}
      >
        {formatPercent(v / 100, format.locale, digits)}
      </span>
    );
  const columns: DataTableColumn<NetworkFleetInterface>[] = [
    {
      id: 'status',
      header: t('network:interfaces.col.status'),
      value: (row) => row.rank,
      sortable: true,
      width: 136,
      render: (row) => <InterfaceStateBadge status={row.status} data-testid="netarea-if-status" />,
    },
    {
      id: 'device',
      header: t('network:area.col.device'),
      value: (row) => row.device.name,
      sortable: true,
      grow: 1,
      minWidth: 140,
      render: (row) => (
        <Link to={devicePath(row.device.entity_id)} data-testid="netarea-if-device">
          <SafeText value={row.device.name} />
        </Link>
      ),
    },
    {
      id: 'name',
      header: t('network:interfaces.col.name'),
      value: (row) => row.name,
      sortable: true,
      grow: 1,
      minWidth: 160,
      render: (row) => (
        <span className="ndm-name-cell">
          {row.entity_id === null ? (
            <SafeText value={row.name} />
          ) : (
            <Link to={interfacePath(row.entity_id)} data-testid="netarea-if-link">
              <SafeText value={row.name} />
            </Link>
          )}
          {row.critical && (
            <span className="pill pill--warn" data-testid="netarea-if-critical">
              {t('network:interfaces.critical')}
            </span>
          )}
          {row.if_alias !== null && row.if_alias !== '' && (
            <span className="ndm-muted">
              <SafeText value={row.if_alias} />
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'speed',
      header: t('network:area.col.speed'),
      value: (row) => row.speed_bps ?? null,
      width: 120,
      align: 'end',
      render: (row) => (
        <span className="ndm-num" data-degraded={row.speed_degraded ? 'true' : 'false'}>
          {row.speed_bps === null ? MISSING_DASH : formatBitRate(row.speed_bps, format.locale)}
          {row.speed_degraded && (
            <span className="pill pill--warn" data-testid="netarea-if-speed-degraded">
              {t('network:area.speedDegraded')}
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'utilization',
      header: t('network:area.col.utilization'),
      value: (row) => Math.max(row.in_utilization ?? -1, row.out_utilization ?? -1),
      sortable: true,
      width: 136,
      align: 'end',
      render: (row) => (
        <span>
          {pct(row.in_utilization, 1, 80, 90)} / {pct(row.out_utilization, 1, 80, 90)}
        </span>
      ),
    },
    {
      id: 'traffic',
      header: t('network:area.col.traffic'),
      value: (row) => Math.max(row.in_bps ?? -1, row.out_bps ?? -1),
      sortable: true,
      width: 168,
      align: 'end',
      render: (row) => (
        <span className="ndm-num">
          {row.in_bps === null ? MISSING_DASH : formatBitRate(row.in_bps, format.locale)}
          {' / '}
          {row.out_bps === null ? MISSING_DASH : formatBitRate(row.out_bps, format.locale)}
        </span>
      ),
    },
    {
      id: 'errors',
      header: t('network:area.col.errors'),
      value: (row) => Math.max(row.error_percent ?? -1, row.discard_percent ?? -1),
      sortable: true,
      width: 136,
      align: 'end',
      render: (row) => (
        <span>
          {pct(row.error_percent, 2, 0.1, 5)} / {pct(row.discard_percent, 2, 0.1, 5)}
        </span>
      ),
    },
    {
      id: 'changes',
      header: t('network:area.col.changes'),
      value: (row) => row.changes_24h ?? null,
      sortable: true,
      kind: 'count',
      width: COLUMN_WIDTH.number,
      align: 'end',
      render: (row) =>
        row.changes_24h === null ? (
          <span className="ndm-muted">{MISSING_DASH}</span>
        ) : (
          <span
            className={`ndm-num${row.changes_24h >= FLAPPING_CHANGES ? ' ndm-num--warn' : ''}`}
            data-testid="netarea-if-changes"
          >
            {format.number(row.changes_24h)}
          </span>
        ),
    },
    {
      id: 'lastChange',
      header: t('network:area.col.lastChange'),
      value: (row) => (row.last_change === null ? null : Date.parse(row.last_change)),
      width: 112,
      timeZone: false,
      render: (row) => <Ago iso={row.last_change ?? null} now={now} />,
    },
  ];
  const filterButtons: ReactNode = (
    <span
      className="ndm-toolbar ndm-toolbar--start"
      role="group"
      aria-label={t('network:area.quick')}
    >
      <input
        className="ndm-input ndm-search"
        type="search"
        maxLength={128}
        value={typed}
        placeholder={t('network:area.interfaces.searchPlaceholder')}
        aria-label={t('network:area.interfaces.search')}
        onChange={(event) => {
          setTyped(event.target.value);
        }}
        data-testid="netarea-if-search"
      />
      {INTERFACE_QUICK_FILTERS.map((f) => (
        <button
          key={f}
          type="button"
          className="control-button control-button--dense"
          aria-pressed={quick.includes(f)}
          onClick={() => {
            toggle(f);
          }}
          data-testid={`netarea-if-filter-${f}`}
        >
          {t(`network:area.interfaces.filter.${f}`)}
        </button>
      ))}
      {state.device !== undefined && (
        <button
          type="button"
          className="control-button control-button--dense"
          onClick={() => {
            set({ device: undefined }, { replace: false });
          }}
          data-testid="netarea-if-device-clear"
        >
          {t('network:traps.oneDevice')} ×
        </button>
      )}
    </span>
  );
  const meta = list.data?.meta;
  return (
    <section
      className="ndm netarea"
      aria-labelledby="netarea-if-title"
      data-testid="netarea-interfaces"
      data-state={list.data === undefined ? (list.isError ? 'error' : 'loading') : 'ready'}
      aria-busy={list.isFetching}
    >
      <PageHeader
        title={t('network:area.interfaces.title')}
        titleId="netarea-if-title"
        description={t('network:area.interfaces.description')}
      />
      <Card
        title={t('network:area.interfaces.caption')}
        toolbar={filterButtons}
        flush={list.data !== undefined && rows.length > 0}
        data-testid="netarea-if-card"
      >
        {list.data === undefined ? (
          list.isError ? (
            <ErrorState
              error={errorInfo(list.error)}
              onRetry={() => {
                void list.refetch();
              }}
            />
          ) : (
            <LoadingState variant="table" rows={8} />
          )
        ) : (
          <>
            {meta?.truncated === true && (
              <Notice tone="warn" className="ndm-notice" data-testid="netarea-if-truncated">
                {t('network:area.interfaces.truncated', {
                  shown: meta.shown ?? rows.length,
                  total: meta.total ?? rows.length,
                })}
              </Notice>
            )}
            <DataTable
              tableId="network-fleet-interfaces"
              caption={t('network:area.interfaces.caption')}
              columns={columns}
              rows={rows}
              rowKey={(row) => row.entity_id ?? `${row.device.entity_id}:${String(row.if_index)}`}
              sort={{ id: sortColumn, desc: sortColumn !== 'device' && sortColumn !== 'name' }}
              onSortChange={(next) => {
                const key = next === null ? 'problem' : (SORTS[next.id] ?? 'problem');
                const dir = key === 'device' || key === 'name' ? 'asc' : 'desc';
                set({ sort: key === 'problem' ? undefined : `${key}:${dir}` }, { replace: false });
              }}
              onRowOpen={(row) => {
                if (row.entity_id !== null) {
                  void navigate(interfacePath(row.entity_id));
                }
              }}
              rowAttributes={(row) => ({
                'data-entity-id': row.entity_id ?? '',
                'data-status': row.status,
                'data-rank': String(row.rank),
              })}
              empty={
                quick.length > 0 || q !== null || state.device !== undefined
                  ? {
                      title: t('network:area.interfaces.noMatch'),
                      onClearFilters: () => {
                        setTyped('');
                        set(
                          { q: undefined, filter: undefined, device: undefined },
                          { replace: false },
                        );
                      },
                    }
                  : {
                      title: t('network:area.interfaces.none'),
                      description: t('network:area.interfaces.noneHint'),
                    }
              }
            />
          </>
        )}
      </Card>
    </section>
  );
}
