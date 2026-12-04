// SPDX-License-Identifier: Apache-2.0
//
// Trend of a statistics detail (docs/15 §9.7, 05 §2.0-5, §2.5): calls and errors (`stats-trend`;
// outgoing call hosts add timeouts and connection failures per bucket, ADR-0010 C-222 (7))
// and, when the view has latencies, response time (`stats-trend-latency`) on TimeSeriesChart with
// the range's event markers (deploy, start, stop, config, ...), collection outages shaded (C-5),
// the rollup source under the axis, drag → global absolute range (live off) and point click → the
// XLog around that time with the view's filter. Bucket-estimated percentiles carry the estimated
// badge (C-14). Series colours are fixed per metric (charts/metricColors.ts, docs/15 §13.1): count
// and average --series-1, p95 --series-5, p99 --series-4, errors and error rate --status-down. Each
// chart is a card titled by what it draws (a chart with one series by that series: "Occurrences"
// on the error detail); the pair has no heading of its own floating on the canvas.
import { useCallback, useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import type { ResponseMeta } from '../../../api/client';
import type { StatsRange, StatsSeries } from '../../../api/stats';
import type { ChartMarker, ChartSeries, TimeRange } from '../../../charts/chartModel';
import { metricColorToken, type ChartMetric } from '../../../charts/metricColors';
import { TimeSeriesChart } from '../../../charts/TimeSeriesChart';
import { Card } from '../../../components/Card';

import { EstimatedBadge } from './cells';
import { chartSeries, metaOutages, seriesTimes, withValues } from './model';

/** Cursor sync group of the two trend charts. */
export const STATS_TREND_SYNC_KEY = 'stats-trend';
const CHART_HEIGHT_PX = 180;

/** Volume fields; timeouts and connect_failures exist on outgoing call hosts only (C-222 (7)). */
export type VolumeField = 'count' | 'errors' | 'error_rate' | 'timeouts' | 'connect_failures';
export type LatencyField = 'avg_ms' | 'p95_ms' | 'p99_ms';

const FIELD_METRIC: Readonly<Record<VolumeField | LatencyField, ChartMetric>> = {
  count: 'count',
  errors: 'errors',
  error_rate: 'error_rate',
  timeouts: 'timeouts',
  connect_failures: 'connect_failures',
  avg_ms: 'avg',
  p95_ms: 'p95',
  p99_ms: 'p99',
};

/**
 * A trend series in the colour of its metric; p99 starts hidden (legend toggle), so its spikes do
 * not flatten the average and p95.
 */
function colored(item: ChartSeries | null, field: VolumeField | LatencyField): ChartSeries | null {
  if (item === null) {
    return null;
  }
  const colorToken = metricColorToken(FIELD_METRIC[field]);
  return field === 'p99_ms'
    ? { ...item, colorToken, defaultHidden: true }
    : { ...item, colorToken };
}

export interface TrendChartProps {
  readonly series: StatsSeries;
  readonly meta: ResponseMeta | null;
  /** The query range (x scale and click-menu window). */
  readonly range: StatsRange;
  readonly markers: readonly ChartMarker[];
  /** The latencies are bucket estimates (C-14). */
  readonly estimated: boolean;
  readonly volume: readonly VolumeField[];
  readonly latency: readonly LatencyField[];
  /**
   * The XLog of a clicked point's window (± range/60, at least 1 minute) with the view's filter,
   * kind and environment (links.ts xlogAtRangeHref).
   */
  readonly xlogAt: (window: TimeRange) => string;
  /** Drag-selected range: the global absolute range. */
  readonly onZoom: (from: number, to: number) => void;
  /** Name of the `count` series (default "Count"; the error detail says "Occurrences"). */
  readonly countLabel?: string;
  /**
   * Title of the volume chart when it draws several series (default "Calls and errors"; the
   * service hub says "Requests and error rate", the SQL detail "Executions and errors").
   */
  readonly volumeTitle?: string;
}

export function TrendChart({
  series,
  meta,
  range,
  markers,
  estimated,
  volume,
  latency,
  xlogAt,
  onZoom,
  countLabel,
  volumeTitle: volumeTitleProp,
}: TrendChartProps) {
  const { t } = useTranslation(['common', 'stats']);
  const navigate = useNavigate();
  const ts = useMemo(() => seriesTimes(series), [series]);
  const outages = useMemo(() => metaOutages(meta), [meta]);
  const chartRange = useMemo<TimeRange>(() => ({ from: range.from, to: range.to }), [range]);
  const label = useCallback(
    (field: VolumeField | LatencyField): string => {
      switch (field) {
        case 'count':
          return countLabel ?? t('stats:trend.count');
        case 'errors':
          return t('stats:trend.errors');
        case 'error_rate':
          return t('stats:trend.errorRate');
        case 'timeouts':
          return t('stats:trend.timeouts');
        case 'connect_failures':
          return t('stats:trend.connectFailures');
        case 'avg_ms':
          return t('stats:trend.avg');
        case 'p95_ms':
          return t('stats:trend.p95');
        case 'p99_ms':
          return t('stats:trend.p99');
      }
    },
    [t, countLabel],
  );
  const volumeSeries = useMemo(
    () =>
      withValues(
        volume
          .map((field) =>
            colored(
              chartSeries(series, field, label(field), field === 'error_rate' ? 'ratio' : 'count'),
              field,
            ),
          )
          .filter((item): item is ChartSeries => item !== null),
      ),
    [series, volume, label],
  );
  const latencySeries = useMemo(
    () =>
      withValues(
        latency
          .map((field) => colored(chartSeries(series, field, label(field), 'ms'), field))
          .filter((item): item is ChartSeries => item !== null),
      ),
    [series, latency, label],
  );
  const onOpenXLog = useCallback(
    (window: TimeRange) => {
      void navigate(xlogAt(window));
    },
    [xlogAt, navigate],
  );
  const source = meta?.source ?? null;
  // The caption names what is drawn: one series is captioned by its own name.
  const volumeTitle =
    volumeSeries.length === 1 && volumeSeries[0] !== undefined
      ? volumeSeries[0].label
      : (volumeTitleProp ?? t('stats:trend.volumeTitle'));
  const latencyTitle = t('stats:trend.latencyTitle');
  return (
    <section
      className={`stats-trend__charts${latencySeries.length === 0 ? ' stats-trend__charts--single' : ''}`}
      aria-label={t('stats:trend.title')}
      data-testid="stats-trend-section"
    >
      <Card title={volumeTitle} className="stats-trend__chart" compact>
        <TimeSeriesChart
          title={volumeTitle}
          ts={ts}
          series={volumeSeries}
          range={chartRange}
          markers={markers}
          markerStyle="full"
          outages={outages}
          source={source}
          syncKey={STATS_TREND_SYNC_KEY}
          height={CHART_HEIGHT_PX}
          onZoom={onZoom}
          onOpenXLog={onOpenXLog}
          data-testid="stats-trend"
        />
      </Card>
      {latencySeries.length === 0 ? null : (
        <Card
          title={latencyTitle}
          actions={estimated ? <EstimatedBadge /> : undefined}
          className="stats-trend__chart"
          compact
        >
          <TimeSeriesChart
            title={latencyTitle}
            ts={ts}
            series={latencySeries}
            range={chartRange}
            markers={markers}
            markerStyle="full"
            outages={outages}
            source={source}
            syncKey={STATS_TREND_SYNC_KEY}
            height={CHART_HEIGHT_PX}
            onZoom={onZoom}
            onOpenXLog={onOpenXLog}
            data-testid="stats-trend-latency"
          />
        </Card>
      )}
    </section>
  );
}
