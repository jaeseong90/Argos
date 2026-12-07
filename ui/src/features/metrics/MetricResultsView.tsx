// SPDX-License-Identifier: Apache-2.0
//
// The results of metric queries over one range (docs/15 §9.21, ADR-0011 C-295 (2)): one chart with
// a line per result series (at most MAX_CHART_LINES, by rank: the server orders groups by their
// last value), a legend table with every series and its last, average, minimum and maximum value
// (steps without points are skipped, never counted as 0), and above the chart what the user must
// know to read it: a query that answered an error (the others still draw), groups cut at the
// server's limit, points the store dropped in the last 24 hours (cardinality caps, conflicts,
// write failures: never silent), and a metric that matched no series. Group values are collected
// strings (SafeText).
import { useTranslation } from 'react-i18next';

import type { MetricQueryResult } from '../../api/metrics';
import { TimeSeriesChart } from '../../charts/TimeSeriesChart';
import { Notice } from '../../components/Notice';
import { SafeText } from '../../components/SafeText';
import { ValueText } from '../../components/ValueText';

import { legendValues, resultIsEmpty } from './model';
import { chartLines, dropKey, sharedGrid, type Line, type MetricDisplay } from './results';

export type { MetricDisplay } from './results';

export interface MetricResultsViewProps {
  readonly title: string;
  readonly results: readonly MetricQueryResult[];
  /** The query labels (a, b, ...) by result id, shown before the series names. */
  readonly labels?: Readonly<Record<string, string>>;
  readonly range: { readonly from: number; readonly to: number };
  readonly source: 'raw' | '1m' | '1h' | 'mixed' | null;
  readonly height: number;
  readonly display?: MetricDisplay;
  /** The legend table under the chart (the explorer); a widget shows the chart's own legend. */
  readonly legendTable?: boolean;
  readonly 'data-testid'?: string;
}

export function MetricResultsView({
  title,
  results,
  labels = {},
  range,
  source,
  height,
  display = 'line',
  legendTable = false,
  'data-testid': testId = 'metric-results',
}: MetricResultsViewProps) {
  const { t } = useTranslation(['common', 'metrics']);
  const grid = sharedGrid(results);
  const { lines, total } = chartLines(results, labels, display, grid);
  const failed = results.filter((r) => r.error !== null);
  const truncated = results.filter((r) => r.error === null && r.truncated);
  const empty = results.filter((r) => r.error === null && resultIsEmpty(r));
  const warned = results.filter((r) => r.error === null && r.warnings.length > 0);
  const nothing =
    lines.length === 0 || lines.every((l) => l.series.values.every((v) => v === null));

  return (
    <div className="metrics-results" data-testid={testId} data-lines={lines.length}>
      {failed.map((r) => (
        <Notice key={`e-${r.id}`} tone="error" data-testid={`${testId}-error`}>
          {t('metrics:results.queryError', { label: labels[r.id] ?? r.id })}{' '}
          <SafeText value={r.error?.message ?? ''} />{' '}
          <span className="metrics-muted">
            ({r.error?.field} · {r.error?.reason})
          </span>
        </Notice>
      ))}
      {warned.map((r) =>
        r.warnings.map((w) => (
          <Notice key={`w-${r.id}-${w.reason}`} tone="warn" data-testid={`${testId}-warning`}>
            {t(`metrics:results.dropped.${dropKey(w.reason)}`, {
              label: labels[r.id] ?? r.id,
              count: w.points,
            })}
          </Notice>
        )),
      )}
      {truncated.map((r) => (
        <Notice key={`t-${r.id}`} tone="info" data-testid={`${testId}-truncated`}>
          {t('metrics:results.truncated', {
            label: labels[r.id] ?? r.id,
            shown: r.series.length,
          })}
        </Notice>
      ))}
      {nothing ? (
        <p className="metrics-empty" role="status" data-testid={`${testId}-empty`}>
          {empty.length > 0 && empty.every((r) => r.kind === null)
            ? t('metrics:results.noSeries')
            : t('metrics:results.noData')}
        </p>
      ) : (
        <>
          <TimeSeriesChart
            title={title}
            ts={grid}
            series={lines.map((l) => l.series)}
            range={range}
            source={source}
            height={height}
          />
          {total > lines.length ? (
            <p className="metrics-muted" data-testid={`${testId}-more`}>
              {t('metrics:results.moreLines', { shown: lines.length, total })}
            </p>
          ) : null}
        </>
      )}
      {legendTable && !nothing ? (
        <LegendTable lines={lines} labels={labels} multi={results.length > 1} />
      ) : null}
    </div>
  );
}

function LegendTable({
  lines,
  labels,
  multi,
}: {
  readonly lines: readonly Line[];
  readonly labels: Readonly<Record<string, string>>;
  readonly multi: boolean;
}) {
  const { t } = useTranslation(['common', 'metrics']);
  return (
    <table className="metrics-legend" data-testid="metric-legend">
      <thead>
        <tr>
          <th scope="col">{t('metrics:legend.series')}</th>
          <th scope="col" className="metrics-legend__num">
            {t('metrics:legend.last')}
          </th>
          <th scope="col" className="metrics-legend__num">
            {t('metrics:legend.avg')}
          </th>
          <th scope="col" className="metrics-legend__num">
            {t('metrics:legend.min')}
          </th>
          <th scope="col" className="metrics-legend__num">
            {t('metrics:legend.max')}
          </th>
        </tr>
      </thead>
      <tbody>
        {lines.map((line) => {
          const v = legendValues(line.series.values.map((x) => x ?? null));
          const entries = Object.entries(line.group);
          return (
            <tr key={line.series.key} data-testid="metric-legend-row">
              <td>
                <span
                  className="metrics-legend__swatch"
                  style={{ background: `var(--${line.series.colorToken ?? 'series-1'})` }}
                  aria-hidden="true"
                />
                {multi ? (
                  <span className="metrics-legend__query">
                    {labels[line.result.id] ?? line.result.id}
                  </span>
                ) : null}
                {entries.length === 0 ? (
                  <SafeText value={line.result.name} mono />
                ) : (
                  entries.map(([k, value]) => (
                    <span key={k} className="metrics-legend__group">
                      <span className="metrics-muted">{k}:</span>{' '}
                      {value === '' ? (
                        <span className="metrics-muted">{t('metrics:legend.noValue')}</span>
                      ) : (
                        <SafeText value={value} mono />
                      )}
                    </span>
                  ))
                )}
              </td>
              <td className="metrics-legend__num">
                <ValueText value={v.last} unit={line.series.unit} />
              </td>
              <td className="metrics-legend__num">
                <ValueText value={v.avg} unit={line.series.unit} />
              </td>
              <td className="metrics-legend__num">
                <ValueText value={v.min} unit={line.series.unit} />
              </td>
              <td className="metrics-legend__num">
                <ValueText value={v.max} unit={line.series.unit} />
              </td>
            </tr>
          );
        })}
      </tbody>
    </table>
  );
}
