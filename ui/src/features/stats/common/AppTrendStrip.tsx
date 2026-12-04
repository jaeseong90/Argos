// SPDX-License-Identifier: Apache-2.0
//
// The trend strip above the statistics lists (round 4 review P3 1): three small charts of the
// application over the selected range, requests per second, error rate and p95, so a list is read
// against how the whole application behaved (a p95 rise of one service next to a traffic spike).
// One request per screen, the application's dashboard series (`GET /apps/{appId}/dashboard`, the
// same kind, no instance filter, no baseline: docs/14 §4.4), shared through the query cache with
// the services headline, which takes its sparklines and the Average and p95 changes from it. The
// charts keep the shared chart behaviour: markers of the range's events, collection outages
// shaded, drag → the global absolute range, a point → the XLog around it. Colours are fixed per
// metric (requests --series-1, p95 --series-5, error rate --status-down; docs/15 §13.1).
import { useCallback, useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { getDashboard, type Dashboard } from '../../../api/dashboard';
import { errorInfo } from '../../../api/errors';
import type { StatsKind, StatsRange } from '../../../api/stats';
import type { ChartSeries, TimeRange } from '../../../charts/chartModel';
import { metricColorToken } from '../../../charts/metricColors';
import { TimeSeriesChart } from '../../../charts/TimeSeriesChart';
import { Card } from '../../../components/Card';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';

import { statsKey, useStatsQuery, type StatsQueryResult } from './data';
import { xlogAtRangeHref } from './links';
import { eventMarkers, metaOutages, seriesValues } from './model';
import type { StatsListApi } from './useStatsList';

import './headline.css';

/** Cursor sync group of the three strip charts. */
export const APP_TREND_SYNC_KEY = 'stats-app-trend';
const STRIP_CHART_HEIGHT_PX = 96;

/** The application's dashboard of the range (one request; the key is shared by its readers). */
export function useAppTrend(
  appId: number | null,
  range: StatsRange,
  kind: StatsKind,
): StatsQueryResult<Dashboard> {
  return useStatsQuery<Dashboard>(
    statsKey('app-trend', { appId, range, kind }),
    (signal) =>
      getDashboard(
        {
          appId: appId ?? 0,
          from: range.from,
          to: range.to,
          kind,
          instances: [],
          excluded: [],
          baseline: null,
        },
        signal,
      ),
    appId !== null,
  );
}

/** Bucket times of a dashboard answer (epoch ms). */
export function trendTimes(dashboard: Dashboard): number[] {
  return dashboard.series.ts.map((iso) => Date.parse(iso));
}

export type TrendMetric = 'tps' | 'error_rate' | 'p95_ms';

export interface AppTrendStripProps {
  readonly appId: number;
  readonly range: StatsRange;
  readonly kind: StatsKind;
  /** The XLog of a clicked point's window with the list's kind and environment. */
  readonly xlogAt: (window: TimeRange) => string;
  /** Drag-selected range: the global absolute range. */
  readonly onZoom: (from: number, to: number) => void;
}

export function AppTrendStrip({ appId, range, kind, xlogAt, onZoom }: AppTrendStripProps) {
  const { t } = useTranslation(['common', 'stats']);
  const navigate = useNavigate();
  const query = useAppTrend(appId, range, kind);
  const dashboard = query.data;
  const chartRange = useMemo<TimeRange>(() => ({ from: range.from, to: range.to }), [range]);
  const ts = useMemo(() => (dashboard === null ? [] : trendTimes(dashboard)), [dashboard]);
  const markers = useMemo(
    () => (dashboard === null ? [] : eventMarkers(dashboard.events)),
    [dashboard],
  );
  const outages = useMemo(() => metaOutages(query.meta), [query.meta]);
  const onOpenXLog = useCallback(
    (window: TimeRange) => {
      void navigate(xlogAt(window));
    },
    [navigate, xlogAt],
  );
  const charts = useMemo(() => {
    if (dashboard === null) {
      return [];
    }
    const length = dashboard.series.ts.length;
    const make = (metric: TrendMetric, label: string): ChartSeries => ({
      key: metric,
      label,
      unit: metric === 'tps' ? 'rate' : metric === 'error_rate' ? 'ratio' : 'ms',
      values: seriesValues(dashboard.series[metric], length),
      colorToken: metricColorToken(
        metric === 'tps' ? 'tps' : metric === 'error_rate' ? 'error_rate' : 'p95',
      ),
    });
    return [
      make('tps', t('stats:appTrend.requests')),
      make('error_rate', t('stats:appTrend.errorRate')),
      make('p95_ms', t('stats:appTrend.p95')),
    ];
  }, [dashboard, t]);

  let body;
  if (query.status === 'loading') {
    body = <LoadingState variant="chart" data-testid="stats-app-trend-loading" />;
  } else if (query.status === 'error') {
    body = (
      <ErrorState
        compact
        error={errorInfo(query.error)}
        onRetry={query.retry}
        data-testid="stats-app-trend-error"
      />
    );
  } else {
    body = (
      <div className="stats-app-trend__charts">
        {charts.map((series) => (
          <div
            key={series.key}
            className="stats-app-trend__chart"
            data-testid={`stats-app-trend-${series.key}`}
          >
            <h3 className="stats-app-trend__title">{series.label}</h3>
            <TimeSeriesChart
              title={series.label}
              ts={ts}
              series={[series]}
              range={chartRange}
              markers={markers}
              markerStyle="full"
              outages={outages}
              source={query.meta?.source ?? null}
              syncKey={APP_TREND_SYNC_KEY}
              height={STRIP_CHART_HEIGHT_PX}
              onZoom={onZoom}
              onOpenXLog={onOpenXLog}
            />
          </div>
        ))}
      </div>
    );
  }
  return (
    <Card
      title={t('stats:appTrend.title')}
      description={t('stats:appTrend.description')}
      className="stats-app-trend"
      compact
      data-testid="stats-app-trend"
      aria-label={t('stats:appTrend.title')}
    >
      {body}
    </Card>
  );
}

/** The strip of a statistics list: its application, range and kind, XLog links and zoom. */
export function ListTrendStrip({ list }: { readonly list: StatsListApi }) {
  const { appId, range, state, zoomTo } = list;
  const xlogAt = useCallback(
    (window: TimeRange) => xlogAtRangeHref(appId ?? 0, window, state, []),
    [appId, state],
  );
  if (appId === null) {
    return null;
  }
  return (
    <AppTrendStrip appId={appId} range={range} kind={state.kind} xlogAt={xlogAt} onZoom={zoomTo} />
  );
}
