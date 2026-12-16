// SPDX-License-Identifier: Apache-2.0
//
// Charts of the host and Kafka screens (docs/27 §2.2, §4): one metric query per chart through
// `POST /metrics/query` (at most 10 per request), filtered by the entity's tags (`host` of a host,
// `kafka_cluster` and `consumer_group` of a cluster and a group, docs/27 §2.1) over the global
// range, drawn with the shared uPlot chart. A chart grouped by a label (`state`, `disk_device`,
// `topic`, `kafka_broker`) draws one line per value, named by the collected value (as text). A
// metric without series in the range says so instead of drawing an empty frame. A set whose
// charts are optional (the CloudWatch agent's or the CPU credits of a burstable instance, ADR-0011
// C-347) leaves out the charts without series (`hideEmpty`) and says so once when none has any.
import { useMemo, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import {
  metricRequest,
  useMetricQuery,
  type MetricQueryItem,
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

export interface InfraChartSpec {
  /** Query id, also the chart's test id suffix. */
  readonly id: string;
  readonly title: string;
  readonly metric: string;
  readonly unit: ValueUnit;
  /** One line per value of this label, or one line in all. */
  readonly groupBy?: string;
  /** One line per combination of these labels' values (at most four); instead of `groupBy`. */
  readonly groupByKeys?: readonly string[];
  /** Values of `groupBy` left out (the idle CPU state). */
  readonly hide?: readonly string[];
  readonly time: TimeAggregation;
  readonly space: SpaceAggregation;
}

/** The labels a chart draws one line per value of. */
function groupKeys(spec: InfraChartSpec): readonly string[] {
  return spec.groupByKeys ?? (spec.groupBy === undefined ? [] : [spec.groupBy]);
}

/** The metrics request of a set of charts (the first ten). */
export function infraChartRequest(
  range: MetricRange,
  filters: Readonly<Record<string, string[]>>,
  specs: readonly InfraChartSpec[],
) {
  return metricRequest(
    range,
    specs.slice(0, QUERIES_PER_REQUEST).map((spec): MetricQueryItem => ({
      id: spec.id,
      name: spec.metric,
      filters: { ...filters },
      time_aggregation: spec.time,
      space_aggregation: spec.space,
      ...(groupKeys(spec).length === 0 ? {} : { group_by: [...groupKeys(spec)] }),
    })),
  );
}

/** The lines of one result: its time grid (epoch ms) and one line per group value. */
export function infraChartData(
  spec: InfraChartSpec,
  result: MetricQueryResult | undefined,
): { readonly ts: number[]; readonly series: ChartSeries[] } | null {
  if (result === undefined || result.error !== null) {
    return null;
  }
  const ts = result.timestamps.map((iso) => Date.parse(iso));
  const hidden = new Set(spec.hide ?? []);
  const series: ChartSeries[] = [];
  result.series.forEach((line, index) => {
    const values = groupKeys(spec)
      .map((key) => line.group[key])
      .filter((value) => value !== undefined)
      .map((value) => String(value));
    const group = values.length === 0 ? null : values.join(' · ');
    if (group !== null && hidden.has(group)) {
      return;
    }
    series.push({
      key: `${spec.id}:${group ?? String(index)}`,
      label: group ?? spec.title,
      unit: spec.unit,
      values: line.values,
      colorToken: seriesToken(series.length),
    });
  });
  return { ts, series };
}

function hasValues(data: { readonly series: readonly ChartSeries[] } | null): boolean {
  return (
    data !== null &&
    data.series.some((line) => line.values.some((v) => v !== null && v !== undefined))
  );
}

/**
 * A grid of charts of one entity over the range: one request, one card per chart, each saying
 * "No data in this range" on its own when its metric has none.
 */
export function InfraCharts({
  specs,
  filters,
  range,
  refetchMs,
  syncKey,
  hideEmpty = false,
  emptyNote,
  'data-testid': testId,
}: {
  readonly specs: readonly InfraChartSpec[];
  readonly filters: Readonly<Record<string, string[]>>;
  readonly range: MetricRange;
  readonly refetchMs?: number;
  readonly syncKey?: string;
  /** Leave out the charts without series in the range. */
  readonly hideEmpty?: boolean;
  /** Shown instead when `hideEmpty` leaves no chart. */
  readonly emptyNote?: ReactNode;
  readonly 'data-testid': string;
}) {
  const { t } = useTranslation(['common', 'infra']);
  const body = useMemo(() => infraChartRequest(range, filters, specs), [range, filters, specs]);
  const query = useMetricQuery(body, refetchMs);
  return (
    <ReadState query={query} variant="chart" data-testid={testId}>
      {(answer) => {
        const shown = hideEmpty
          ? specs.filter((spec) =>
              hasValues(
                infraChartData(
                  spec,
                  answer.data.results.find((result) => result.id === spec.id),
                ),
              ),
            )
          : specs;
        if (shown.length === 0 && hideEmpty) {
          return (
            <p className="infra-muted" data-testid={`${testId}-none`}>
              {emptyNote ?? t('infra:chart.noData')}
            </p>
          );
        }
        return (
          <div className="infra-grid-2" data-testid={testId}>
            {shown.map((spec) => {
              const data = infraChartData(
                spec,
                answer.data.results.find((result) => result.id === spec.id),
              );
              return (
                <Card key={spec.id} title={spec.title} compact data-testid={`${testId}-${spec.id}`}>
                  {query.isFetching && data === null ? (
                    <LoadingState variant="chart" />
                  ) : data === null || !hasValues(data) ? (
                    <p className="infra-muted" data-testid={`${testId}-${spec.id}-empty`}>
                      {t('infra:chart.noData')}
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
