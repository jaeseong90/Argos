// SPDX-License-Identifier: Apache-2.0
//
// Metric query widget (docs/15 §9.14, §9.21; ADR-0011 C-295 (2)): 1 to 4 queries of the generic
// metric store (a metric name, filters on entity tags and labels, time and space aggregations,
// group-by keys) over the dashboard's range, drawn as lines, areas or bars by the shared results
// view of the metrics explorer: a query that answered an error, groups cut at the limit and points
// the store dropped are said in the widget, never silently left out. Only series of entities the
// viewer may see are read (the server filters), so a shared dashboard shows each viewer their own.
import { useTranslation } from 'react-i18next';

import { metricRequest, useMetricQuery } from '../../../api/metrics';
import { MetricResultsView } from '../../metrics/MetricResultsView';
import {
  QUERY_LABELS,
  specProblem,
  toRequestItem,
  type MetricQuerySpec,
} from '../../metrics/model';
import type { MetricQueryOptions, MetricWidgetQuery } from '../definition';

import type { WidgetEnv } from './data';
import { WidgetError, WidgetLoading } from './states';

import '../../metrics/metrics.css';

/** The editor's form of a widget query. */
export function specOfWidgetQuery(q: MetricWidgetQuery): MetricQuerySpec {
  return {
    name: q.name,
    filters: q.filters ?? {},
    time: q.time_aggregation ?? 'avg',
    space: q.space_aggregation ?? 'avg',
    groupBy: q.group_by ?? [],
  };
}

/** The stored form of an editor query (defaults and empty parts left out). */
export function widgetQueryOfSpec(spec: MetricQuerySpec): MetricWidgetQuery {
  const q: {
    name: string;
    filters?: Record<string, readonly string[]>;
    time_aggregation?: MetricQuerySpec['time'];
    space_aggregation?: MetricQuerySpec['space'];
    group_by?: readonly string[];
  } = { name: spec.name };
  if (Object.keys(spec.filters).length > 0) {
    q.filters = { ...spec.filters };
  }
  if (spec.time !== 'avg') {
    q.time_aggregation = spec.time;
  }
  if (spec.space !== 'avg') {
    q.space_aggregation = spec.space;
  }
  if (spec.groupBy.length > 0) {
    q.group_by = [...spec.groupBy];
  }
  return q;
}

export interface MetricQueryWidgetProps {
  readonly title: string;
  readonly options: MetricQueryOptions;
  readonly env: WidgetEnv;
  readonly height: number;
}

export function MetricQueryWidget({ title, options, env, height }: MetricQueryWidgetProps) {
  const { t } = useTranslation(['common', 'metrics']);
  const specs = options.queries.map(specOfWidgetQuery);
  const runnable = specs
    .map((spec, index) => ({ spec, label: QUERY_LABELS[index] ?? String(index) }))
    .filter(({ spec }) => specProblem(spec) === null);
  const body =
    runnable.length === 0
      ? null
      : metricRequest(
          env.range,
          runnable.map(({ spec, label }) => toRequestItem(spec, label)),
        );
  const query = useMetricQuery(body);
  if (body === null) {
    return (
      <p className="metrics-empty" role="status" data-testid="cdash-widget-metric-invalid">
        {specs.length === 0 ? t('metrics:widget.noQuery') : t('metrics:widget.invalidQuery')}
      </p>
    );
  }
  if (query.data === undefined) {
    return query.isError ? (
      <WidgetError
        error={query.error}
        onRetry={() => {
          void query.refetch();
        }}
      />
    ) : (
      <WidgetLoading variant="chart" />
    );
  }
  const labels = Object.fromEntries(runnable.map(({ label }) => [label, label]));
  return (
    <div className="cdash-chart" data-testid="cdash-widget-metric">
      <MetricResultsView
        title={title}
        results={query.data.data.results}
        labels={labels}
        range={env.range}
        source={query.data.meta.source ?? null}
        height={height}
        display={options.display ?? 'line'}
        data-testid="cdash-widget-metric-results"
      />
    </div>
  );
}
