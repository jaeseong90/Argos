// SPDX-License-Identifier: Apache-2.0
//
// Period comparison /apps/:appId/compare (docs/15 §9.16, F-U12, ADR-0010 C-266): the global range
// (base) against a comparison period (the same time yesterday, the same time last week, the hour
// before the last deploy, or a custom range; URL `cmp`, `cfrom`, `cto`). Shown under the docs/15
// §13.1 visual rules: the key figures of both periods with the change (arrow, sign, colour), the
// TPS, p95 and error-rate series with the comparison laid over the base axis in grey dashes, the
// services table (count, p95, error rate of both periods and the changes, largest p95 change
// first), the SQL statements and external hosts whose time changed most, and the error groups
// that are new or gone. Only existing query APIs, each asked once per period: the dashboard, the
// services, SQL, external host and error group lists, and the events (the last deploy). No server
// change.
import { useQuery } from '@tanstack/react-query';
import type { TFunction } from 'i18next';
import { useCallback, useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import type { Enveloped } from '../../api/client';
import { getDashboard, type Dashboard } from '../../api/dashboard';
import { errorInfo } from '../../api/errors';
import {
  listAppEvents,
  listErrorGroups,
  listExternalStats,
  listServiceStats,
  listSqlStats,
  type ErrorGroup,
  type ExternalStats,
  type SqlStats,
} from '../../api/stats';
import { TimeSeriesChart } from '../../charts/TimeSeriesChart';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { DeltaValue, type GoodDirection } from '../../components/DeltaValue';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { SafeLink } from '../../components/SafeLink';
import { SafeText } from '../../components/SafeText';
import { ValueText } from '../../components/ValueText';
import { useFormat } from '../../i18n/format';
import { useAppId } from '../../routes/navigation';
import { browserTimeZone, resolveForQuery } from '../../state/timeRange';
import {
  carriedQuery,
  COMPARE_PERIODS,
  CompareQ,
  type CompareState,
  type TimeRange,
} from '../../state/urlState';
import { useClock, useTimeRange } from '../../state/useTimeRange';
import { useUrlState } from '../../state/useUrlState';
import { colorTokens } from '../../styles/tokens';
import { parseDateTimeLocalValue, toDateTimeLocalValue, type ValueUnit } from '../../utils/format';

import {
  comparisonRange,
  DAY_MS,
  DEPLOY_LOOKBACK_MS,
  differentLengths,
  ERROR_GROUPS_SHOWN,
  errorGroupChanges,
  lastDeploy,
  relativeChange,
  absoluteChange,
  scaleFactor,
  serviceChanges,
  topTimeChanges,
  alignByOffset,
  toEpoch,
  type ComparePeriod,
  type Period,
  type ServiceChange,
  type TimeChange,
} from './model';

import './compare.css';

/** Relative ranges are re-resolved this often (the statistics behind the screen are per minute). */
export const COMPARE_REFRESH_MS = 60_000;

/** Services asked per period (the list's upper bound, docs/14 §4.8). */
const SERVICE_ROWS = 500;
/** SQL statements and hosts asked per period (the largest time sums). */
const TOP_ROWS = 100;
/** Error groups asked per period. */
const ERROR_ROWS = 500;

type QueryPart = 'dashboard' | 'services' | 'sql' | 'external' | 'errors';

/** One list or the dashboard of one period. */
function usePart<D>(
  part: QueryPart,
  appId: number | null,
  period: Period | null,
  kind: CompareState['kind'],
  fetcher: (appId: number, period: Period, signal: AbortSignal) => Promise<Enveloped<D>>,
) {
  return useQuery({
    queryKey: ['compare', part, appId, kind, period?.from ?? null, period?.to ?? null] as const,
    queryFn: ({ signal }) => {
      if (appId === null || period === null) {
        throw new Error('no period');
      }
      return fetcher(appId, period, signal).then((answer) => answer.data);
    },
    enabled: appId !== null && period !== null,
  });
}

function usePeriod(appId: number | null, period: Period | null, kind: CompareState['kind']) {
  const dashboard = usePart('dashboard', appId, period, kind, (app, p, signal) =>
    getDashboard(
      { appId: app, from: p.from, to: p.to, kind, instances: [], excluded: [], baseline: null },
      signal,
    ),
  );
  const services = usePart('services', appId, period, kind, (app, p, signal) =>
    listServiceStats(
      { appId: app, range: p, kind, limit: SERVICE_ROWS, splitVersion: false },
      signal,
    ),
  );
  const sql = usePart('sql', appId, period, kind, (app, p, signal) =>
    listSqlStats({ appId: app, range: p, kind, limit: TOP_ROWS, dbId: null }, signal),
  );
  const external = usePart('external', appId, period, kind, (app, p, signal) =>
    listExternalStats({ appId: app, range: p, kind, limit: TOP_ROWS }, signal),
  );
  const errors = usePart('errors', appId, period, kind, (app, p, signal) =>
    listErrorGroups({ appId: app, range: p, kind, limit: ERROR_ROWS, newOnly: false }, signal),
  );
  return { dashboard, services, sql, external, errors };
}

type PartQuery<D> = ReturnType<typeof usePart<D>>;

/** A card's state from the queries it needs. */
function cardState(queries: readonly PartQuery<unknown>[]): 'loading' | 'error' | 'ready' {
  if (queries.some((q) => q.isError)) {
    return 'error';
  }
  return queries.every((q) => q.data !== undefined) ? 'ready' : 'loading';
}

function retryAll(queries: readonly PartQuery<unknown>[]): () => void {
  return () => {
    for (const q of queries) {
      if (q.isError) {
        void q.refetch();
      }
    }
  };
}

/** The first error among queries (for the error state's request id). */
function firstError(queries: readonly PartQuery<unknown>[]): unknown {
  return queries.find((q) => q.isError)?.error ?? null;
}

export function ComparePage() {
  const { t } = useTranslation(['compare', 'common']);
  const format = useFormat();
  const appId = useAppId();
  const { state, set } = useUrlState(CompareQ);
  const { dispatch } = useTimeRange(CompareQ);
  const now = useClock(COMPARE_REFRESH_MS);
  const timeZone = useMemo(() => browserTimeZone(), []);
  const timeKey = JSON.stringify(state.time);
  const base = useMemo<Period>(() => {
    // The key, not state.time: the URL parser builds a new object on every render.
    const resolved = resolveForQuery(JSON.parse(timeKey) as TimeRange, now, timeZone);
    return { from: resolved.from, to: resolved.to };
  }, [timeKey, now, timeZone]);
  const kind = state.kind;

  const events = useQuery({
    queryKey: ['compare', 'deploys', appId, base.to] as const,
    queryFn: ({ signal }) =>
      listAppEvents(
        { appId: appId ?? 0, range: { from: base.to - DEPLOY_LOOKBACK_MS, to: base.to + 1 } },
        signal,
      ).then((answer) => answer.data),
    enabled: appId !== null && state.cmp === 'deploy',
  });
  const deployTs = useMemo(
    () => (events.data === undefined ? null : lastDeploy(events.data, base.to)),
    [events.data, base.to],
  );
  const comparison = comparisonRange(base, state.cmp, {
    deployTs,
    customFrom: state.cfrom,
    customTo: state.cto,
  });

  const a = usePeriod(appId, base, kind);
  const b = usePeriod(appId, comparison, kind);
  const scale = comparison === null ? 1 : scaleFactor(base, comparison);
  const scaled = comparison !== null && differentLengths(base, comparison);

  const carried = carriedQuery(state);
  const appPath = useCallback(
    (rest: string): string => {
      const path = `/apps/${String(appId ?? 0)}/${rest}`;
      return carried === '' ? path : `${path}?${carried}`;
    },
    [appId, carried],
  );
  const navigate = useNavigate();
  const onNavigate = useCallback(
    (path: string): void => {
      void navigate(path);
    },
    [navigate],
  );

  const periodText = (p: Period): string =>
    t('compare:period', { from: format.dateTime(p.from), to: format.dateTime(p.to) });
  const comparisonName = t(`compare:preset.${state.cmp}`);

  let notice: ReactNode = null;
  if (comparison === null) {
    if (state.cmp === 'deploy') {
      notice = events.isPending ? (
        <LoadingState variant="block" slowHint="wait" data-testid="compare-deploy-loading" />
      ) : events.isError ? (
        <ErrorState
          compact
          error={errorInfo(events.error)}
          onRetry={() => {
            void events.refetch();
          }}
          data-testid="compare-deploy-error"
        />
      ) : (
        <EmptyState
          compact
          title={t('compare:noDeploy.title')}
          description={t('compare:noDeploy.description')}
          actions={[
            {
              label: t('compare:preset.1d'),
              onClick: () => {
                set({ cmp: '1d' });
              },
              'data-testid': 'compare-no-deploy-yesterday',
            },
          ]}
          data-testid="compare-no-deploy"
        />
      );
    } else {
      notice = (
        <p className="compare-notice" role="note" data-testid="compare-custom-needed">
          {t('compare:customNeeded')}
        </p>
      );
    }
  }

  return (
    <section
      className="compare-page"
      aria-labelledby="compare-title"
      data-testid="compare-page"
      data-period={state.cmp}
      data-base-from={base.from}
      data-base-to={base.to}
      data-cmp-from={comparison?.from}
      data-cmp-to={comparison?.to}
    >
      <header className="compare-page__header">
        <div className="compare-page__heading">
          <h1 id="compare-title" className="compare-page__title">
            {t('compare:title')}
          </h1>
          <p className="compare-page__subtitle" data-testid="compare-periods">
            <span className="compare-legend compare-legend--base">
              <span className="compare-legend__swatch" aria-hidden="true" />
              {t('compare:base')} {periodText(base)}
            </span>
            {comparison === null ? null : (
              <span className="compare-legend compare-legend--comparison">
                <span className="compare-legend__swatch" aria-hidden="true" />
                {comparisonName} {periodText(comparison)}
              </span>
            )}
          </p>
        </div>
        <PeriodPicker state={state} base={base} set={set} />
      </header>
      {scaled ? (
        <p className="compare-notice" role="note" data-testid="compare-scaled">
          {t('compare:scaled')}
        </p>
      ) : null}
      {notice}
      {comparison === null ? null : (
        <Body
          a={a}
          b={b}
          base={base}
          comparison={comparison}
          comparisonName={comparisonName}
          scale={scale}
          appPath={appPath}
          onNavigate={onNavigate}
          onWiden={() => {
            dispatch({ type: 'zoomOut' });
          }}
        />
      )}
    </section>
  );
}

function PeriodPicker({
  state,
  base,
  set,
}: {
  readonly state: CompareState;
  readonly base: Period;
  readonly set: ReturnType<typeof useUrlState<typeof CompareQ>>['set'];
}) {
  const { t } = useTranslation(['compare', 'common']);
  const [from, setFrom] = useState(() => toDateTimeLocalValue(state.cfrom ?? base.from - DAY_MS));
  const [to, setTo] = useState(() => toDateTimeLocalValue(state.cto ?? base.to - DAY_MS));
  const fromMs = parseDateTimeLocalValue(from);
  const toMs = parseDateTimeLocalValue(to);
  const valid = fromMs !== null && toMs !== null && fromMs < toMs;
  return (
    <div className="compare-page__toolbar">
      <div
        className="segmented"
        role="radiogroup"
        aria-label={t('compare:presetLabel')}
        data-testid="compare-preset"
      >
        {COMPARE_PERIODS.map((value: ComparePeriod) => {
          const checked = value === state.cmp;
          return (
            <button
              key={value}
              type="button"
              role="radio"
              aria-checked={checked}
              className={`segmented__option${checked ? ' segmented__option--checked' : ''}`}
              onClick={() => {
                set({ cmp: value });
              }}
              data-testid={`compare-preset-${value}`}
            >
              {t(`compare:preset.${value}`)}
            </button>
          );
        })}
      </div>
      {state.cmp === 'custom' ? (
        <form
          className="compare-custom"
          onSubmit={(event) => {
            event.preventDefault();
            if (valid) {
              set({ cfrom: fromMs, cto: toMs });
            }
          }}
          data-testid="compare-custom"
        >
          <label className="compare-custom__field">
            <span>{t('compare:customFrom')}</span>
            <input
              type="datetime-local"
              step={1}
              className="compare-input"
              value={from}
              onChange={(event) => {
                setFrom(event.target.value);
              }}
              data-testid="compare-custom-from"
            />
          </label>
          <label className="compare-custom__field">
            <span>{t('compare:customTo')}</span>
            <input
              type="datetime-local"
              step={1}
              className="compare-input"
              value={to}
              onChange={(event) => {
                setTo(event.target.value);
              }}
              data-testid="compare-custom-to"
            />
          </label>
          <button
            type="submit"
            className="control-button control-button--primary"
            disabled={!valid}
            data-testid="compare-custom-apply"
          >
            {t('compare:customApply')}
          </button>
        </form>
      ) : null}
    </div>
  );
}

type Periods = ReturnType<typeof usePeriod>;

function Body({
  a,
  b,
  base,
  comparison,
  comparisonName,
  scale,
  appPath,
  onNavigate,
  onWiden,
}: {
  readonly a: Periods;
  readonly b: Periods;
  readonly base: Period;
  readonly comparison: Period;
  readonly comparisonName: string;
  readonly scale: number;
  readonly appPath: (rest: string) => string;
  readonly onNavigate: (path: string) => void;
  readonly onWiden: () => void;
}) {
  const { t } = useTranslation(['compare', 'common']);
  const dashboards = [a.dashboard, b.dashboard] as const;
  const dashState = cardState(dashboards);
  const empty =
    dashState === 'ready' &&
    a.dashboard.data?.tiles.count === 0 &&
    b.dashboard.data?.tiles.count === 0;
  if (empty) {
    return (
      <EmptyState
        title={t('compare:empty.title')}
        description={t('compare:empty.description')}
        onWidenRange={onWiden}
        data-testid="compare-empty"
      />
    );
  }
  return (
    <div className="compare-page__body" data-testid="compare-body" data-state={dashState}>
      <Card
        title={t('compare:kpi.title')}
        caption={t('compare:kpi.caption', { name: comparisonName })}
        testId="compare-kpis"
        state={dashState}
        error={firstError(dashboards)}
        onRetry={retryAll(dashboards)}
        skeleton="tiles"
      >
        {a.dashboard.data === undefined || b.dashboard.data === undefined ? null : (
          <Kpis base={a.dashboard.data} comparison={b.dashboard.data} scale={scale} />
        )}
      </Card>
      <Card
        title={t('compare:trend.title')}
        caption={t('compare:trend.caption', { name: comparisonName })}
        testId="compare-trends"
        state={dashState}
        error={firstError(dashboards)}
        onRetry={retryAll(dashboards)}
        skeleton="chart"
      >
        {a.dashboard.data === undefined || b.dashboard.data === undefined ? null : (
          <Trends
            base={a.dashboard.data}
            comparison={b.dashboard.data}
            basePeriod={base}
            comparisonPeriod={comparison}
            comparisonName={comparisonName}
          />
        )}
      </Card>
      <ServicesCard a={a} b={b} scale={scale} appPath={appPath} onNavigate={onNavigate} />
      <div className="compare-grid">
        <TopChangesCard
          kind="sql"
          a={a.sql}
          b={b.sql}
          scale={scale}
          appPath={appPath}
          onNavigate={onNavigate}
        />
        <TopChangesCard
          kind="external"
          a={a.external}
          b={b.external}
          scale={scale}
          appPath={appPath}
          onNavigate={onNavigate}
        />
      </div>
      <ErrorGroupsCard a={a.errors} b={b.errors} appPath={appPath} onNavigate={onNavigate} />
    </div>
  );
}

function Card({
  title,
  caption,
  testId,
  state,
  error,
  onRetry,
  skeleton,
  children,
}: {
  readonly title: string;
  readonly caption?: string;
  readonly testId: string;
  readonly state: 'loading' | 'error' | 'ready';
  readonly error: unknown;
  readonly onRetry: () => void;
  readonly skeleton: 'tiles' | 'chart' | 'table';
  readonly children: ReactNode;
}) {
  return (
    <section
      className="compare-card"
      aria-labelledby={`${testId}-title`}
      data-testid={testId}
      data-state={state}
    >
      <h2 id={`${testId}-title`} className="compare-card__title">
        {title}
      </h2>
      {caption === undefined ? null : <p className="compare-card__caption">{caption}</p>}
      {state === 'loading' ? (
        <LoadingState variant={skeleton} rows={4} data-testid={`${testId}-loading`} />
      ) : state === 'error' ? (
        <ErrorState
          compact
          error={errorInfo(error)}
          onRetry={onRetry}
          data-testid={`${testId}-error`}
        />
      ) : (
        children
      )}
    </section>
  );
}

interface KpiDef {
  readonly key: 'tps' | 'count' | 'avg_ms' | 'p95_ms' | 'p99_ms' | 'error_rate';
  readonly unit: ValueUnit;
  readonly goodWhen: GoodDirection;
  readonly mode: 'relative' | 'absolute';
}

const KPIS: readonly KpiDef[] = [
  { key: 'tps', unit: 'rate', goodWhen: 'neutral', mode: 'relative' },
  { key: 'count', unit: 'count', goodWhen: 'neutral', mode: 'relative' },
  { key: 'avg_ms', unit: 'ms', goodWhen: 'down', mode: 'relative' },
  { key: 'p95_ms', unit: 'ms', goodWhen: 'down', mode: 'relative' },
  { key: 'p99_ms', unit: 'ms', goodWhen: 'down', mode: 'relative' },
  { key: 'error_rate', unit: 'ratio', goodWhen: 'down', mode: 'absolute' },
];

function Kpis({
  base,
  comparison,
  scale,
}: {
  readonly base: Dashboard;
  readonly comparison: Dashboard;
  readonly scale: number;
}) {
  const { t } = useTranslation(['compare', 'common']);
  return (
    <dl className="compare-kpis">
      {KPIS.map((kpi) => {
        const x = base.tiles[kpi.key];
        const y = comparison.tiles[kpi.key];
        // A count compares as a rate when the periods differ in length.
        const change =
          kpi.mode === 'absolute'
            ? absoluteChange(x, y)
            : relativeChange(x, kpi.key === 'count' && y !== null ? y * scale : y);
        return (
          <div
            key={kpi.key}
            className="compare-kpi"
            data-testid={`compare-kpi-${kpi.key}`}
            data-base={x ?? ''}
            data-comparison={y ?? ''}
            data-change={change ?? ''}
          >
            <dt className="compare-kpi__label">{t(`compare:kpi.${kpi.key}`)}</dt>
            <dd className="compare-kpi__value">
              <ValueText value={x} unit={kpi.unit} />
            </dd>
            <dd className="compare-kpi__other">
              {t('compare:kpi.versus')} <ValueText value={y} unit={kpi.unit} />
            </dd>
            <dd className="compare-kpi__change">
              <DeltaValue
                value={change}
                goodWhen={kpi.goodWhen}
                mode={kpi.mode}
                unit={kpi.unit}
                noBasisText
                data-testid={`compare-kpi-change-${kpi.key}`}
              />
            </dd>
          </div>
        );
      })}
    </dl>
  );
}

/** Grey for the comparison period (docs/15 §9.16, §13.1 baselines). */
const COMPARISON_COLOR = colorTokens['color-text-muted'];

function Trends({
  base,
  comparison,
  basePeriod,
  comparisonPeriod,
  comparisonName,
}: {
  readonly base: Dashboard;
  readonly comparison: Dashboard;
  readonly basePeriod: Period;
  readonly comparisonPeriod: Period;
  readonly comparisonName: string;
}) {
  const { t } = useTranslation(['compare', 'common']);
  const ts = useMemo(() => toEpoch(base.series.ts), [base.series.ts]);
  const comparisonTs = useMemo(() => toEpoch(comparison.series.ts), [comparison.series.ts]);
  const charts: readonly {
    readonly key: 'tps' | 'p95_ms' | 'error_rate';
    readonly unit: ValueUnit;
    readonly color: string;
  }[] = [
    { key: 'tps', unit: 'rate', color: colorTokens['series-1'] },
    { key: 'p95_ms', unit: 'ms', color: colorTokens['series-2'] },
    { key: 'error_rate', unit: 'ratio', color: colorTokens['status-down'] },
  ];
  return (
    <div className="compare-trends">
      {charts.map((chart) => {
        const label = t(`compare:kpi.${chart.key}`);
        const aligned = alignByOffset(
          ts,
          basePeriod.from,
          comparisonTs,
          comparison.series[chart.key],
          comparisonPeriod.from,
        );
        return (
          <TimeSeriesChart
            key={chart.key}
            title={label}
            ts={ts}
            range={basePeriod}
            series={[
              {
                key: chart.key,
                label,
                unit: chart.unit,
                values: base.series[chart.key],
                color: chart.color,
              },
            ]}
            baseline={{
              offset: '1d',
              label: comparisonName,
              color: COMPARISON_COLOR,
              values: { [chart.key]: aligned },
            }}
            height={160}
            syncKey="compare"
            data-testid={`compare-chart-${chart.key}`}
          />
        );
      })}
    </div>
  );
}

function ServicesCard({
  a,
  b,
  scale,
  appPath,
  onNavigate,
}: {
  readonly a: Periods;
  readonly b: Periods;
  readonly scale: number;
  readonly appPath: (rest: string) => string;
  readonly onNavigate: (path: string) => void;
}) {
  const { t } = useTranslation(['compare', 'common']);
  const queries = [a.services, b.services] as const;
  const state = cardState(queries);
  const rows = useMemo(
    () =>
      a.services.data === undefined || b.services.data === undefined
        ? []
        : serviceChanges(a.services.data, b.services.data, scale),
    [a.services.data, b.services.data, scale],
  );
  const columns = useMemo(() => serviceColumns(t, appPath, onNavigate), [t, appPath, onNavigate]);
  return (
    <Card
      title={t('compare:services.title')}
      caption={t('compare:services.caption')}
      testId="compare-services"
      state={state}
      error={firstError(queries)}
      onRetry={retryAll(queries)}
      skeleton="table"
    >
      {rows.length === 0 ? (
        <p className="compare-card__caption" data-testid="compare-services-empty">
          {t('compare:services.empty')}
        </p>
      ) : (
        <DataTable
          tableId="compare-services"
          caption={t('compare:services.title')}
          columns={columns}
          rows={rows}
          rowKey={(row) => row.key}
          dataComplete
          rowAttributes={(row) => ({ 'data-service-id': row.key })}
        />
      )}
    </Card>
  );
}

function pairValue(
  value: number | null | undefined,
  other: number | null | undefined,
  unit: ValueUnit,
): ReactNode {
  return (
    <span className="compare-pair">
      <ValueText value={value} unit={unit} />
      <span className="compare-pair__other">
        <ValueText value={other} unit={unit} />
      </span>
    </span>
  );
}

function serviceColumns(
  t: TFunction<['compare', 'common']>,
  appPath: (rest: string) => string,
  onNavigate: (path: string) => void,
): DataTableColumn<ServiceChange>[] {
  return [
    {
      id: 'service',
      header: t('compare:services.service'),
      value: (row) => row.base?.service ?? row.comparison?.service ?? null,
      mono: true,
      sortable: false,
      hideable: false,
      width: 300,
      render: (row) => (
        <>
          <SafeLink
            href={appPath(`stats/services/${encodeURIComponent(row.key)}`)}
            onNavigate={onNavigate}
          >
            <SafeText value={row.base?.service ?? row.comparison?.service ?? null} mono />
          </SafeLink>
          {row.base === null ? (
            <span className="compare-tag" data-testid="compare-service-gone">
              {t('compare:services.gone')}
            </span>
          ) : row.comparison === null ? (
            <span className="compare-tag" data-testid="compare-service-new">
              {t('compare:services.new')}
            </span>
          ) : null}
        </>
      ),
    },
    {
      id: 'count',
      header: t('compare:services.count'),
      value: (row) => row.base?.count ?? null,
      sortable: false,
      width: 150,
      render: (row) => pairValue(row.base?.count, row.comparison?.count, 'count'),
    },
    {
      id: 'count_change',
      header: t('compare:services.change'),
      value: (row) => row.countChange,
      sortable: false,
      width: 90,
      render: (row) => <DeltaValue value={row.countChange} goodWhen="neutral" />,
    },
    {
      id: 'p95_ms',
      header: t('compare:services.p95'),
      value: (row) => row.base?.p95_ms ?? null,
      sortable: false,
      width: 150,
      render: (row) => pairValue(row.base?.p95_ms, row.comparison?.p95_ms, 'ms'),
    },
    {
      id: 'p95_change',
      header: t('compare:services.change'),
      value: (row) => row.p95Change,
      sortable: false,
      width: 100,
      render: (row) => (
        <DeltaValue
          value={row.p95Change}
          goodWhen="down"
          mode="absolute"
          unit="ms"
          data-testid="compare-service-p95-change"
        />
      ),
    },
    {
      id: 'error_rate',
      header: t('compare:services.errorRate'),
      value: (row) => row.base?.error_rate ?? null,
      sortable: false,
      width: 150,
      render: (row) => pairValue(row.base?.error_rate, row.comparison?.error_rate, 'ratio'),
    },
    {
      id: 'error_rate_change',
      header: t('compare:services.change'),
      value: (row) => row.errorRateChange,
      sortable: false,
      width: 100,
      render: (row) => (
        <DeltaValue value={row.errorRateChange} goodWhen="down" mode="absolute" unit="ratio" />
      ),
    },
  ];
}

function TopChangesCard<Row extends SqlStats | ExternalStats>({
  kind,
  a,
  b,
  scale,
  appPath,
  onNavigate,
}: {
  readonly kind: 'sql' | 'external';
  readonly a: PartQuery<Row[]>;
  readonly b: PartQuery<Row[]>;
  readonly scale: number;
  readonly appPath: (rest: string) => string;
  readonly onNavigate: (path: string) => void;
}) {
  const { t } = useTranslation(['compare', 'common']);
  const queries = [a, b] as const;
  const state = cardState(queries);
  const rows = useMemo(
    () =>
      a.data === undefined || b.data === undefined
        ? []
        : topTimeChanges(a.data, b.data, (row) => keyOf(row), scale),
    [a.data, b.data, scale],
  );
  return (
    <Card
      title={t(`compare:${kind}.title`)}
      caption={t(`compare:${kind}.caption`)}
      testId={`compare-${kind}`}
      state={state}
      error={firstError(queries)}
      onRetry={retryAll(queries)}
      skeleton="table"
    >
      {rows.length === 0 ? (
        <p className="compare-card__caption" data-testid={`compare-${kind}-empty`}>
          {t(`compare:${kind}.empty`)}
        </p>
      ) : (
        <ol className="compare-changes">
          {rows.map((row) => (
            <ChangeRow
              key={row.key}
              kind={kind}
              row={row}
              href={appPath(
                `stats/${kind === 'sql' ? 'sql' : 'external'}/${encodeURIComponent(row.key)}`,
              )}
              onNavigate={onNavigate}
            />
          ))}
        </ol>
      )}
    </Card>
  );
}

function keyOf(row: SqlStats | ExternalStats): string {
  return 'sql_id' in row ? row.sql_id : row.host_id;
}

function nameOf(row: SqlStats | ExternalStats | null) {
  if (row === null) {
    return null;
  }
  return 'sql_id' in row ? row.sql_normalized : row.host;
}

function ChangeRow<Row extends SqlStats | ExternalStats>({
  kind,
  row,
  href,
  onNavigate,
}: {
  readonly kind: 'sql' | 'external';
  readonly row: TimeChange<Row>;
  readonly href: string;
  readonly onNavigate: (path: string) => void;
}) {
  const { t } = useTranslation(['compare', 'common']);
  const name = nameOf(row.base) ?? nameOf(row.comparison);
  return (
    <li
      className="compare-change"
      data-testid={`compare-${kind}-row`}
      data-key={row.key}
      data-time-change={row.timeChange}
    >
      <div className="compare-change__name">
        <SafeLink href={href} onNavigate={onNavigate}>
          <SafeText value={name} mono />
        </SafeLink>
      </div>
      <div className="compare-change__figures">
        <span>
          <span className="compare-change__label">{t('compare:changes.time')}</span>{' '}
          <DeltaValue
            value={row.timeChange}
            goodWhen="down"
            mode="absolute"
            unit="ms"
            data-testid={`compare-${kind}-time-change`}
          />
        </span>
        <span>
          <span className="compare-change__label">{t('compare:changes.count')}</span>{' '}
          {pairValue(row.base?.count, row.comparison?.count, 'count')}
        </span>
        <span>
          <span className="compare-change__label">{t('compare:changes.p95')}</span>{' '}
          {pairValue(row.base?.p95_ms, row.comparison?.p95_ms, 'ms')}
        </span>
      </div>
    </li>
  );
}

function ErrorGroupsCard({
  a,
  b,
  appPath,
  onNavigate,
}: {
  readonly a: PartQuery<ErrorGroup[]>;
  readonly b: PartQuery<ErrorGroup[]>;
  readonly appPath: (rest: string) => string;
  readonly onNavigate: (path: string) => void;
}) {
  const { t } = useTranslation(['compare', 'common']);
  const queries = [a, b] as const;
  const state = cardState(queries);
  const changes = useMemo(
    () => (a.data === undefined || b.data === undefined ? null : errorGroupChanges(a.data, b.data)),
    [a.data, b.data],
  );
  return (
    <Card
      title={t('compare:errors.title')}
      caption={t('compare:errors.caption')}
      testId="compare-errors"
      state={state}
      error={firstError(queries)}
      onRetry={retryAll(queries)}
      skeleton="table"
    >
      {changes === null ? null : (
        <div className="compare-grid">
          <GroupList
            testId="compare-errors-new"
            title={t('compare:errors.new', { count: changes.appeared.length })}
            empty={t('compare:errors.noneNew')}
            rows={changes.appeared}
            appPath={appPath}
            onNavigate={onNavigate}
          />
          <GroupList
            testId="compare-errors-gone"
            title={t('compare:errors.gone', { count: changes.disappeared.length })}
            empty={t('compare:errors.noneGone')}
            rows={changes.disappeared}
            appPath={appPath}
            onNavigate={onNavigate}
          />
        </div>
      )}
    </Card>
  );
}

function GroupList({
  testId,
  title,
  empty,
  rows,
  appPath,
  onNavigate,
}: {
  readonly testId: string;
  readonly title: string;
  readonly empty: string;
  readonly rows: readonly ErrorGroup[];
  readonly appPath: (rest: string) => string;
  readonly onNavigate: (path: string) => void;
}) {
  const format = useFormat();
  const { t } = useTranslation(['compare', 'common']);
  const shown = rows.slice(0, ERROR_GROUPS_SHOWN);
  return (
    <div className="compare-groups" data-testid={testId} data-count={rows.length}>
      <h3 className="compare-groups__title">{title}</h3>
      {rows.length === 0 ? (
        <p className="compare-card__caption">{empty}</p>
      ) : (
        <ul className="compare-groups__list">
          {shown.map((row) => (
            <li key={row.group_id} data-testid={`${testId}-row`} data-group-id={row.group_id}>
              <SafeLink
                href={appPath(`stats/errors/${encodeURIComponent(row.group_id)}`)}
                onNavigate={onNavigate}
              >
                <SafeText value={row.error_class} mono />
              </SafeLink>
              <span className="compare-groups__count">{format.number(row.count)}</span>
            </li>
          ))}
          {rows.length > ERROR_GROUPS_SHOWN ? (
            <li className="compare-card__caption">
              {t('compare:errors.more', { count: rows.length - ERROR_GROUPS_SHOWN })}
            </li>
          ) : null}
        </ul>
      )}
    </div>
  );
}
