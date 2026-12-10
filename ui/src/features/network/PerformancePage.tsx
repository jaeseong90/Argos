// SPDX-License-Identifier: Apache-2.0
//
// Network performance `/network/performance` (docs/26 §3.1.7, ADR-0011 C-327): who stood out in a
// period and what fills up. Rankings: interfaces by highest and average utilisation, errors,
// discards and traffic; devices by CPU, memory, temperature and response time, the lowest
// availability and the most traps (Top 10 each, from the metric rollups with the metric query's
// source selection; the period is the global time range, at most 31 days). Capacity: for every
// monitored interface a straight line through the daily p95 utilisation of the last 30 days gives
// the days it reaches 80 % and 90 %; below 14 days of data or with a flat or falling line there is
// no forecast. Forecasts come first by date, with the fit's R².
import { keepPreviousData, useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { errorInfo } from '../../api/errors';
import {
  FLEET_TOP_RANGE_MAX_MS,
  getNetworkCapacity,
  getNetworkTop,
  networkFleetKeys,
  TOP_METRICS,
  type NetworkCapacityRow,
  type NetworkTop,
  type TopMetric,
} from '../../api/networkFleet';
import { Card } from '../../components/Card';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeText } from '../../components/SafeText';
import { Segmented } from '../../components/Segmented';
import { useFormat } from '../../i18n/format';
import { NETWORK_PERFORMANCE_TABS, NetworkPerformanceQ } from '../../state/networkUrlState';
import { useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { formatBitRate, formatPercent } from '../../utils/format';
import { MISSING_DASH } from '../../utils/missing';

import { useNetworkTeams } from './fleetParts';
import { devicePath, interfacePath } from './paths';

import '../../components/controls.css';
import './network.css';

/** A ranked value in its unit. */
export function topValueText(
  value: number | null | undefined,
  unit: string,
  locale: string,
): string {
  if (value === null || value === undefined) return MISSING_DASH;
  switch (unit) {
    case 'percent':
      return formatPercent(value / 100, locale, 2);
    case 'ratio':
      return formatPercent(value, locale, 3);
    case 'bits_per_second':
      return formatBitRate(value, locale);
    case 'celsius':
      return `${new Intl.NumberFormat(locale, { maximumFractionDigits: 1 }).format(value)} °C`;
    case 'ms':
      return `${new Intl.NumberFormat(locale, { maximumFractionDigits: 1 }).format(value)} ms`;
    default:
      return new Intl.NumberFormat(locale, { maximumFractionDigits: 0 }).format(value);
  }
}

export function NetworkPerformancePage() {
  const { t } = useTranslation(['common', 'network']);
  const { state, set } = useUrlState(NetworkPerformanceQ);
  return (
    <section
      className="ndm netarea"
      aria-labelledby="netarea-perf-title"
      data-testid="netarea-performance"
    >
      <PageHeader
        title={t('network:area.performance.title')}
        titleId="netarea-perf-title"
        description={t('network:area.performance.description')}
        actions={
          <Segmented
            ariaLabel={t('network:area.performance.part')}
            value={state.tab}
            options={NETWORK_PERFORMANCE_TABS.map((value) => ({
              value,
              label: t(`network:area.performance.tabs.${value}`),
              'data-testid': `netarea-perf-tab-${value}`,
            }))}
            onChange={(next) => {
              set({ tab: next }, { replace: false });
            }}
          />
        }
      />
      {state.tab === 'capacity' ? <Capacity /> : <Rankings />}
    </section>
  );
}

function Rankings() {
  const { t } = useTranslation(['common', 'network']);
  const time = useTimeRange();
  const to = time.queryRange.to;
  const from = Math.max(time.queryRange.from, to - FLEET_TOP_RANGE_MAX_MS);
  return (
    <>
      {from > time.queryRange.from && (
        <Notice tone="info" data-testid="netarea-perf-clamped">
          {t('network:area.performance.clamped')}
        </Notice>
      )}
      <div className="netarea-grid" data-testid="netarea-perf-top">
        {TOP_METRICS.map((metric) => (
          <TopCard key={metric} metric={metric} from={from} to={to} />
        ))}
      </div>
    </>
  );
}

function TopCard({
  metric,
  from,
  to,
}: {
  readonly metric: TopMetric;
  readonly from: number;
  readonly to: number;
}) {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const teams = useNetworkTeams();
  const query = useQuery({
    queryKey: networkFleetKeys.top({
      metric,
      from: String(from),
      to: String(to),
      team: teams.names.join(',') || null,
    }),
    queryFn: ({ signal }) => getNetworkTop(metric, { from, to }, { teams: teams.names }, signal),
    enabled: teams.ready,
    placeholderData: keepPreviousData,
    retry: false,
  });
  const data: NetworkTop | undefined = query.data?.data;
  const columns: DataTableColumn<NetworkTop['rows'][number]>[] = [
    { id: 'rank', header: '#', value: (row) => row.rank, kind: 'count', width: 48, align: 'end' },
    {
      id: 'what',
      header: metric.startsWith('if_')
        ? t('network:area.col.interface')
        : t('network:area.col.device'),
      value: (row) => row.device.name,
      grow: 1,
      minWidth: 160,
      render: (row) => (
        <span className="ndm-name-cell">
          <Link to={devicePath(row.device.entity_id)}>
            <SafeText value={row.device.name} />
          </Link>
          {row.interface !== null && (
            <>
              {row.interface_entity_id === null ? (
                <SafeText value={row.interface} />
              ) : (
                <Link to={interfacePath(row.interface_entity_id)}>
                  <SafeText value={row.interface} />
                </Link>
              )}
            </>
          )}
        </span>
      ),
    },
    {
      id: 'value',
      header: t('network:area.col.value'),
      value: (row) => row.value ?? null,
      width: 112,
      align: 'end',
      render: (row) => (
        <span className="ndm-num" data-testid="netarea-top-value">
          {topValueText(row.value, data?.unit ?? '', format.locale)}
        </span>
      ),
    },
  ];
  return (
    <Card
      title={t(`network:area.performance.metric.${metric}`)}
      flush={data !== undefined && data.rows.length > 0}
      data-testid={`netarea-top-${metric}`}
    >
      {data === undefined ? (
        query.isError ? (
          <ErrorState
            error={errorInfo(query.error)}
            compact
            onRetry={() => {
              void query.refetch();
            }}
          />
        ) : (
          <LoadingState variant="table" rows={3} />
        )
      ) : (
        <DataTable
          tableId={`network-top-${metric}`}
          caption={t(`network:area.performance.metric.${metric}`)}
          columns={columns}
          rows={data.rows}
          rowKey={(row) => `${row.device.entity_id}:${row.interface_entity_id ?? ''}`}
          rowAttributes={(row) => ({ 'data-rank': String(row.rank) })}
          empty={{ title: t('network:area.performance.noData') }}
          density="compact"
        />
      )}
    </Card>
  );
}

/** A small line of the daily p95 values (trusted numbers only). */
function DailyLine({ values }: { readonly values: readonly (number | null)[] }) {
  const width = 120;
  const height = 24;
  const points: string[] = [];
  values.forEach((v, i) => {
    if (v === null) return;
    const x = values.length <= 1 ? 0 : (i / (values.length - 1)) * width;
    const y = height - (Math.min(100, Math.max(0, v)) / 100) * height;
    points.push(`${x.toFixed(1)},${y.toFixed(1)}`);
  });
  return (
    <svg width={width} height={height} aria-hidden="true" className="netarea-daily">
      <line
        x1={0}
        x2={width}
        y1={height * 0.2}
        y2={height * 0.2}
        className="netarea-daily__limit"
      />
      {points.length > 0 && <polyline points={points.join(' ')} className="netarea-daily__line" />}
    </svg>
  );
}

function Capacity() {
  const { t } = useTranslation(['common', 'network']);
  const format = useFormat();
  const teams = useNetworkTeams();
  const query = useQuery({
    queryKey: networkFleetKeys.capacity(teams.names),
    queryFn: ({ signal }) => getNetworkCapacity(teams.names, signal),
    enabled: teams.ready,
    placeholderData: keepPreviousData,
    retry: false,
  });
  const data = query.data?.data;
  const pct = (v: number | null | undefined) =>
    v === null || v === undefined ? MISSING_DASH : formatPercent(v / 100, format.locale, 1);
  const day = (iso: string | null | undefined) =>
    iso === null || iso === undefined ? MISSING_DASH : iso;
  const columns: DataTableColumn<NetworkCapacityRow>[] = [
    {
      id: 'interface',
      header: t('network:area.col.interface'),
      value: (row) => row.interface,
      grow: 1,
      minWidth: 200,
      render: (row) => (
        <span className="ndm-name-cell">
          <Link to={devicePath(row.device.entity_id)}>
            <SafeText value={row.device.name} />
          </Link>
          <Link to={interfacePath(row.interface_entity_id)}>
            <SafeText value={row.interface} />
          </Link>
          {row.if_alias !== null && (
            <span className="ndm-muted">
              <SafeText value={row.if_alias} />
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'daily',
      header: t('network:area.capacity.daily'),
      value: (row) => row.days,
      width: 136,
      render: (row) => <DailyLine values={row.daily.map((v) => v ?? null)} />,
    },
    {
      id: 'p95',
      header: t('network:area.capacity.lastP95'),
      value: (row) => row.last_p95 ?? null,
      width: 96,
      align: 'end',
      render: (row) => <span className="ndm-num">{pct(row.last_p95)}</span>,
    },
    {
      id: 'slope',
      header: t('network:area.capacity.slope'),
      value: (row) => row.slope ?? null,
      width: 112,
      align: 'end',
      render: (row) => (
        <span className="ndm-num">
          {row.slope === null
            ? MISSING_DASH
            : t('network:area.capacity.perDay', {
                value: new Intl.NumberFormat(format.locale, {
                  maximumFractionDigits: 2,
                  signDisplay: 'always',
                }).format(row.slope),
              })}
        </span>
      ),
    },
    {
      id: 'r2',
      header: t('network:area.capacity.r2'),
      value: (row) => row.r_squared ?? null,
      width: 72,
      align: 'end',
      render: (row) => (
        <span className="ndm-num">
          {row.r_squared === null
            ? MISSING_DASH
            : new Intl.NumberFormat(format.locale, { maximumFractionDigits: 2 }).format(
                row.r_squared,
              )}
        </span>
      ),
    },
    {
      id: 'date80',
      header: t('network:area.capacity.date80'),
      value: (row) => row.date_80 ?? null,
      width: 120,
      render: (row) => (
        <span className="ndm-num" data-testid="netarea-cap-date80">
          {day(row.date_80)}
        </span>
      ),
    },
    {
      id: 'date90',
      header: t('network:area.capacity.date90'),
      value: (row) => row.date_90 ?? null,
      width: 120,
      render: (row) => <span className="ndm-num">{day(row.date_90)}</span>,
    },
    {
      id: 'status',
      header: t('network:area.capacity.status'),
      value: (row) => row.status,
      width: 160,
      render: (row) => (
        <span data-status={row.status}>{t(`network:area.capacity.statuses.${row.status}`)}</span>
      ),
    },
  ];
  return (
    <Card
      title={t('network:area.capacity.title')}
      description={
        data === undefined
          ? t('network:area.capacity.hint')
          : t('network:area.capacity.summary', {
              interfaces: data.interfaces,
              forecasts: data.with_forecast,
            })
      }
      flush={data !== undefined && data.rows.length > 0}
      data-testid="netarea-capacity"
    >
      {data === undefined ? (
        query.isError ? (
          <ErrorState
            error={errorInfo(query.error)}
            onRetry={() => {
              void query.refetch();
            }}
          />
        ) : (
          <LoadingState variant="table" rows={6} />
        )
      ) : (
        <DataTable
          tableId="network-capacity"
          caption={t('network:area.capacity.title')}
          columns={columns}
          rows={data.rows}
          rowKey={(row) => row.interface_entity_id}
          rowAttributes={(row) => ({ 'data-status': row.status })}
          empty={{
            title: t('network:area.capacity.none'),
            description: t('network:area.capacity.noneHint'),
          }}
        />
      )}
    </Card>
  );
}
