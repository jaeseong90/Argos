// SPDX-License-Identifier: Apache-2.0
//
// One normalized query of a database `/databases/:entityId/queries/:signature` (docs/21 §8 (3),
// ADR-0011 C-306): the masked normalized SQL (CodeBlock, text only), its totals over the global
// range and its share of the database's statement time ("this query against the rest"), charts of
// calls, latency, rows and share, the split by database and user, its plans (cost, cost against
// the cheapest, samples, first and last seen; the picked plan's node tree, `plan=` in the URL),
// the activity samples that ran it (wait, elapsed, user; each opens its sample; the newest 24 hours
// of the range at most) and the services that call it, linked to their SQL statistics in APM. The
// Other row (signature 0) has no page.
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useParams } from 'react-router';

import { useDatabase } from '../../../api/databases';
import {
  getDbmPlan,
  getDbmQuery,
  getDbmQuerySamples,
  useDbmRead,
  type DbmQueryDetail,
  type DbmRange,
  type DbmSample,
} from '../../../api/dbm';
import { untrusted } from '../../../api/untrusted';
import { TimeSeriesChart } from '../../../charts/TimeSeriesChart';
import { Card } from '../../../components/Card';
import { CodeBlock } from '../../../components/CodeBlock';
import { CopyValueButton } from '../../../components/CopyValueButton';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { EmptyState } from '../../../components/EmptyState';
import { NavIcon } from '../../../components/NavIcon';
import { Notice } from '../../../components/Notice';
import { PageHeader } from '../../../components/PageHeader';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { useFormat } from '../../../i18n/format';
import { hrefWithState, useEntityId } from '../../../routes/navigation';
import { DatabaseQueryQ, QUERY_SIGNATURE_PATTERN } from '../../../state/urlState';
import { useTimeRange } from '../../../state/useTimeRange';
import { useUrlState } from '../../../state/useUrlState';
import { QueryBlockingHistory, QueryPlanCompare } from '../analysis/DetailBlocks';
import {
  alignPrevious,
  COMPARE_OFFSET_MS,
  COMPARE_PERIODS,
  previousRange,
  type ComparePeriod,
} from '../area/previousPeriod';

import { engineValues, planViewOf, sessionWaitGroup, textOrNull } from './adapters';
import { AlertNote, ClampNote, Kpi, ReadState } from './parts';
import { databaseQueryPath, databaseSamplePath, withParam } from './paths';
import { PlanTreeView } from './PlanTreeView';
import {
  engineColumns,
  engineColumnUnit,
  engineColumnValue,
  OTHER_SIGNATURE,
} from './queryMetrics';
import { PlanList } from './QueryTabs';
import { parseSessionState } from './sessions';

import '../area/area.css';
import '../databases.css';
import './dbm.css';

/** A figure or the missing dash. */
function fig(value: number | null | undefined, show: (v: number) => string): string {
  return value === null || value === undefined ? '—' : show(value);
}

export function DatabaseQueryPage() {
  const { t } = useTranslation(['common', 'dbm']);
  const entityId = useEntityId();
  const params = useParams();
  const raw = params.signature ?? '';
  const signature = QUERY_SIGNATURE_PATTERN.test(raw) && raw !== OTHER_SIGNATURE ? raw : null;
  const { state, set } = useUrlState(DatabaseQueryQ);
  const time = useTimeRange();
  const range = time.queryRange;
  const database = useDatabase(entityId);
  const dbHref = entityId === null ? '/databases' : hrefWithState(`/databases/${entityId}`, state);
  const detail = useDbmRead(
    entityId,
    'query',
    { signature: signature ?? '', from: String(range.from), to: String(range.to) },
    (id, signal) => getDbmQuery(id, signature ?? '', range, signal),
    { enabled: signature !== null },
  );
  const notFound = entityId === null || signature === null;
  return (
    <section
      className="database"
      aria-labelledby="dbm-query-title"
      data-testid="dbm-query-page"
      data-signature={signature ?? undefined}
    >
      <Link
        className="db-back"
        to={withParam(dbHref, 'tab', 'queries')}
        data-testid="dbm-query-back"
      >
        <span className="db-back__icon" aria-hidden="true">
          <NavIcon name="arrow-left" />
        </span>
        {database.data === undefined ? (
          t('dbm:query.back')
        ) : (
          <SafeText value={database.data.name} />
        )}
      </Link>
      <AlertNote alertId={state.alert} />
      {notFound ? (
        <>
          <h1 id="dbm-query-title" className="visually-hidden">
            {t('dbm:query.notFound')}
          </h1>
          <EmptyState
            title={t('dbm:query.notFound')}
            description={t('dbm:query.notFoundHint')}
            data-testid="dbm-query-not-found"
          />
        </>
      ) : (
        <ReadState query={detail} variant="block" data-testid="dbm-query">
          {() =>
            detail.data === undefined ? null : (
              <QueryDetailView
                entityId={entityId}
                detail={detail.data.data}
                range={range}
                vendor={database.data?.vendor ?? 'other'}
                planSignature={state.plan ?? null}
                onPlanChange={(plan) => {
                  set({ plan });
                }}
                compare={state.cmp}
                onCompareChange={(cmp) => {
                  set({ cmp }, { replace: true });
                }}
                sampleHref={(sample) =>
                  withParam(
                    hrefWithState(databaseSamplePath(entityId, sample.session_id), state),
                    'ts',
                    String(sample.ts),
                  )
                }
                queryHref={(sig) => hrefWithState(databaseQueryPath(entityId, sig), state)}
                sessionHref={(sessionId, ts) =>
                  withParam(
                    hrefWithState(databaseSamplePath(entityId, sessionId), state),
                    'ts',
                    String(ts),
                  )
                }
              />
            )
          }
        </ReadState>
      )}
    </section>
  );
}

function QueryDetailView({
  entityId,
  detail,
  range,
  vendor,
  planSignature,
  onPlanChange,
  sampleHref,
  compare = 'none',
  onCompareChange,
  queryHref,
  sessionHref,
}: {
  readonly entityId: string;
  readonly detail: DbmQueryDetail;
  readonly range: DbmRange;
  readonly vendor: Parameters<typeof engineColumns>[0];
  readonly planSignature: string | null;
  readonly onPlanChange: (plan: string) => void;
  readonly sampleHref: (sample: DbmSample) => string;
  /** The previous-period comparison line (docs/26 §2.3, ADR-0011 C-326; URL `cmp`). */
  readonly compare?: ComparePeriod;
  readonly onCompareChange?: (compare: ComparePeriod) => void;
  /** Another query's page and a session sample's page (the blocking history, docs/26 §2.3). */
  readonly queryHref?: (signature: string) => string;
  readonly sessionHref?: (sessionId: string, ts: number) => string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const totals = detail.totals;
  const engine = engineValues(totals.columns);
  const shownEngine = engineColumns(vendor).filter(
    (c) => engine[c] !== undefined && engine[c] !== null,
  );
  const chosenPlan = planSignature ?? detail.plans[0]?.plan_signature ?? null;
  const plan = useDbmRead(
    entityId,
    'plan',
    { plan: chosenPlan ?? '', signature: detail.signature },
    (id, signal) => getDbmPlan(id, chosenPlan ?? '', detail.signature, signal),
    { enabled: chosenPlan !== null },
  );
  const view = useMemo(
    () => (plan.data === undefined ? null : planViewOf(plan.data.data)),
    [plan.data],
  );
  const samples = useDbmRead(
    entityId,
    'samples',
    { signature: detail.signature, from: String(range.from), to: String(range.to) },
    (id, signal) => getDbmQuerySamples(id, detail.signature, range, signal),
  );
  const series = detail.series;
  // The same query at the same time yesterday or last week, moved onto this range's buckets.
  const prevRange = previousRange(range, compare);
  const previous = useDbmRead(
    entityId,
    'query',
    {
      signature: detail.signature,
      from: String(prevRange?.from ?? 0),
      to: String(prevRange?.to ?? 0),
    },
    (id, signal) => getDbmQuery(id, detail.signature, prevRange ?? range, signal),
    { enabled: prevRange !== null },
  );
  const prevData = prevRange === null ? undefined : previous.data?.data;
  const prevLabel = compare === 'none' ? '' : t(`dbm:overview.compare.${compare}`);
  const prevSeries = (
    key: string,
    label: string,
    unit: 'count' | 'ms',
    pick: (d: DbmQueryDetail) => readonly (number | null)[],
  ) =>
    prevData === undefined || compare === 'none'
      ? []
      : [
          {
            key: `${key}-prev`,
            label: t('dbm:overview.compare.series', { name: label, period: prevLabel }),
            unit,
            values: alignPrevious(
              detail.buckets,
              prevData.buckets,
              pick(prevData),
              COMPARE_OFFSET_MS[compare],
            ),
            colorToken: 'series-8' as const,
            dash: true,
          },
        ];
  const sampleColumns: DataTableColumn<DbmSample>[] = [
    {
      id: 'ts',
      header: t('dbm:samples.time'),
      value: (s) => s.ts,
      kind: 'datetime',
      render: (s) => (
        <Link to={sampleHref(s)} data-testid="dbm-sample-link">
          {format.dateTime(s.ts)}
        </Link>
      ),
    },
    {
      id: 'session',
      header: t('dbm:activity.session'),
      value: (s) => s.session_id,
      width: 90,
      render: (s) => <SafeText value={s.session_id} mono />,
    },
    {
      id: 'state',
      header: t('dbm:activity.state'),
      value: (s) => s.state,
      width: 130,
      render: (s) => t(`dbm:sessionState.${parseSessionState(s.state)}`),
    },
    {
      id: 'wait',
      header: t('dbm:activity.wait'),
      value: (s) => textOrNull(s.wait_event) ?? s.wait_group,
      width: 170,
      render: (s) => {
        // No wait reported: on CPU when the session was running a statement.
        const g = sessionWaitGroup(s.wait_group) ?? (s.state === 'active' ? 'cpu' : null);
        const event = textOrNull(s.wait_event);
        return (
          <span className="dbm-legend-item" data-group={g ?? undefined}>
            {g !== null && <span className={`dbm-swatch dbm-wait-bg--${g}`} aria-hidden="true" />}
            {event !== null ? (
              <SafeText value={event} mono />
            ) : g === null ? (
              '—'
            ) : (
              t(`dbm:waitGroup.${g}`)
            )}
          </span>
        );
      },
    },
    {
      id: 'elapsed',
      header: t('dbm:activity.duration'),
      value: (s) => s.statement_elapsed_ms,
      kind: 'ms',
      align: 'end',
    },
    {
      id: 'tx',
      header: t('dbm:activity.transaction'),
      value: (s) => s.transaction_elapsed_ms,
      kind: 'ms',
      align: 'end',
    },
    {
      id: 'user',
      header: t('dbm:activity.user'),
      value: (s) => s.user,
      width: 110,
      render: (s) => {
        const user = textOrNull(s.user);
        return user === null ? '—' : <SafeText value={user} />;
      },
    },
    {
      id: 'application',
      header: t('dbm:activity.application'),
      value: (s) => s.application,
      width: 140,
      render: (s) => {
        const application = textOrNull(s.application);
        return application === null ? '—' : <SafeText value={application} maxLines={1} />;
      },
    },
    {
      id: 'blocked',
      header: t('dbm:samples.blockedBy'),
      value: (s) => s.blocked_by.join(','),
      width: 110,
      render: (s) =>
        s.blocked_by.length === 0 ? (
          '—'
        ) : (
          <SafeText value={untrusted(s.blocked_by.join(', '))} mono />
        ),
    },
  ];
  return (
    <div className="dbm-panel" data-testid="dbm-query-detail">
      <PageHeader
        title={t('dbm:query.title', { signature: detail.signature })}
        titleId="dbm-query-title"
        meta={
          <>
            {detail.command !== null && <span className="pill">{detail.command}</span>}
            {detail.procedure !== null && (
              <span className="pill" data-testid="dbm-query-procedure">
                <SafeText value={detail.procedure} mono />
              </span>
            )}
            <CopyValueButton value={detail.signature} label={t('dbm:query.copySignature')} />
          </>
        }
      />
      {detail.text === null ? (
        <p className="dbm-muted">{t('dbm:query.textUnknown')}</p>
      ) : (
        <CodeBlock
          value={detail.text}
          language="sql"
          copyable
          label={t('dbm:query.sql')}
          data-testid="dbm-query-sql"
        />
      )}
      {detail.truncated && (
        <Notice tone="warn" data-testid="dbm-query-truncated">
          {t('dbm:query.truncated')}
        </Notice>
      )}
      <div className="dbm-kpis">
        <Kpi
          label={t('dbm:queries.calls')}
          value={fig(totals.calls, (v) => format.number(v))}
          data-testid="dbm-query-calls"
        />
        <Kpi
          label={t('dbm:queries.totalTime')}
          value={fig(totals.total_time_ms, (v) => format.duration(v))}
        />
        <Kpi
          label={t('dbm:queries.avgTime')}
          value={fig(totals.avg_ms, (v) => format.duration(v))}
          data-testid="dbm-query-avg"
        />
        <Kpi label={t('dbm:queries.rows')} value={fig(totals.rows, (v) => format.number(v))} />
        <Kpi label={t('dbm:queries.errors')} value={fig(totals.errors, (v) => format.number(v))} />
        <Kpi
          label={t('dbm:query.share')}
          value={fig(totals.share, (v) => `${format.number(v * 100, 1)}%`)}
          data-testid="dbm-query-share"
        />
      </div>
      {shownEngine.length > 0 && (
        <div className="dbm-facts dbm-facts--bar" data-testid="dbm-query-engine">
          {shownEngine.map((c) => {
            const v = engineColumnValue(c, engine[c] ?? null);
            const unit = engineColumnUnit(c);
            return (
              <span key={c} className="dbm-fact">
                <span className="dbm-fact__label">{t(`dbm:queries.engine.${c}`)}</span>
                <span className="dbm-num">
                  {v === null
                    ? '—'
                    : unit === 'ms'
                      ? format.duration(v)
                      : unit === 'bytes'
                        ? format.bytes(v)
                        : format.number(v)}
                </span>
              </span>
            );
          })}
        </div>
      )}
      {onCompareChange !== undefined && (
        <div className="dbm-query-compare" data-testid="dbm-query-compare-bar">
          <Segmented<ComparePeriod>
            ariaLabel={t('dbm:overview.compare.label')}
            value={compare}
            options={COMPARE_PERIODS.map((p) => ({
              value: p,
              label: t(`dbm:overview.compare.${p}`),
            }))}
            onChange={onCompareChange}
            data-testid="dbm-query-compare"
          />
          {compare !== 'none' && previous.isError && (
            <span className="dbm-muted" data-testid="dbm-query-compare-error">
              {t('dbm:query.compareError')}
            </span>
          )}
        </div>
      )}
      <div className="dbm-grid-2">
        <Card title={t('dbm:query.vsRest')} compact data-testid="dbm-query-share-chart">
          <TimeSeriesChart
            title={t('dbm:query.vsRest')}
            ts={detail.buckets}
            range={range}
            height={130}
            series={[
              {
                key: 'share',
                label: t('dbm:query.share'),
                unit: 'ratio',
                values: series.share,
                colorToken: 'series-2',
              },
            ]}
          />
        </Card>
        <Card title={t('dbm:queries.calls')} compact>
          <TimeSeriesChart
            title={t('dbm:queries.calls')}
            ts={detail.buckets}
            range={range}
            height={130}
            series={[
              {
                key: 'calls',
                label: t('dbm:queries.calls'),
                unit: 'count',
                values: series.calls,
                colorToken: 'series-1',
              },
              ...prevSeries('calls', t('dbm:queries.calls'), 'count', (d) => d.series.calls),
            ]}
            data-testid="dbm-query-calls-chart"
          />
        </Card>
        <Card title={t('dbm:queries.avgTime')} compact>
          <TimeSeriesChart
            title={t('dbm:queries.avgTime')}
            ts={detail.buckets}
            range={range}
            height={130}
            series={[
              {
                key: 'avg',
                label: t('dbm:queries.avgTime'),
                unit: 'ms',
                values: series.avg_ms,
                colorToken: 'series-2',
              },
              ...prevSeries('avg', t('dbm:queries.avgTime'), 'ms', (d) => d.series.avg_ms),
            ]}
            data-testid="dbm-query-avg-chart"
          />
        </Card>
        <Card title={t('dbm:queries.rows')} compact>
          <TimeSeriesChart
            title={t('dbm:queries.rows')}
            ts={detail.buckets}
            range={range}
            height={130}
            series={[
              {
                key: 'rows',
                label: t('dbm:queries.rows'),
                unit: 'count',
                values: series.rows,
                colorToken: 'series-3',
              },
              {
                key: 'errors',
                label: t('dbm:queries.errors'),
                unit: 'count',
                values: series.errors,
                colorToken: 'series-6',
              },
            ]}
          />
        </Card>
      </div>
      {detail.breakdown.length > 1 && (
        <Card title={t('dbm:query.breakdown')} data-testid="dbm-query-breakdown">
          <table className="db-tags">
            <thead>
              <tr>
                <th scope="col">{t('dbm:queries.database')}</th>
                <th scope="col">{t('dbm:activity.user')}</th>
                <th scope="col">{t('dbm:queries.calls')}</th>
                <th scope="col">{t('dbm:queries.totalTime')}</th>
                <th scope="col">{t('dbm:queries.avgTime')}</th>
              </tr>
            </thead>
            <tbody>
              {detail.breakdown.map((b, i) => {
                const db = textOrNull(b.database);
                const user = textOrNull(b.user);
                return (
                  <tr key={String(i)} data-testid="dbm-query-breakdown-row">
                    <td>{db === null ? '—' : <SafeText value={db} />}</td>
                    <td>{user === null ? '—' : <SafeText value={user} />}</td>
                    <td className="dbm-num">{format.number(b.calls)}</td>
                    <td className="dbm-num">{format.duration(b.total_time_ms)}</td>
                    <td className="dbm-num">
                      {b.avg_ms === null ? '—' : format.duration(b.avg_ms)}
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </Card>
      )}
      <Card title={t('dbm:plans.title')} data-testid="dbm-query-plans">
        {detail.plans.length === 0 ? (
          <p className="dbm-muted" data-testid="dbm-plans-none">
            {t('dbm:plans.none')}
          </p>
        ) : (
          <div className="dbm-panel">
            {detail.plans.length > 1 && (
              <p className="dbm-muted" data-testid="dbm-plans-changed">
                {t('dbm:plans.several', { count: detail.plans.length })}
              </p>
            )}
            <PlanList
              plans={detail.plans}
              selected={chosenPlan}
              onSelect={onPlanChange}
              format={format}
            />
            {chosenPlan !== null && (
              <ReadState query={plan} variant="table">
                {() =>
                  view === null ? (
                    <p className="dbm-muted" data-testid="dbm-plan-unreadable">
                      {t('dbm:plans.unreadable')}
                    </p>
                  ) : (
                    <PlanTreeView plan={view} />
                  )
                }
              </ReadState>
            )}
          </div>
        )}
      </Card>
      {detail.plans.length > 1 && (
        <QueryPlanCompare entityId={entityId} signature={detail.signature} plans={detail.plans} />
      )}
      <Card title={t('dbm:samples.title')} data-testid="dbm-query-samples">
        <ClampNote clamped={samples.data?.clamped ?? null} />
        <ReadState query={samples} variant="table">
          {() => (
            <DataTable<DbmSample>
              tableId="dbm-query-samples"
              caption={t('dbm:samples.title')}
              columns={sampleColumns}
              rows={samples.data?.data ?? []}
              rowKey={(s) => `${String(s.ts)}-${s.session_id}`}
              empty={{ title: t('dbm:samples.empty'), compact: true }}
            />
          )}
        </ReadState>
      </Card>
      {queryHref !== undefined && sessionHref !== undefined && (
        <QueryBlockingHistory
          entityId={entityId}
          signature={detail.signature}
          range={range}
          queryHref={queryHref}
          sampleHref={sessionHref}
        />
      )}
      <Card title={t('dbm:query.services')} data-testid="dbm-query-services">
        {detail.services.length === 0 ? (
          <p className="dbm-muted">{t('dbm:query.noServices')}</p>
        ) : (
          <ul className="db-related__list">
            {detail.services.map((s, i) => (
              <li
                key={`${String(s.app_id)}-${s.sql_id}-${String(i)}`}
                data-testid="dbm-query-service"
              >
                <Link to={`/apps/${String(s.app_id)}/dashboard`}>
                  {s.app_name === null ? String(s.app_id) : <SafeText value={s.app_name} />}
                </Link>
                {s.sql_id !== '' && (
                  <>
                    {' · '}
                    <Link
                      to={`/apps/${String(s.app_id)}/stats/sql/${encodeURIComponent(s.sql_id)}`}
                      data-testid="dbm-query-apm-sql"
                    >
                      {t('dbm:query.apmSql')}
                    </Link>
                  </>
                )}
              </li>
            ))}
          </ul>
        )}
      </Card>
    </div>
  );
}
