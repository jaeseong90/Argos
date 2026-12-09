// SPDX-License-Identifier: Apache-2.0
//
// Charts of the Network screens (docs/24 §6, §12.3, §12.4): one metric query per chart through
// `POST /metrics/query` (at most 10 per request), filtered by the device's or interface's reserved
// tags (`device`, `device_namespace`, `interface`, PD-2) and drawn with the shared uPlot chart.
// Direction-labelled metrics (`direction` = in, out) become two lines, In and Out, in fixed colours;
// a metric without series in the range says so instead of drawing an empty frame.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';

import {
  metricRequest,
  useMetricQuery,
  type MetricQueryItem,
  type MetricQueryRequest,
  type MetricQueryResult,
  type MetricRange,
  type SpaceAggregation,
  type TimeAggregation,
} from '../../api/metrics';
import type { ChartSeries } from '../../charts/chartModel';
import { seriesToken } from '../../charts/metricColors';
import { TimeSeriesChart } from '../../charts/TimeSeriesChart';
import { Card } from '../../components/Card';
import { LoadingState } from '../../components/LoadingState';
import type { ValueUnit } from '../../utils/format';

import { ReadState } from './parts';

/** Most queries in one metrics request (api/metrics MAX_QUERIES_PER_REQUEST). */
const QUERIES_PER_REQUEST = 10;

export interface NdmChartSpec {
  /** Query id, also the chart's test id suffix. */
  readonly id: string;
  readonly title: string;
  readonly metric: string;
  readonly unit: ValueUnit;
  /** One line per value of this label (`direction`, `method`), or one line in all. */
  readonly groupBy?: string;
  readonly time: TimeAggregation;
  readonly space: SpaceAggregation;
}

/** The reserved tags of one device's series. */
export function deviceFilters(device: {
  readonly name: string;
  readonly namespace: string;
}): Record<string, string[]> {
  return { device: [device.name], device_namespace: [device.namespace] };
}

/** The reserved tags of one interface's series. */
export function interfaceFilters(
  device: { readonly name: string },
  iface: { readonly name: string },
): Record<string, string[]> {
  return { device: [device.name], interface: [iface.name] };
}

/** The metrics request of a set of charts (the first ten). */
export function ndmChartRequest(
  range: MetricRange,
  filters: Readonly<Record<string, string[]>>,
  specs: readonly NdmChartSpec[],
): MetricQueryRequest {
  return metricRequest(
    range,
    specs.slice(0, QUERIES_PER_REQUEST).map((spec): MetricQueryItem => ({
      id: spec.id,
      name: spec.metric,
      filters: { ...filters },
      time_aggregation: spec.time,
      space_aggregation: spec.space,
      ...(spec.groupBy === undefined ? {} : { group_by: [spec.groupBy] }),
    })),
  );
}

const DIRECTION_TOKENS = { in: 'series-1', out: 'series-2' } as const;

/**
 * The chart of one result: its time grid (epoch ms) and lines. Direction lines are named In and
 * Out; another group's line carries the label value (a collected name, drawn as text).
 */
export function chartData(
  spec: NdmChartSpec,
  result: MetricQueryResult | undefined,
  labelOf: (group: string | null) => string,
): { readonly ts: number[]; readonly series: ChartSeries[] } | null {
  // An ungrouped line is named after its chart.
  const nameOf = (group: string | null): string => (group === null ? spec.title : labelOf(group));
  if (result === undefined || result.error !== null) {
    return null;
  }
  const ts = result.timestamps.map((iso) => Date.parse(iso));
  const series = result.series.map((line, index): ChartSeries => {
    const raw = spec.groupBy === undefined ? undefined : line.group[spec.groupBy];
    const group = raw === undefined ? null : String(raw);
    const token = group === 'in' || group === 'out' ? DIRECTION_TOKENS[group] : seriesToken(index);
    return {
      key: `${spec.id}:${group ?? String(index)}`,
      label: nameOf(group),
      unit: spec.unit,
      values: line.values,
      colorToken: token,
      legendValue: lastValue(line.values),
    };
  });
  return { ts, series };
}

function lastValue(values: readonly (number | null)[]): number | null {
  for (let i = values.length - 1; i >= 0; i -= 1) {
    const value = values[i];
    if (value !== null && value !== undefined) {
      return value;
    }
  }
  return null;
}

/** Whether a chart has at least one value. */
function hasValues(data: { readonly series: readonly ChartSeries[] } | null): boolean {
  return (
    data !== null &&
    data.series.some((line) => line.values.some((v) => v !== null && v !== undefined))
  );
}

/**
 * A grid of charts of one device or interface over the range: one request, one card per chart,
 * each saying "No data in this range" on its own when its metric has none.
 */
export function NdmCharts({
  specs,
  filters,
  range,
  refetchMs,
  syncKey,
  'data-testid': testId,
}: {
  readonly specs: readonly NdmChartSpec[];
  readonly filters: Readonly<Record<string, string[]>>;
  readonly range: MetricRange;
  readonly refetchMs?: number;
  readonly syncKey?: string;
  readonly 'data-testid': string;
}) {
  const { t } = useTranslation(['common', 'network']);
  const body = useMemo(() => ndmChartRequest(range, filters, specs), [range, filters, specs]);
  const query = useMetricQuery(body, refetchMs);
  const labelOf = (group: string | null): string =>
    group === 'in'
      ? t('network:chart.in')
      : group === 'out'
        ? t('network:chart.out')
        : (group ?? '');
  return (
    <ReadState query={query} variant="chart" data-testid={testId}>
      {() => {
        const results = query.data?.data.results ?? [];
        return (
          <div className="ndm-grid-2" data-testid={testId}>
            {specs.map((spec) => {
              const data = chartData(
                spec,
                results.find((result) => result.id === spec.id),
                labelOf,
              );
              return (
                <Card key={spec.id} title={spec.title} compact data-testid={`${testId}-${spec.id}`}>
                  {query.isFetching && data === null ? (
                    <LoadingState variant="chart" />
                  ) : data === null || !hasValues(data) ? (
                    <p
                      className="ndm-muted ndm-chart-empty"
                      data-testid={`${testId}-${spec.id}-empty`}
                    >
                      {t('network:chart.noData')}
                    </p>
                  ) : (
                    <TimeSeriesChart
                      title={spec.title}
                      ts={data.ts}
                      series={data.series}
                      range={range}
                      height={150}
                      {...(syncKey === undefined ? {} : { syncKey })}
                    />
                  )}
                </Card>
              );
            })}
          </div>
        );
      }}
    </ReadState>
  );
}
