// SPDX-License-Identifier: Apache-2.0
//
// Metrics explorer /metrics (docs/15 §9.21, ADR-0011 C-295 (2)): up to 4 metric queries (metric,
// filters on entity tags and labels, time and space aggregations, group-by) drawn on one chart for
// the top bar's range, with a legend table of every series (last, average, minimum, maximum).
// The queries and the step live in the URL (`mq`, `step`: a reload, back and a shared link keep
// them); a relative range moves with the 10-second query clock. Only series of entities the user
// may see are read (the server filters). States: nothing chosen yet, loading, an error of the
// request (retry), an error of one query (the others still draw), groups cut at the limit, points
// the store dropped (never silent), no series and no data.
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { errorInfo } from '../../api/errors';
import { METRIC_STEPS, metricRequest, useMetricQuery } from '../../api/metrics';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { PageHeader } from '../../components/PageHeader';
import { Select } from '../../components/Select';
import { endsNow, resolveForQuery } from '../../state/timeRange';
import { MetricsQ } from '../../state/urlState';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';

import { MetricQueryEditor } from './MetricQueryEditor';
import { MetricResultsView } from './MetricResultsView';
import {
  emptySpec,
  MAX_EXPLORER_QUERIES,
  QUERY_LABELS,
  readUrlQueries,
  specProblem,
  toRequestItem,
  writeUrlQueries,
  type MetricQuerySpec,
} from './model';

import './metrics.css';

/** The refresh period of a relative range (the shared query clock). */
export const METRICS_REFRESH_MS = 10_000;

export function MetricsExplorerPage() {
  const { t } = useTranslation(['common', 'metrics']);
  const { state, set } = useUrlState(MetricsQ);
  const time = useTimeRange(MetricsQ);
  const fromUrl = useMemo(() => readUrlQueries(state.mq), [state.mq]);
  // Draft queries: the URL holds only the named ones, the screen also keeps empty rows.
  const [drafts, setDrafts] = useState<MetricQuerySpec[]>(() => fromUrl ?? [emptySpec()]);
  const [tooLong, setTooLong] = useState(false);
  const specs = drafts;
  const relative = endsNow(state.time);
  const now = useClock(relative ? METRICS_REFRESH_MS : 24 * 60 * 60 * 1000);
  const range = useMemo(
    () => resolveForQuery(state.time, now, time.timeZone),
    [state.time, now, time.timeZone],
  );
  const runnable = specs
    .map((spec, index) => ({ spec, label: QUERY_LABELS[index] ?? String(index) }))
    .filter(({ spec }) => specProblem(spec) === null);
  const step = state.step === 'auto' ? undefined : state.step;
  const body =
    runnable.length === 0
      ? null
      : metricRequest(
          { from: range.from, to: range.to },
          runnable.map(({ spec, label }) => toRequestItem(spec, label)),
          step,
        );
  const query = useMetricQuery(body);
  const labels = Object.fromEntries(runnable.map(({ label }) => [label, label]));

  const update = (next: MetricQuerySpec[]): void => {
    setDrafts(next);
    const mq = writeUrlQueries(next);
    const named = next.some((s) => s.name !== '');
    setTooLong(named && mq === undefined);
    if (mq !== undefined || !named) {
      set({ mq });
    }
  };

  return (
    <div className="metrics-page" data-testid="metrics-explorer">
      <PageHeader
        title={t('metrics:explorer.title')}
        description={t('metrics:explorer.description')}
        actions={
          <Select<string>
            ariaLabel={t('metrics:explorer.step')}
            value={state.step}
            options={['auto', ...METRIC_STEPS].map((s) => ({
              value: s,
              label: s === 'auto' ? t('metrics:explorer.stepAuto') : s,
            }))}
            width="sm"
            data-testid="metrics-step"
            onChange={(value) => {
              set({ step: value as typeof state.step });
            }}
          />
        }
      />
      {state.mq !== undefined && fromUrl === null ? (
        <p className="metrics-muted" role="status" data-testid="metrics-url-invalid">
          {t('metrics:explorer.urlInvalid')}
        </p>
      ) : null}
      <div className="metrics-queries">
        {specs.map((spec, index) => (
          <MetricQueryEditor
            key={QUERY_LABELS[index] ?? String(index)}
            spec={spec}
            label={QUERY_LABELS[index]}
            data-testid={`metrics-query-${QUERY_LABELS[index] ?? String(index)}`}
            onChange={(next) => {
              update(specs.map((s, i) => (i === index ? next : s)));
            }}
            {...(specs.length > 1
              ? {
                  onRemove: () => {
                    update(specs.filter((_, i) => i !== index));
                  },
                }
              : {})}
          />
        ))}
        <div className="metrics-queries__actions">
          <button
            type="button"
            className="control-button"
            disabled={specs.length >= MAX_EXPLORER_QUERIES}
            data-testid="metrics-add-query"
            onClick={() => {
              update([...specs, emptySpec()]);
            }}
          >
            {t('metrics:explorer.addQuery')}
          </button>
          {specs.length >= MAX_EXPLORER_QUERIES ? (
            <span className="metrics-muted">
              {t('metrics:explorer.maxQueries', { max: MAX_EXPLORER_QUERIES })}
            </span>
          ) : null}
          {tooLong ? (
            <span className="metrics-muted" role="status" data-testid="metrics-url-too-long">
              {t('metrics:explorer.urlTooLong')}
            </span>
          ) : null}
        </div>
      </div>
      <section className="metrics-card" aria-label={t('metrics:explorer.chart')}>
        {body === null ? (
          <EmptyState
            title={t('metrics:explorer.emptyTitle')}
            description={t('metrics:explorer.emptyDescription')}
            data-testid="metrics-empty-choose"
          />
        ) : query.data === undefined ? (
          query.isError ? (
            <ErrorState
              error={errorInfo(query.error)}
              onRetry={() => {
                void query.refetch();
              }}
              data-testid="metrics-error"
            />
          ) : (
            <LoadingState variant="chart" data-testid="metrics-loading" />
          )
        ) : (
          <>
            {query.isError ? (
              <ErrorState
                error={errorInfo(query.error)}
                compact
                onRetry={() => {
                  void query.refetch();
                }}
                data-testid="metrics-error-stale"
              />
            ) : null}
            <MetricResultsView
              title={t('metrics:explorer.chart')}
              results={query.data.data.results}
              labels={labels}
              range={{ from: range.from, to: range.to }}
              source={query.data.meta.source ?? null}
              height={320}
              legendTable
            />
          </>
        )}
      </section>
    </div>
  );
}
