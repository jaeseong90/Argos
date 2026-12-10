// SPDX-License-Identifier: Apache-2.0
//
// Overview tab of a monitored database (docs/21 §8 (2) "개요", ADR-0011 C-306): the key figures of
// the range (average and peak load, blocked sessions now, longest running query, longest blocking,
// longest idle transaction) and four charts on the global time range: load stacked by wait group
// (pick a step to open its activity snapshot), connections against the limit, throughput and
// average latency. Figures come from the derived metrics (`db_*`, metrics API); the charts from the
// database overview read. Each part fails on its own: a missing read leaves the rest.
// Since docs/26 §2.2 (ADR-0011 C-326) also the alert intervals of the database over the load
// chart, the same time of yesterday or last week drawn over the charts (dashed), the changes of
// the last 24 hours (each opens the events tab on its type) and the replication role and lag.
import type { TFunction } from 'i18next';
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';

import {
  getDbmOverview,
  useDbmRead,
  useDbmSummary,
  type DbmOverview,
  type DbmRange,
} from '../../../api/dbm';
import { useDbmAlertBands, useDbmFleetStatus } from '../../../api/dbmFleet';
import { useMetricQuery } from '../../../api/metrics';
import type { ChartSeries } from '../../../charts/chartModel';
import { TimeSeriesChart } from '../../../charts/TimeSeriesChart';
import { Card } from '../../../components/Card';
import { LoadingState } from '../../../components/LoadingState';
import { Segmented } from '../../../components/Segmented';
import { useFormat } from '../../../i18n/format';
import { AlertStrip } from '../area/AlertStrip';
import { CHANGE_TYPES, type ChangeType } from '../area/changes';
import {
  alignPrevious,
  COMPARE_OFFSET_MS,
  COMPARE_PERIODS,
  previousRange,
  totalOf,
  type ComparePeriod,
} from '../area/previousPeriod';

import { waitLoadFromOverview } from './adapters';
import { CloudWatchCharts } from './CloudWatchCharts';
import { useRoleLabel } from './ClusterFacts';
import { lastPoint, loadOf, maxValue, OVERVIEW_IDS, overviewRequest, resultOf } from './overview';
import { Kpi, ReadState } from './parts';
import { summarizeLoad, WAIT_GROUPS } from './waitGroups';
import { WaitLoadChart } from './WaitLoadChart';

/** Blocked-session and long-query thresholds of the figures' warning tone (docs/21 §7 defaults). */
const LONG_QUERY_WARN_S = 30;
const IDLE_TX_WARN_S = 300;

export interface OverviewTabProps {
  readonly entityId: string;
  readonly address: string;
  readonly range: DbmRange;
  readonly refetchMs?: number | false;
  /** Opens the activity snapshot of a step (epoch ms). */
  readonly onPickSnapshot: (ts: number) => void;
  /** The previous-period overlay (URL `cmp`). */
  readonly compare?: ComparePeriod;
  readonly onCompareChange?: (compare: ComparePeriod) => void;
  /** Opens the events tab on a change type. */
  readonly onOpenEvents?: (type: ChangeType) => void;
}

/** Replication lag above which the figure takes the warning tone (seconds). */
const LAG_WARN_S = 30;

export function OverviewTab({
  entityId,
  address,
  range,
  refetchMs = false,
  onPickSnapshot,
  compare = 'none',
  onCompareChange,
  onOpenEvents,
}: OverviewTabProps) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const roleLabel = useRoleLabel();
  const alertBands = useDbmAlertBands(entityId, range, refetchMs);
  const fleetScope = useMemo(() => ({ db: [entityId] }), [entityId]);
  const changes = useDbmFleetStatus(fleetScope).data?.data.changes;
  const summaryRow = useDbmSummary([entityId], range).data?.data.find(
    (r) => r.entity_id === entityId,
  );
  const prevRange = useMemo(() => previousRange(range, compare), [range, compare]);
  const offset = compare === 'none' ? 0 : COMPARE_OFFSET_MS[compare];
  const prevParams = useMemo(
    () => ({ from: String(prevRange?.from ?? 0), to: String(prevRange?.to ?? 0) }),
    [prevRange],
  );
  const previous = useDbmRead(
    entityId,
    'overview',
    prevParams,
    (id, signal) => getDbmOverview(id, prevRange ?? range, signal),
    { enabled: prevRange !== null },
  );
  const params = useMemo(
    () => ({ from: String(range.from), to: String(range.to) }),
    [range.from, range.to],
  );
  const overview = useDbmRead(
    entityId,
    'overview',
    params,
    (id, signal) => getDbmOverview(id, range, signal),
    { refetchMs },
  );
  const body = useMemo(() => overviewRequest(address, range), [address, range]);
  const figures = useMetricQuery(body, refetchMs === false ? undefined : refetchMs);
  const results = figures.data?.data.results;
  // The load: the overview read when it answers, else the derived metric (same numbers).
  const load = useMemo(
    () =>
      overview.data !== undefined ? waitLoadFromOverview(overview.data.data) : loadOf(results),
    [overview.data, results],
  );
  const summary = useMemo(() => summarizeLoad(load), [load]);
  const blockedNow = lastPoint(resultOf(results, OVERVIEW_IDS.blocked));
  const longest = maxValue(resultOf(results, OVERVIEW_IDS.longest));
  const blockingMax = maxValue(resultOf(results, OVERVIEW_IDS.blockingMax));
  const idleTx = maxValue(resultOf(results, OVERVIEW_IDS.idleInTx));
  const seconds = (v: number | null): string => (v === null ? '—' : format.duration(v * 1000));
  const data = overview.data?.data;
  const prev = prevRange === null ? undefined : previous.data?.data;
  const prevLabel = compare === 'none' ? '' : t(`dbm:overview.compare.${compare}`);
  // The earlier series moved onto the current buckets (dashed, same colour family).
  const overlay = (
    key: string,
    label: string,
    unit: ChartSeries['unit'],
    pick: (d: DbmOverview) => readonly (number | null)[],
  ): ChartSeries[] =>
    data === undefined || prev === undefined
      ? []
      : [
          {
            key: `${key}-prev`,
            label: t('dbm:overview.compare.series', { name: label, period: prevLabel }),
            unit,
            values: alignPrevious(data.buckets, prev.buckets, pick(prev), offset),
            colorToken: 'series-8',
            dash: true,
          },
        ];
  const loadCompare = useMemo(() => {
    if (prev === undefined || load.ts.length === 0) {
      return null;
    }
    const prevLoad = waitLoadFromOverview(prev);
    return {
      current: totalOf(
        load.ts.length,
        WAIT_GROUPS.map((g) => load.groups[g]),
      ),
      previous: alignPrevious(
        load.ts,
        prevLoad.ts,
        totalOf(
          prevLoad.ts.length,
          WAIT_GROUPS.map((g) => prevLoad.groups[g]),
        ),
        offset,
      ),
    };
  }, [prev, load, offset]);
  const role = summaryRow?.replication_role ?? null;
  const lag = summaryRow?.replication_lag_seconds ?? null;
  // An open alert band ends when the bands were read (not Date.now() in render, react-hooks/purity).
  const now = alertBands.dataUpdatedAt > 0 ? alertBands.dataUpdatedAt : range.to;
  const chart = (title: string, series: ChartSeries[], testId: string) =>
    data === undefined ? null : (
      <Card key={testId} title={title} compact data-testid={testId}>
        <TimeSeriesChart
          title={title}
          ts={data.buckets}
          series={series}
          range={range}
          height={140}
        />
      </Card>
    );
  return (
    <div className="dbm-panel" data-testid="dbm-overview">
      <div className="dbm-kpis">
        <Kpi
          label={t('dbm:overview.avgLoad')}
          value={summary.averageTotal === null ? '—' : format.number(summary.averageTotal, 2)}
          data-testid="dbm-kpi-load"
        />
        <Kpi
          label={t('dbm:overview.peakLoad')}
          value={summary.peak === null ? '—' : format.number(summary.peak.total, 2)}
          data-testid="dbm-kpi-peak"
        />
        <Kpi
          label={t('dbm:overview.blockedNow')}
          value={blockedNow === null ? '—' : format.number(blockedNow.value)}
          tone={blockedNow !== null && blockedNow.value > 0 ? 'down' : 'default'}
          data-testid="dbm-kpi-blocked"
        />
        <Kpi
          label={t('dbm:overview.longestBlocking')}
          value={seconds(blockingMax)}
          tone={blockingMax !== null && blockingMax > 0 ? 'warn' : 'default'}
          data-testid="dbm-kpi-blocking"
        />
        <Kpi
          label={t('dbm:overview.longestQuery')}
          value={seconds(longest)}
          tone={longest !== null && longest > LONG_QUERY_WARN_S ? 'warn' : 'default'}
          data-testid="dbm-kpi-longest"
        />
        <Kpi
          label={t('dbm:overview.idleInTx')}
          value={seconds(idleTx)}
          tone={idleTx !== null && idleTx > IDLE_TX_WARN_S ? 'warn' : 'default'}
          data-testid="dbm-kpi-idle-tx"
        />
        {(role !== null || lag !== null) && (
          <Kpi
            label={t('dbm:overview.replication')}
            value={
              role === null
                ? seconds(lag)
                : lag === null
                  ? roleLabel(role)
                  : t('dbm:overview.replicationValue', { role: roleLabel(role), lag: seconds(lag) })
            }
            tone={lag !== null && lag > LAG_WARN_S ? 'warn' : 'default'}
            data-testid="dbm-kpi-replication"
          />
        )}
      </div>
      <div
        className="db-change-band"
        role="group"
        aria-label={t('dbm:area.changes.label')}
        data-testid="dbm-overview-changes"
      >
        <span className="db-change-band__title">{t('dbm:area.changes.title')}</span>
        {CHANGE_TYPES.map(([field, type]) => {
          const n = changes?.[field] ?? null;
          return (
            <button
              key={type}
              type="button"
              className="db-change-band__item dbm-text-button"
              disabled={onOpenEvents === undefined}
              onClick={() => {
                onOpenEvents?.(type);
              }}
              data-testid={`dbm-overview-change-${type}`}
              data-count={n ?? undefined}
            >
              <span className="dbm-num">{n === null ? '—' : format.number(n)}</span>{' '}
              {t(`dbm:area.changes.${type}`)}
            </button>
          );
        })}
      </div>
      <Card
        title={t('dbm:overview.load')}
        description={t('dbm:overview.loadHint')}
        actions={
          onCompareChange === undefined ? undefined : (
            <Segmented<ComparePeriod>
              ariaLabel={t('dbm:overview.compare.label')}
              value={compare}
              options={COMPARE_PERIODS.map((p) => ({
                value: p,
                label: t(`dbm:overview.compare.${p}`),
              }))}
              onChange={onCompareChange}
              data-testid="dbm-overview-compare"
            />
          )
        }
        data-testid="dbm-overview-load"
      >
        <div className="dbm-overview-alerts" data-testid="dbm-overview-alerts">
          <span className="dbm-fact__label">{t('dbm:overview.alerts')}</span>
          {alertBands.data === undefined ? (
            <span className="dbm-muted">
              {alertBands.isError ? t('dbm:overview.alertsError') : '…'}
            </span>
          ) : (
            <AlertStrip
              bands={alertBands.data.data}
              range={range}
              now={now}
              data-testid="dbm-overview-alert-strip"
            />
          )}
        </div>
        {overview.data === undefined &&
        figures.data === undefined &&
        (overview.isPending || figures.isPending) ? (
          <LoadingState variant="chart" />
        ) : (
          <WaitLoadChart
            title={t('dbm:overview.load')}
            load={load}
            range={range}
            onSelect={onPickSnapshot}
          />
        )}
        {loadCompare !== null && (
          <TimeSeriesChart
            title={t('dbm:overview.compare.loadTitle', { period: prevLabel })}
            ts={load.ts}
            range={range}
            height={120}
            series={[
              {
                key: 'load',
                label: t('dbm:overview.compare.current'),
                unit: 'count',
                values: loadCompare.current,
                colorToken: 'series-1',
              },
              {
                key: 'load-prev',
                label: prevLabel,
                unit: 'count',
                values: loadCompare.previous,
                colorToken: 'series-8',
                dash: true,
              },
            ]}
            data-testid="dbm-overview-load-compare"
          />
        )}
      </Card>
      <ReadState query={overview} variant="chart" data-testid="dbm-overview-charts">
        {() =>
          data === undefined ? null : (
            <>
              <div className="dbm-facts" data-testid="dbm-overview-totals">
                <Fact
                  label={t('dbm:overview.totalCalls')}
                  value={format.number(data.totals.calls)}
                />
                <Fact
                  label={t('dbm:overview.callsPerSecond')}
                  value={
                    data.totals.calls_per_second === null
                      ? '—'
                      : format.number(data.totals.calls_per_second, 2)
                  }
                />
                <Fact
                  label={t('dbm:overview.avgLatency')}
                  value={data.totals.avg_ms === null ? '—' : format.duration(data.totals.avg_ms)}
                />
                <Fact
                  label={t('dbm:overview.totalErrors')}
                  value={data.totals.errors === null ? '—' : format.number(data.totals.errors)}
                />
                <Fact label={t('dbm:overview.totalRows')} value={format.number(data.totals.rows)} />
              </div>
              {data.stats_truncated && (
                <p className="dbm-muted" data-testid="dbm-overview-stats-truncated">
                  {t('dbm:overview.statsTruncated')}
                </p>
              )}
              <div className="dbm-grid-2">
                {overviewCharts(data, t).map((c) =>
                  chart(
                    c.title,
                    [
                      ...c.series,
                      ...overlay(
                        c.testId,
                        c.series[0]?.label ?? '',
                        c.series[0]?.unit ?? 'count',
                        c.previous,
                      ),
                    ],
                    c.testId,
                  ),
                )}
              </div>
            </>
          )
        }
      </ReadState>
      <CloudWatchCharts address={address} range={range} refetchMs={refetchMs} />
    </div>
  );
}

function Fact({ label, value }: { readonly label: string; readonly value: string }) {
  return (
    <span className="dbm-fact">
      <span className="dbm-fact__label">{label}</span>
      <span className="dbm-num">{value}</span>
    </span>
  );
}

interface OverviewChart {
  readonly title: string;
  readonly series: ChartSeries[];
  readonly testId: string;
  /** The series the previous-period overlay draws (the chart's first one). */
  readonly previous: (d: DbmOverview) => readonly (number | null)[];
}

/** The four overview charts after the load: connections, throughput, latency and blocked sessions. */
function overviewCharts(data: DbmOverview, t: TFunction<['common', 'dbm']>): OverviewChart[] {
  return [
    {
      title: t('dbm:overview.connections'),
      testId: 'dbm-overview-connections',
      previous: (d) => d.connections_used,
      series: [
        {
          key: 'used',
          label: t('dbm:overview.connectionsUsed'),
          unit: 'count',
          values: data.connections_used,
          colorToken: 'series-1',
        },
        {
          key: 'max',
          label: t('dbm:overview.connectionsMax'),
          unit: 'count',
          values: data.connections_max,
          colorToken: 'series-8',
          dash: true,
        },
      ],
    },
    {
      title: t('dbm:overview.throughput'),
      testId: 'dbm-overview-throughput',
      previous: (d) => d.calls_per_second,
      series: [
        {
          key: 'calls',
          label: t('dbm:overview.callsPerSecond'),
          unit: 'rate',
          values: data.calls_per_second,
          colorToken: 'series-1',
        },
        {
          key: 'errors',
          label: t('dbm:overview.errorsPerSecond'),
          unit: 'rate',
          values: data.errors_per_second,
          colorToken: 'series-6',
        },
      ],
    },
    {
      title: t('dbm:overview.latency'),
      testId: 'dbm-overview-latency',
      previous: (d) => d.avg_latency_ms,
      series: [
        {
          key: 'latency',
          label: t('dbm:overview.avgLatency'),
          unit: 'ms',
          values: data.avg_latency_ms,
          colorToken: 'series-2',
        },
      ],
    },
    {
      title: t('dbm:overview.blocked'),
      testId: 'dbm-overview-blocked',
      previous: (d) => d.blocked_sessions,
      series: [
        {
          key: 'blocked',
          label: t('dbm:overview.blockedSessions'),
          unit: 'count',
          values: data.blocked_sessions,
          colorToken: 'series-6',
        },
      ],
    },
  ];
}
