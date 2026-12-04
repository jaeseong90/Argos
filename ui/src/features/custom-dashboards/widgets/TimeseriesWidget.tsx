// SPDX-License-Identifier: Apache-2.0
//
// Time series widget (docs/15 §9.14): application series of the dashboard API (`data.series`,
// docs/14 §4.4) for each chosen application, or named instance metrics (`GET /instances/{id}/
// metrics`, the names of `/metrics/names`), drawn by the shared TimeSeriesChart (lines break at
// missing buckets). Application series take their metric's fixed colour (charts/metricColors.ts,
// docs/15 §13.1, the same as the dashboard); lines that would share a colour (two applications,
// or TPS next to the average) take the next free palette colour. At most 8 lines; series names that are
// collected (pools, instance metric names, application names) reach the DOM through the chart's
// SafeText legend.
import { useTranslation } from 'react-i18next';

import type { Dashboard } from '../../../api/dashboard';
import { untrustedEntries } from '../../../api/untrusted';
import type { ChartSeries } from '../../../charts/chartModel';
import { distinctTokens, metricColorToken, type ChartMetric } from '../../../charts/metricColors';
import { TimeSeriesChart } from '../../../charts/TimeSeriesChart';
import type { ValueUnit } from '../../../utils/format';
import {
  APP_SERIES,
  resolveApps,
  resolveInstance,
  type AppSeries,
  type TimeseriesAppOptions,
  type TimeseriesInstanceOptions,
} from '../definition';

import { combinedState, useAppDashboards, useInstanceMetrics, type WidgetEnv } from './data';
import { WidgetEmpty, WidgetError, WidgetLoading } from './states';

/** Lines one chart draws at most. */
export const MAX_LINES = 8;

/** The fixed colour metric of an application series (pools have none: one line per pool). */
const SERIES_METRIC: Readonly<Record<AppSeries, ChartMetric | null>> = {
  tps: 'tps',
  count: 'count',
  avg_ms: 'avg',
  p95_ms: 'p95',
  p99_ms: 'p99',
  error_rate: 'error_rate',
  active: 'active',
  cpu: 'cpu',
  system_cpu: 'system_cpu',
  heap_used: 'heap_used',
  heap_max: 'heap_max',
  gc_pause_ms: 'gc_pause',
  tomcat_busy_ratio: 'tomcat_busy',
  pool_usage_ratio: null,
  ext_time_ms: 'ext_time',
  ext_errors: 'ext_errors',
};

/** Lines coloured by metric, without two lines of the chart sharing a colour. */
export function colourLines(
  lines: readonly (ChartSeries & { readonly metric: ChartMetric | null })[],
): ChartSeries[] {
  const tokens = distinctTokens(
    lines.map((line) => (line.metric === null ? null : metricColorToken(line.metric))),
  );
  return lines.map((line, index) => ({
    key: line.key,
    label: line.label,
    unit: line.unit,
    values: line.values,
    ...(line.kind === undefined ? {} : { kind: line.kind }),
    ...(line.defaultHidden === true ? { defaultHidden: true } : {}),
    colorToken: tokens[index] ?? 'series-1',
  }));
}

export interface TimeseriesWidgetProps {
  readonly title: string;
  readonly options: TimeseriesAppOptions | TimeseriesInstanceOptions;
  readonly env: WidgetEnv;
  readonly height: number;
}

export function TimeseriesWidget(props: TimeseriesWidgetProps) {
  return props.options.source === 'app' ? (
    <AppSeriesChart {...props} options={props.options} />
  ) : (
    <InstanceMetricsChart {...props} options={props.options} />
  );
}

type SeriesValues = readonly (number | null)[];

/** The values of `key` in a dashboard answer (pool usage: one line per pool). */
export function dashboardLines(
  series: Dashboard['series'],
  key: AppSeries,
): { readonly suffix: string | null; readonly values: SeriesValues }[] {
  if (key === 'pool_usage_ratio') {
    return untrustedEntries(series.pool_usage_ratio).map(([pool, values]) => ({
      suffix: pool,
      values,
    }));
  }
  const values = series[key] as SeriesValues | null;
  return values === null ? [] : [{ suffix: null, values }];
}

/** `values` of grid `from` placed on grid `to` by bucket start; buckets it lacks stay null. */
export function alignToGrid(
  values: SeriesValues,
  from: readonly number[],
  to: readonly number[],
): (number | null)[] {
  if (from.length === to.length && from.every((ts, index) => ts === to[index])) {
    return [...values];
  }
  const position = new Map(to.map((ts, index) => [ts, index] as const));
  const out: (number | null)[] = to.map(() => null);
  from.forEach((ts, index) => {
    const at = position.get(ts);
    if (at !== undefined) {
      out[at] = values[index] ?? null;
    }
  });
  return out;
}

function AppSeriesChart({
  title,
  options,
  env,
  height,
}: TimeseriesWidgetProps & { readonly options: TimeseriesAppOptions }) {
  const { t } = useTranslation(['common', 'dashboards']);
  const apps = resolveApps(options.app, env.variables);
  const instance = resolveInstance(options.instance, env.variables);
  const queries = useAppDashboards(apps, env, instance);
  if (apps.length === 0) {
    return <WidgetEmpty reason="noApp" />;
  }
  const state = combinedState(queries);
  if (state === 'loading') {
    return <WidgetLoading variant="chart" />;
  }
  if (state === 'error') {
    return (
      <WidgetError
        error={queries.find((query) => query.isError)?.error}
        onRetry={() => {
          for (const query of queries) {
            void query.refetch();
          }
        }}
      />
    );
  }
  const first = queries.find((query) => query.data !== undefined)?.data;
  const ts = (first?.data.series.ts ?? []).map((value) => Date.parse(value));
  const lines: (ChartSeries & { readonly metric: ChartMetric | null })[] = [];
  apps.forEach((appId, index) => {
    const answer = queries[index]?.data;
    if (answer === undefined) {
      return;
    }
    const grid = answer.data.series.ts.map((value) => Date.parse(value));
    const appName =
      env.appsById.get(appId)?.name ?? t('dashboards:widget.unknownApp', { id: appId });
    // A p99 line next to the average or p95 starts hidden (legend turns it on), like the
    // application dashboard's response time chart (docs/15 §13.1, round 4): its spikes flattened
    // the other lines.
    const p99Hidden = options.series.includes('avg_ms') || options.series.includes('p95_ms');
    for (const key of options.series) {
      for (const line of dashboardLines(answer.data.series, key)) {
        const name = line.suffix === null ? t(`dashboards:series.${key}`) : line.suffix;
        lines.push({
          key: `${String(appId)}:${key}:${line.suffix ?? ''}`,
          label: apps.length > 1 ? `${appName} · ${name}` : name,
          unit: APP_SERIES[key],
          values: alignToGrid(line.values, grid, ts),
          kind: key === 'ext_errors' ? 'bar' : undefined,
          defaultHidden: key === 'p99_ms' && p99Hidden,
          metric: SERIES_METRIC[key],
        });
      }
    }
  });
  const shown = colourLines(lines.slice(0, MAX_LINES));
  if (
    ts.length === 0 ||
    shown.every((line) => line.values.every((v) => v === null || v === undefined))
  ) {
    return <WidgetEmpty reason="noData" />;
  }
  return (
    <div className="cdash-chart" data-testid="cdash-widget-chart" data-lines={shown.length}>
      <TimeSeriesChart
        title={title}
        ts={ts}
        series={shown}
        range={env.range}
        source={first?.meta.source ?? null}
        height={height}
      />
      {lines.length > MAX_LINES ? (
        <p className="cdash-muted cdash-chart__note">
          {t('dashboards:widget.moreLines', { shown: MAX_LINES, total: lines.length })}
        </p>
      ) : null}
    </div>
  );
}

/** The chart unit of an instance metric's unit (docs/10 §11 names: bytes, seconds, ratio). */
export function metricUnit(unit: string | null | undefined): ValueUnit {
  switch (unit) {
    case 'bytes':
      return 'bytes';
    case 'seconds':
      return 'seconds';
    case 'ratio':
      return 'ratio';
    case 'percent':
      return 'percent';
    case 'cores':
      return 'cores';
    default:
      return 'none';
  }
}

function InstanceMetricsChart({
  title,
  options,
  env,
  height,
}: TimeseriesWidgetProps & { readonly options: TimeseriesInstanceOptions }) {
  const instance = resolveInstance(options.instance, env.variables);
  const query = useInstanceMetrics(instance, options.metrics, env);
  if (instance === null) {
    return <WidgetEmpty reason="noInstance" />;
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
  const answer = query.data;
  const ts = (answer?.data.ts ?? []).map((value) => Date.parse(value));
  const lines: ChartSeries[] = (answer?.data.series ?? [])
    .slice(0, MAX_LINES)
    .map((series, index) => ({
      key: `${String(index)}:${series.name}`,
      label: series.name,
      unit: metricUnit(series.unit),
      values: series.value,
    }));
  if (ts.length === 0 || lines.length === 0) {
    return <WidgetEmpty reason="noData" />;
  }
  return (
    <div className="cdash-chart" data-testid="cdash-widget-chart" data-lines={lines.length}>
      <TimeSeriesChart
        title={title}
        ts={ts}
        series={lines}
        range={env.range}
        source={answer?.meta.source ?? null}
        height={height}
      />
    </div>
  );
}
