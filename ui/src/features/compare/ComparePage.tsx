// SPDX-License-Identifier: Apache-2.0
//
// Period comparison /apps/:appId/compare (docs/15 §9.16, F-U12, ADR-0010 C-266): the global range
// (base) against a comparison period (the same time yesterday, the same time last week, the hour
// before the last deploy, or a custom range; URL `cmp`, `cfrom`, `cto`). Shown under the docs/15
// §13.1 visual rules: it opens with "What changed" (the largest regressions and improvements of
// service p95 and error rate, SQL and external time, new and gone error groups; ADR-0010 C-271),
// then the neutral key figures of both periods with the change (arrow, sign, colour), the TPS, p95
// and error-rate series with the comparison laid over the base axis in grey dashes, the services
// table (count, p95, error rate of both periods and the changes, largest p95 change first), the
// SQL statements and external hosts whose time changed most, and the error groups that are new or
// gone. When the comparison period has no transaction, one notice says so (with the other
// periods) and the page shows the base period alone: no "No comparison data" in every figure, no
// change columns, no red arrows. Only existing query APIs, each asked once per period: the
// dashboard, the services, SQL, external host and error group lists, and the events (the last
// deploy). No server change.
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
import { metricColorToken } from '../../charts/metricColors';
import { TimeSeriesChart } from '../../charts/TimeSeriesChart';
import { Card } from '../../components/Card';
import { DataTable, type DataTableColumn } from '../../components/DataTable';
import { DeltaValue, type GoodDirection } from '../../components/DeltaValue';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { KpiValue } from '../../components/KpiValue';
import { LoadingState } from '../../components/LoadingState';
import { Notice } from '../../components/Notice';
import { PageHeader } from '../../components/PageHeader';
import { SafeLink } from '../../components/SafeLink';
import { SafeText } from '../../components/SafeText';
import { Segmented } from '../../components/Segmented';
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
import type { ColorToken } from '../../styles/tokens';
import {
  formatSignedPercent,
  formatSignedPoints,
  formatValue,
  parseDateTimeLocalValue,
  roundPointsChange,
  toDateTimeLocalValue,
  type ValueUnit,
} from '../../utils/format';
import { splitClassName, splitScheme } from '../stats/common/names';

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
  whatChanged,
  type ChangeItem,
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

/** A change in ratio points as text ("+0.89pp", "−0.10%p"): the unit comes from the locale. */
function pointsText(
  t: TFunction<['compare', 'common']>,
  difference: number,
  locale: string,
  signed = true,
): string {
  const value = formatSignedPoints(signed ? difference : Math.abs(difference), locale);
  return t('compare:points', { value: signed ? value : value.replace(/^\+/, '') });
}

/** An error-rate change in percentage points (the arrow and colour from the rounded value). */
function PointsDelta({
  value,
  'data-testid': testId,
}: {
  readonly value: number | null;
  readonly 'data-testid'?: string;
}) {
  const { t, i18n } = useTranslation(['compare', 'common']);
  const locale = i18n.resolvedLanguage ?? 'en';
  if (value === null) {
    return <DeltaValue value={null} goodWhen="down" data-testid={testId} />;
  }
  return (
    <DeltaValue
      value={roundPointsChange(value)}
      text={pointsText(t, value, locale)}
      goodWhen="down"
      mode="absolute"
      unit="ratio"
      data-testid={testId}
    />
  );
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
  // The comparison period has no transaction while the base has some: the page shows the base
  // period alone and says so once (review: "No comparison data" six times, red changes).
  const baseCount = a.dashboard.data?.tiles.count ?? 0;
  const noComparison =
    comparison !== null &&
    b.dashboard.data !== undefined &&
    !(b.dashboard.data.tiles.count > 0) &&
    a.dashboard.data !== undefined &&
    baseCount > 0;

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
  // The same period inside a sentence ("No data in the same time yesterday"): the preset's button
  // label is capitalised (round 3 review P2).
  const comparisonPhrase = t(`compare:presetInSentence.${state.cmp}`);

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
        <Card aria-label={t('compare:noDeploy.title')}>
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
                primary: true,
                'data-testid': 'compare-no-deploy-yesterday',
              },
            ]}
            data-testid="compare-no-deploy"
          />
        </Card>
      );
    } else {
      notice = (
        <Notice tone="info" data-testid="compare-custom-needed">
          {t('compare:customNeeded')}
        </Notice>
      );
    }
  }

  const otherPresets = COMPARE_PERIODS.filter(
    (value: ComparePeriod) => value !== state.cmp && value !== 'custom',
  );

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
      data-no-comparison={noComparison ? 'true' : undefined}
    >
      <PageHeader
        title={t('compare:title')}
        titleId="compare-title"
        description={t('compare:description')}
        actions={
          <Segmented<ComparePeriod>
            ariaLabel={t('compare:presetLabel')}
            value={state.cmp}
            options={COMPARE_PERIODS.map((value: ComparePeriod) => ({
              value,
              label: t(`compare:preset.${value}`),
              'data-testid': `compare-preset-${value}`,
            }))}
            onChange={(value) => {
              set({ cmp: value });
            }}
            data-testid="compare-preset"
          />
        }
      />
      <p className="compare-periods" data-testid="compare-periods">
        <span className="compare-legend compare-legend--base">
          <span className="compare-legend__swatch" aria-hidden="true" />
          <span className="compare-legend__name">{t('compare:base')}</span> {periodText(base)}
        </span>
        {comparison === null ? null : (
          <span className="compare-legend compare-legend--comparison">
            <span className="compare-legend__swatch" aria-hidden="true" />
            <span className="compare-legend__name">{comparisonName}</span> {periodText(comparison)}
          </span>
        )}
      </p>
      {state.cmp === 'custom' ? <CustomRange state={state} base={base} set={set} /> : null}
      {scaled ? (
        <Notice tone="info" data-testid="compare-scaled">
          {t('compare:scaled')}
        </Notice>
      ) : null}
      {noComparison ? (
        <Notice
          tone="warn"
          title={t('compare:noComparison.title', { name: comparisonPhrase })}
          actions={otherPresets.map((value) => (
            <button
              key={value}
              type="button"
              className="control-button"
              onClick={() => {
                set({ cmp: value });
              }}
              data-testid={`compare-no-comparison-${value}`}
            >
              {t(`compare:preset.${value}`)}
            </button>
          ))}
          data-testid="compare-no-comparison"
        >
          {t('compare:noComparison.text', { period: periodText(comparison) })}
        </Notice>
      ) : null}
      {notice}
      {comparison === null ? null : (
        <Body
          a={a}
          b={b}
          base={base}
          comparison={comparison}
          comparisonName={comparisonName}
          comparisonPhrase={comparisonPhrase}
          scale={scale}
          noComparison={noComparison}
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

/** The custom comparison range: start and end in the browser's time zone, then Compare. */
function CustomRange({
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
    <Card compact aria-label={t('compare:customTitle')} className="compare-custom-card">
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
        <span className="compare-custom__title">{t('compare:customTitle')}</span>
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
    </Card>
  );
}

type Periods = ReturnType<typeof usePeriod>;

function Body({
  a,
  b,
  base,
  comparison,
  comparisonName,
  comparisonPhrase,
  scale,
  noComparison,
  appPath,
  onNavigate,
  onWiden,
}: {
  readonly a: Periods;
  readonly b: Periods;
  readonly base: Period;
  readonly comparison: Period;
  readonly comparisonName: string;
  /** The comparison period inside a sentence (lower case in English). */
  readonly comparisonPhrase: string;
  readonly scale: number;
  readonly noComparison: boolean;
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
      <Card aria-label={t('compare:empty.title')}>
        <EmptyState
          title={t('compare:empty.title')}
          description={t('compare:empty.description')}
          onWidenRange={onWiden}
          data-testid="compare-empty"
        />
      </Card>
    );
  }
  return (
    <div className="compare-page__body" data-testid="compare-body" data-state={dashState}>
      {noComparison ? null : (
        <WhatChangedCard
          a={a}
          b={b}
          scale={scale}
          comparisonName={comparisonPhrase}
          appPath={appPath}
          onNavigate={onNavigate}
        />
      )}
      <CompareCard
        title={t('compare:kpi.title')}
        caption={
          noComparison
            ? t('compare:kpi.captionBase')
            : t('compare:kpi.caption', { name: comparisonPhrase })
        }
        testId="compare-kpis"
        state={dashState}
        error={firstError(dashboards)}
        onRetry={retryAll(dashboards)}
        skeleton="tiles"
      >
        {a.dashboard.data === undefined || b.dashboard.data === undefined ? null : (
          <Kpis
            base={a.dashboard.data}
            comparison={b.dashboard.data}
            scale={scale}
            withComparison={!noComparison}
          />
        )}
      </CompareCard>
      <CompareCard
        title={t('compare:trend.title')}
        caption={
          noComparison
            ? t('compare:trend.captionBase')
            : t('compare:trend.caption', { name: comparisonPhrase })
        }
        testId="compare-trends"
        state={dashState}
        error={firstError(dashboards)}
        onRetry={retryAll(dashboards)}
        skeleton="chart"
      >
        {a.dashboard.data === undefined || b.dashboard.data === undefined ? null : (
          <Trends
            base={a.dashboard.data}
            comparison={noComparison ? null : b.dashboard.data}
            basePeriod={base}
            comparisonPeriod={comparison}
            comparisonName={comparisonName}
          />
        )}
      </CompareCard>
      <ServicesCard
        a={a}
        b={b}
        scale={scale}
        noComparison={noComparison}
        appPath={appPath}
        onNavigate={onNavigate}
      />
      {/* The SQL list (ten statements) on the left; the external hosts (often a few) and the
          error groups stacked on the right, so neither column is half empty (round 4 review). */}
      <div className="compare-grid">
        <TopChangesCard
          kind="sql"
          a={a.sql}
          b={b.sql}
          scale={scale}
          noComparison={noComparison}
          appPath={appPath}
          onNavigate={onNavigate}
        />
        <div className="compare-stack">
          <TopChangesCard
            kind="external"
            a={a.external}
            b={b.external}
            scale={scale}
            noComparison={noComparison}
            appPath={appPath}
            onNavigate={onNavigate}
          />
          <ErrorGroupsCard
            a={a.errors}
            b={b.errors}
            noComparison={noComparison}
            appPath={appPath}
            onNavigate={onNavigate}
          />
        </div>
      </div>
    </div>
  );
}

/**
 * The shared Card with the page's loading, error and ready states; the wrapper carries the card's
 * test id and state (`data-state`) for the tests and stretches the card in a grid row.
 */
function CompareCard({
  title,
  caption,
  testId,
  state,
  error,
  onRetry,
  skeleton,
  children,
  actions,
  flush,
}: {
  readonly title: string;
  readonly caption?: string;
  readonly testId: string;
  readonly state: 'loading' | 'error' | 'ready';
  readonly error: unknown;
  readonly onRetry: () => void;
  readonly skeleton: 'tiles' | 'chart' | 'table';
  readonly children: ReactNode;
  /** The card header's right side (a table's row count and Columns button). */
  readonly actions?: ReactNode;
  /** The body edge to edge (a table). */
  readonly flush?: boolean;
}) {
  return (
    <div className="compare-slot" data-testid={testId} data-state={state}>
      <Card
        title={title}
        description={caption}
        id={testId}
        actions={actions}
        flush={flush === true && state === 'ready'}
      >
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
      </Card>
    </div>
  );
}

/** Both lists of a part, or undefined while either is missing (not loaded or failed). */
function pairOf<Row>(
  base: Row[] | undefined,
  comparison: Row[] | undefined,
): { readonly base: Row[]; readonly comparison: Row[] } | undefined {
  return base === undefined || comparison === undefined ? undefined : { base, comparison };
}

/** The detail path of a "What changed" item. */
function changePath(item: ChangeItem): string {
  const key = encodeURIComponent(item.key);
  switch (item.kind) {
    case 'service_p95':
    case 'service_errors':
      return `stats/services/${key}`;
    case 'sql_time':
      return `stats/sql/${key}`;
    case 'external_time':
      return `stats/external/${key}`;
    case 'new_error':
    case 'gone_error':
      return `stats/errors/${key}`;
  }
}

/** The subject group of an item for its small label ("Service", "SQL", "External host", "Error"). */
function subjectOf(item: ChangeItem): 'service' | 'sql' | 'external' | 'error' {
  switch (item.kind) {
    case 'service_p95':
    case 'service_errors':
      return 'service';
    case 'sql_time':
      return 'sql';
    case 'external_time':
      return 'external';
    case 'new_error':
    case 'gone_error':
      return 'error';
  }
}

/** The arrow of a "What changed" item (its words say the direction too). */
const DIRECTION_ARROW = { worse: '▲', better: '▼' } as const;

/** A relative change without its sign ("13%"), clamped at ">999%". */
function percentWithoutSign(change: number, locale: string): string {
  if (Math.abs(change) > 9.99) {
    return '>999%';
  }
  const text = formatSignedPercent(Math.abs(change), locale);
  return text.startsWith('+') ? text.slice(1) : text;
}

function WhatChangedCard({
  a,
  b,
  scale,
  comparisonName,
  appPath,
  onNavigate,
}: {
  readonly a: Periods;
  readonly b: Periods;
  readonly scale: number;
  readonly comparisonName: string;
  readonly appPath: (rest: string) => string;
  readonly onNavigate: (path: string) => void;
}) {
  const { t } = useTranslation(['compare', 'common']);
  const queries = [
    a.services,
    b.services,
    a.sql,
    b.sql,
    a.external,
    b.external,
    a.errors,
    b.errors,
  ] as const;
  const result = useMemo(
    () =>
      whatChanged({
        services: pairOf(a.services.data, b.services.data),
        sql: pairOf(a.sql.data, b.sql.data),
        external: pairOf(a.external.data, b.external.data),
        errors: pairOf(a.errors.data, b.errors.data),
        scale,
      }),
    [
      a.services.data,
      b.services.data,
      a.sql.data,
      b.sql.data,
      a.external.data,
      b.external.data,
      a.errors.data,
      b.errors.data,
      scale,
    ],
  );
  // Built from the lists that loaded: a failed list leaves its kind out (its own card shows the
  // error with a retry); only when none loaded is this card an error.
  const pending = queries.some((q) => q.data === undefined && !q.isError);
  const none =
    pairOf(a.services.data, b.services.data) === undefined &&
    pairOf(a.sql.data, b.sql.data) === undefined &&
    pairOf(a.external.data, b.external.data) === undefined &&
    pairOf(a.errors.data, b.errors.data) === undefined;
  const state = pending ? 'loading' : none ? 'error' : 'ready';
  return (
    <CompareCard
      title={t('compare:what.title')}
      caption={t('compare:what.caption', { name: comparisonName })}
      testId="compare-what-changed"
      state={state}
      error={firstError(queries)}
      onRetry={retryAll(queries)}
      skeleton="table"
    >
      {result.worse.length === 0 && result.better.length === 0 ? (
        <EmptyState
          compact
          title={t('compare:what.none')}
          description={t('compare:what.noneHint')}
          data-testid="compare-what-changed-none"
        />
      ) : (
        <div className="compare-what">
          <ChangeColumn
            direction="worse"
            items={result.worse}
            appPath={appPath}
            onNavigate={onNavigate}
          />
          <ChangeColumn
            direction="better"
            items={result.better}
            appPath={appPath}
            onNavigate={onNavigate}
          />
        </div>
      )}
    </CompareCard>
  );
}

function ChangeColumn({
  direction,
  items,
  appPath,
  onNavigate,
}: {
  readonly direction: 'worse' | 'better';
  readonly items: readonly ChangeItem[];
  readonly appPath: (rest: string) => string;
  readonly onNavigate: (path: string) => void;
}) {
  const { t } = useTranslation(['compare', 'common']);
  return (
    <div
      className="compare-what__column"
      data-direction={direction}
      data-testid={`compare-what-${direction}`}
      data-count={items.length}
    >
      <h3 className="compare-what__title">{t(`compare:what.${direction}`)}</h3>
      {items.length === 0 ? (
        <p className="compare-muted">{t(`compare:what.${direction}None`)}</p>
      ) : (
        <ul className="compare-what__list">
          {items.map((item) => (
            <WhatItem
              key={`${item.kind}:${item.key}`}
              item={item}
              href={appPath(changePath(item))}
              onNavigate={onNavigate}
            />
          ))}
        </ul>
      )}
    </div>
  );
}

function WhatItem({
  item,
  href,
  onNavigate,
}: {
  readonly item: ChangeItem;
  readonly href: string;
  readonly onNavigate: (path: string) => void;
}) {
  const { t, i18n } = useTranslation(['compare', 'common']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const value = (v: number | null, unit: ValueUnit): string =>
    v === null ? '—' : formatValue(v, unit, locale);
  let phrase: string;
  let figures: string;
  switch (item.kind) {
    case 'service_p95':
      phrase = t(`compare:what.phrase.p95_${item.direction}`, {
        change: percentWithoutSign(item.change, locale),
      });
      figures = t('compare:what.fromTo', {
        from: value(item.comparison, 'ms'),
        to: value(item.base, 'ms'),
      });
      break;
    case 'service_errors':
      phrase = t(`compare:what.phrase.errors_${item.direction}`, {
        change: pointsText(t, item.change, locale, false),
      });
      figures = t('compare:what.fromTo', {
        from: value(item.comparison, 'ratio'),
        to: value(item.base, 'ratio'),
      });
      break;
    case 'sql_time':
    case 'external_time':
      phrase = t(
        `compare:what.phrase.${item.kind === 'sql_time' ? 'sql' : 'external'}_${item.direction}`,
        { change: percentWithoutSign(item.change, locale) },
      );
      figures = t('compare:what.fromTo', {
        from: value(item.comparison, 'ms'),
        to: value(item.base, 'ms'),
      });
      break;
    case 'new_error':
      phrase = t('compare:what.phrase.newError');
      figures = t('compare:what.occurrences', { count: item.base ?? 0 });
      break;
    case 'gone_error':
      phrase = t('compare:what.phrase.goneError');
      figures = t('compare:what.occurrencesBefore', { count: item.comparison ?? 0 });
      break;
  }
  return (
    <li
      className="compare-what__item"
      data-testid="compare-change-item"
      data-kind={item.kind}
      data-direction={item.direction}
      data-key={item.key}
    >
      <div className="compare-what__line">
        <span className="compare-what__phrase" data-direction={item.direction}>
          <span className="compare-what__arrow" aria-hidden="true">
            {DIRECTION_ARROW[item.direction]}
          </span>
          {phrase}
        </span>
        <span className="compare-what__figures">{figures}</span>
      </div>
      <div className="compare-what__subject">
        <span className="compare-what__kind">{t(`compare:what.kind.${subjectOf(item)}`)}</span>
        <SafeLink href={href} onNavigate={onNavigate} className="compare-what__name">
          <SafeText value={item.name} mono />
        </SafeLink>
      </div>
    </li>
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
  withComparison,
}: {
  readonly base: Dashboard;
  readonly comparison: Dashboard;
  readonly scale: number;
  readonly withComparison: boolean;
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
              <KpiValue value={x} unit={kpi.unit} />
            </dd>
            {withComparison ? (
              <>
                <dd className="compare-kpi__change">
                  {kpi.key === 'error_rate' ? (
                    <PointsDelta value={change} data-testid={`compare-kpi-change-${kpi.key}`} />
                  ) : (
                    <DeltaValue
                      value={change}
                      goodWhen={kpi.goodWhen}
                      mode={kpi.mode}
                      unit={kpi.unit}
                      data-testid={`compare-kpi-change-${kpi.key}`}
                    />
                  )}
                </dd>
                <dd className="compare-kpi__other">
                  {t('compare:kpi.versus')} <ValueText value={y} unit={kpi.unit} />
                </dd>
              </>
            ) : null}
          </div>
        );
      })}
    </dl>
  );
}

/**
 * Grey for the comparison period (docs/15 §9.16, §13.1 baselines). Tokens, not colour values: the
 * chart resolves them when it draws, so a theme recolours the canvas (ADR-0010 C-271 (1)).
 */
const COMPARISON_TOKEN: ColorToken = 'color-text-muted';

function Trends({
  base,
  comparison,
  basePeriod,
  comparisonPeriod,
  comparisonName,
}: {
  readonly base: Dashboard;
  /** null: the comparison period has no data, so no grey line. */
  readonly comparison: Dashboard | null;
  readonly basePeriod: Period;
  readonly comparisonPeriod: Period;
  readonly comparisonName: string;
}) {
  const { t } = useTranslation(['compare', 'common']);
  const ts = useMemo(() => toEpoch(base.series.ts), [base.series.ts]);
  const comparisonTsKey = comparison?.series.ts;
  const comparisonTs = useMemo(
    () => (comparisonTsKey === undefined ? [] : toEpoch(comparisonTsKey)),
    [comparisonTsKey],
  );
  const charts: readonly {
    readonly key: 'tps' | 'p95_ms' | 'error_rate';
    readonly unit: ValueUnit;
    readonly color: ColorToken;
  }[] = [
    { key: 'tps', unit: 'rate', color: metricColorToken('tps') },
    { key: 'p95_ms', unit: 'ms', color: metricColorToken('p95') },
    { key: 'error_rate', unit: 'ratio', color: metricColorToken('error_rate') },
  ];
  return (
    <div className="compare-trends">
      {charts.map((chart) => {
        const label = t(`compare:kpi.${chart.key}`);
        const aligned =
          comparison === null
            ? null
            : alignByOffset(
                ts,
                basePeriod.from,
                comparisonTs,
                comparison.series[chart.key],
                comparisonPeriod.from,
              );
        // Each small chart says what it shows (audit A-05: three untitled charts read only by
        // their axis unit).
        return (
          <section
            key={chart.key}
            className="compare-trend"
            aria-labelledby={`compare-trend-${chart.key}`}
          >
            <h3 id={`compare-trend-${chart.key}`} className="compare-trend__title">
              {label}
            </h3>
            <TimeSeriesChart
              title={label}
              ts={ts}
              range={basePeriod}
              series={[
                {
                  key: chart.key,
                  label,
                  unit: chart.unit,
                  values: base.series[chart.key],
                  colorToken: chart.color,
                },
              ]}
              baseline={
                aligned === null
                  ? undefined
                  : {
                      offset: '1d',
                      label: comparisonName,
                      colorToken: COMPARISON_TOKEN,
                      values: { [chart.key]: aligned },
                    }
              }
              height={160}
              syncKey="compare"
              data-testid={`compare-chart-${chart.key}`}
            />
          </section>
        );
      })}
    </div>
  );
}

function ServicesCard({
  a,
  b,
  scale,
  noComparison,
  appPath,
  onNavigate,
}: {
  readonly a: Periods;
  readonly b: Periods;
  readonly scale: number;
  readonly noComparison: boolean;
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
  // Nothing in the comparison period: no change columns, no second values, no "New" on every
  // row. The page notice says it when the whole period is empty; else the table says it once.
  const withComparison = (b.services.data?.length ?? 0) > 0;
  const columns = useMemo(
    () => serviceColumns(t, appPath, onNavigate, withComparison),
    [t, appPath, onNavigate, withComparison],
  );
  // The table's row count and Columns button sit in the card header, not on a line of their own
  // (round 3 review P2).
  const [tools, setTools] = useState<HTMLElement | null>(null);
  return (
    <CompareCard
      title={t('compare:services.title')}
      caption={withComparison ? t('compare:services.caption') : t('compare:services.captionBase')}
      testId="compare-services"
      state={state}
      error={firstError(queries)}
      onRetry={retryAll(queries)}
      skeleton="table"
      flush={rows.length > 0}
      actions={<span ref={setTools} className="compare-card-tools" />}
    >
      {rows.length === 0 ? (
        <EmptyState
          compact
          title={t('compare:services.empty')}
          data-testid="compare-services-empty"
        />
      ) : (
        <DataTable
          tableId="compare-services"
          caption={t('compare:services.title')}
          columns={columns}
          rows={rows}
          rowKey={(row) => row.key}
          dataComplete
          toolbarTarget={tools}
          rowAttributes={(row) => ({ 'data-service-id': row.key })}
          toolbar={
            withComparison || noComparison ? undefined : (
              <span className="data-table__note" data-testid="compare-services-no-comparison">
                {t('compare:services.noComparison')}
              </span>
            )
          }
        />
      )}
    </CompareCard>
  );
}

function pairValue(
  value: number | null | undefined,
  other: number | null | undefined,
  unit: ValueUnit,
  withOther = true,
): ReactNode {
  return (
    <span className="compare-pair">
      <ValueText value={value} unit={unit} />
      {withOther ? (
        <span className="compare-pair__other">
          <ValueText value={other} unit={unit} />
        </span>
      ) : null}
    </span>
  );
}

function serviceColumns(
  t: TFunction<['compare', 'common']>,
  appPath: (rest: string) => string,
  onNavigate: (path: string) => void,
  withComparison: boolean,
): DataTableColumn<ServiceChange>[] {
  const columns: DataTableColumn<ServiceChange>[] = [
    {
      id: 'service',
      header: t('compare:services.service'),
      value: (row) => row.base?.service ?? row.comparison?.service ?? null,
      mono: true,
      sortable: false,
      hideable: false,
      width: 200,
      grow: 1,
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
          ) : row.comparison === null && withComparison ? (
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
      kind: 'count',
      sortable: false,
      width: 112,
      render: (row) => pairValue(row.base?.count, row.comparison?.count, 'count', withComparison),
    },
    {
      id: 'count_change',
      header: t('compare:services.countChange'),
      value: (row) => row.countChange,
      kind: 'ratio',
      sortable: false,
      width: 112,
      render: (row) => <DeltaValue value={row.countChange} goodWhen="neutral" />,
    },
    {
      id: 'p95_ms',
      header: t('compare:services.p95'),
      value: (row) => row.base?.p95_ms ?? null,
      kind: 'ms',
      sortable: false,
      width: 112,
      render: (row) => pairValue(row.base?.p95_ms, row.comparison?.p95_ms, 'ms', withComparison),
    },
    {
      id: 'p95_change',
      header: t('compare:services.p95Change'),
      value: (row) => row.p95Change,
      kind: 'ms',
      sortable: false,
      width: 120,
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
      kind: 'ratio',
      sortable: false,
      width: 112,
      render: (row) =>
        pairValue(row.base?.error_rate, row.comparison?.error_rate, 'ratio', withComparison),
    },
    {
      id: 'error_rate_change',
      header: t('compare:services.errorRateChange'),
      value: (row) => row.errorRateChange,
      kind: 'ratio',
      sortable: false,
      width: 136,
      render: (row) => <PointsDelta value={row.errorRateChange} />,
    },
  ];
  return withComparison ? columns : columns.filter((column) => !column.id.endsWith('_change'));
}

function TopChangesCard<Row extends SqlStats | ExternalStats>({
  kind,
  a,
  b,
  scale,
  noComparison,
  appPath,
  onNavigate,
}: {
  readonly kind: 'sql' | 'external';
  readonly a: PartQuery<Row[]>;
  readonly b: PartQuery<Row[]>;
  readonly scale: number;
  readonly noComparison: boolean;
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
  // The comparison period has none of these (or no data at all): the base period's largest time
  // spenders, with their figures only (no change, no red arrows).
  const withComparison = !noComparison && (b.data?.length ?? 0) > 0;
  return (
    <CompareCard
      title={withComparison ? t(`compare:${kind}.title`) : t(`compare:${kind}.titleBase`)}
      caption={withComparison ? t(`compare:${kind}.caption`) : t(`compare:${kind}.captionBase`)}
      testId={`compare-${kind}`}
      state={state}
      error={firstError(queries)}
      onRetry={retryAll(queries)}
      skeleton="table"
    >
      {rows.length === 0 ? (
        <EmptyState
          compact
          title={t(`compare:${kind}.empty`)}
          data-testid={`compare-${kind}-empty`}
        />
      ) : (
        <ol className="compare-changes">
          {rows.map((row) => (
            <ChangeRow
              key={row.key}
              kind={kind}
              row={row}
              withComparison={withComparison}
              href={appPath(
                `stats/${kind === 'sql' ? 'sql' : 'external'}/${encodeURIComponent(row.key)}`,
              )}
              onNavigate={onNavigate}
            />
          ))}
        </ol>
      )}
    </CompareCard>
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

/** A figure of one row with the comparison period's value after it ("94,559 vs 90,120"). */
function InlinePair({
  value,
  other,
  unit,
  withOther,
}: {
  readonly value: number | null | undefined;
  readonly other: number | null | undefined;
  readonly unit: ValueUnit;
  readonly withOther: boolean;
}) {
  const { t } = useTranslation(['compare', 'common']);
  return (
    <span className="compare-inline">
      <ValueText value={value} unit={unit} />
      {withOther && other !== null && other !== undefined ? (
        <span className="compare-inline__other">
          {t('compare:kpi.versus')} <ValueText value={other} unit={unit} />
        </span>
      ) : null}
    </span>
  );
}

function ChangeRow<Row extends SqlStats | ExternalStats>({
  kind,
  row,
  withComparison,
  href,
  onNavigate,
}: {
  readonly kind: 'sql' | 'external';
  readonly row: TimeChange<Row>;
  readonly withComparison: boolean;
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
        {kind === 'external' && name !== null ? (
          // The host first, its scheme as a muted prefix (round 3 review P1 2).
          <span className="compare-host">
            {splitScheme(name).scheme === null ? null : (
              <SafeText
                value={splitScheme(name).scheme}
                mono
                peek={false}
                className="compare-host__scheme"
              />
            )}
            <SafeLink href={href} onNavigate={onNavigate}>
              <SafeText value={splitScheme(name).rest} mono />
            </SafeLink>
          </span>
        ) : (
          <SafeLink href={href} onNavigate={onNavigate}>
            <SafeText value={name} mono />
          </SafeLink>
        )}
        {!withComparison ? null : row.base === null ? (
          <span className="compare-tag">{t('compare:services.gone')}</span>
        ) : row.comparison === null ? (
          <span className="compare-tag">{t('compare:services.new')}</span>
        ) : null}
      </div>
      <div className="compare-change__figures">
        <span>
          <span className="compare-change__label">
            {withComparison ? t('compare:changes.timeChange') : t('compare:changes.time')}
          </span>{' '}
          {withComparison ? (
            <DeltaValue
              value={row.timeChange}
              goodWhen="down"
              mode="absolute"
              unit="ms"
              data-testid={`compare-${kind}-time-change`}
            />
          ) : (
            <ValueText value={row.base?.sum_ms} unit="ms" />
          )}
        </span>
        <span>
          <span className="compare-change__label">{t('compare:changes.count')}</span>{' '}
          <InlinePair
            value={row.base?.count}
            other={row.comparison?.count}
            unit="count"
            withOther={withComparison}
          />
        </span>
        <span>
          <span className="compare-change__label">{t('compare:changes.p95')}</span>{' '}
          <InlinePair
            value={row.base?.p95_ms}
            other={row.comparison?.p95_ms}
            unit="ms"
            withOther={withComparison}
          />
        </span>
      </div>
    </li>
  );
}

function ErrorGroupsCard({
  a,
  b,
  noComparison,
  appPath,
  onNavigate,
}: {
  readonly a: PartQuery<ErrorGroup[]>;
  readonly b: PartQuery<ErrorGroup[]>;
  readonly noComparison: boolean;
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
    <CompareCard
      title={t('compare:errors.title')}
      caption={noComparison ? t('compare:errors.captionBase') : t('compare:errors.caption')}
      testId="compare-errors"
      state={state}
      error={firstError(queries)}
      onRetry={retryAll(queries)}
      skeleton="table"
    >
      {changes === null || a.data === undefined ? null : noComparison ? (
        <GroupList
          testId="compare-errors-base"
          title={t('compare:errors.inBase', { count: a.data.length })}
          empty={t('compare:errors.noneInBase')}
          rows={a.data}
          appPath={appPath}
          onNavigate={onNavigate}
        />
      ) : (
        <div className="compare-grid compare-grid--plain">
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
    </CompareCard>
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
  const top = shown.reduce((max, row) => Math.max(max, row.count), 0);
  // A table of two columns (round 3 review P2): the class (simple name first, package muted) and
  // its count right after a share bar, so the count is read next to its name at any width.
  return (
    <div className="compare-groups" data-testid={testId} data-count={rows.length}>
      <h3 className="compare-groups__title">{title}</h3>
      {rows.length === 0 ? (
        <p className="compare-muted">{empty}</p>
      ) : (
        <ul className="compare-groups__list">
          {shown.map((row) => {
            const { simple, pkg } =
              row.error_class === null
                ? { simple: null, pkg: null }
                : splitClassName(row.error_class);
            return (
              <li
                key={row.group_id}
                className="compare-group"
                data-testid={`${testId}-row`}
                data-group-id={row.group_id}
              >
                <span className="compare-group__name">
                  <SafeLink
                    href={appPath(`stats/errors/${encodeURIComponent(row.group_id)}`)}
                    onNavigate={onNavigate}
                  >
                    <SafeText value={simple} mono />
                  </SafeLink>
                  {pkg === null ? null : (
                    <SafeText value={pkg} mono className="compare-group__pkg" />
                  )}
                </span>
                <span className="compare-group__bar" aria-hidden="true">
                  <span
                    className="compare-group__fill"
                    style={{ width: `${String(top > 0 ? (row.count / top) * 100 : 0)}%` }}
                  />
                </span>
                <span className="compare-groups__count">{format.number(row.count)}</span>
              </li>
            );
          })}
          {rows.length > ERROR_GROUPS_SHOWN ? (
            <li className="compare-muted">
              {t('compare:errors.more', { count: rows.length - ERROR_GROUPS_SHOWN })}
            </li>
          ) : null}
        </ul>
      )}
    </div>
  );
}
