// SPDX-License-Identifier: Apache-2.0
//
// Analysis and comparison `/databases/analysis` (docs/26 §2.1.5, ADR-0011 C-326), three views:
// - Day summary: the hourly load of up to 10 databases in scope (the newest day of the global
//   range) as wait-group bars, the busiest hour marked; an hour (the busiest by default) shows that
//   hour's top queries and its most blocked snapshot, which opens the sessions and locks tab at
//   that time. Snapshots are kept 15 days: older hours say so (database time still shows).
// - Period comparison: the range (at most 7 days) against the same time last week (default),
//   yesterday or a chosen start; load and wait groups, database time and calls per database, the
//   top queries' rank changes (new, gone, up, down) with total time, average and calls ratios, and
//   the calling applications' calls.
// - Plan changes: the queries whose plan changed in the range (at most 30 days), with average
//   latency, calls, rows and cost before and after; a row opens the two plans side by side.
// Statements and names are collected text (SafeText, SEC-131).
import { useMemo, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { DbmRange } from '../../../api/dbm';
import {
  DBM_ANALYSIS_RANGE_MAX,
  getDbmMostBlocked,
  useDbmAnalysisRead,
  useDbmDaySummary,
  useDbmFleetPlanChanges,
  useDbmPeriodCompare,
  type DbmDaySummary,
  type DbmFleetPlanChange,
  type DbmPeriodCompare,
  type DbmQueryChange,
} from '../../../api/dbmAnalysis';
import { useDbmFleetQueries, type DbmFleetScope } from '../../../api/dbmFleet';
import { untrusted } from '../../../api/untrusted';
import { Card } from '../../../components/Card';
import { EmptyState } from '../../../components/EmptyState';
import { Notice } from '../../../components/Notice';
import { PageHeader } from '../../../components/PageHeader';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { Select } from '../../../components/Select';
import { useFormat } from '../../../i18n/format';
import { hrefWithState } from '../../../routes/navigation';
import { DatabasesAnalysisQ, type DatabasesAnalysisState } from '../../../state/urlState';
import { useTimeRange } from '../../../state/useTimeRange';
import { useUrlState } from '../../../state/useUrlState';
import { AreaScopeBar, useAreaScope } from '../area/areaScope';
import { rowTarget } from '../area/DatabasesQueriesPage';
import { ReadState } from '../dbm/parts';
import { databasePath, databaseQueryPath, withParam } from '../dbm/paths';

import {
  baseRangeOf,
  COMPARE_MAX,
  hourStacks,
  loadTotal,
  maxHourTotal,
  newestOf,
} from './analysisModel';
import { Change } from './parts';
import { PlanCompareLoader } from './PlanCompareView';
import '../area/area.css';
import '../dbm/dbm.css';
import './analysis.css';

const HOUR = 3_600_000;

type SetState = (next: Partial<DatabasesAnalysisState>) => void;

export function DatabasesAnalysisPage() {
  const { t } = useTranslation(['common', 'databases', 'dbm']);
  const { state, set } = useUrlState(DatabasesAnalysisQ);
  const time = useTimeRange();
  const range = time.queryRange;
  const { scope, ready } = useAreaScope(state);
  return (
    <section
      className="db-area db-analysis"
      aria-labelledby="db-analysis-title"
      data-testid="db-analysis-page"
      data-view={state.view}
    >
      <PageHeader
        title={t('dbm:analysis.title')}
        titleId="db-analysis-title"
        description={t('dbm:analysis.description')}
        actions={
          <Segmented<'day' | 'compare' | 'plans'>
            ariaLabel={t('dbm:analysis.view')}
            value={state.view}
            options={[
              { value: 'day', label: t('dbm:analysis.views.day') },
              { value: 'compare', label: t('dbm:analysis.views.compare') },
              { value: 'plans', label: t('dbm:analysis.views.plans') },
            ]}
            onChange={(view) => {
              set({ view });
            }}
            data-testid="db-analysis-view"
          />
        }
      />
      <AreaScopeBar state={state} set={(next) => set(next)} />
      {state.view === 'day' && (
        <DayView scope={scope} ready={ready} range={range} state={state} set={set} />
      )}
      {state.view === 'compare' && (
        <CompareView scope={scope} ready={ready} range={range} state={state} set={set} />
      )}
      {state.view === 'plans' && (
        <PlansView scope={scope} ready={ready} range={range} state={state} set={set} />
      )}
    </section>
  );
}

interface ViewProps {
  readonly scope: DbmFleetScope;
  readonly ready: boolean;
  readonly range: DbmRange;
  readonly state: DatabasesAnalysisState;
  readonly set: SetState;
}

function ClampNote({ asked, read }: { readonly asked: DbmRange; readonly read: DbmRange }) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  if (asked.from === read.from && asked.to === read.to) {
    return null;
  }
  return (
    <Notice tone="info" data-testid="db-analysis-clamped">
      {t('dbm:analysis.clamped', {
        from: format.dateTime(read.from),
        to: format.dateTime(read.to),
      })}
    </Notice>
  );
}

// ---------------------------------------------------------------------------------------------
// Day summary
// ---------------------------------------------------------------------------------------------

function DayView({ scope, ready, range, state, set }: ViewProps) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const read = newestOf(range, DBM_ANALYSIS_RANGE_MAX.day);
  const day = useDbmDaySummary(scope, read, ready);
  const data = day.data?.data;
  const [pickedDb, setPickedDb] = useState<string | null>(null);
  const hour = state.hour ?? data?.peak?.ts ?? null;
  const db = pickedDb ?? data?.peak?.entity_id ?? data?.databases[0]?.entity_id ?? null;
  return (
    <>
      <ClampNote asked={range} read={read} />
      <Card title={t('dbm:analysis.day.title')} data-testid="db-day-card">
        <ReadState query={day} variant="chart" data-testid="db-day-read">
          {() =>
            data === undefined ? null : data.databases.length === 0 ? (
              <EmptyState compact title={t('dbm:analysis.noDatabases')} data-testid="db-day-none" />
            ) : (
              <DayBars
                data={data}
                pickedHour={hour}
                pickedDb={db}
                onPick={(entity, ts) => {
                  setPickedDb(entity);
                  set({ hour: ts });
                }}
              />
            )
          }
        </ReadState>
      </Card>
      {data !== undefined && hour !== null && db !== null && (
        <HourDetail
          scope={scope}
          entityId={db}
          database={data.databases.find((d) => d.entity_id === db)}
          hour={hour}
          state={state}
          retention={data.activity_retention_exceeded}
          headline={format.dateTime(hour)}
        />
      )}
    </>
  );
}

function DayBars({
  data,
  pickedHour,
  pickedDb,
  onPick,
}: {
  readonly data: DbmDaySummary;
  readonly pickedHour: number | null;
  readonly pickedDb: string | null;
  readonly onPick: (entityId: string, hour: number) => void;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const stacks = useMemo(
    () => data.series.map((s) => ({ id: s.entity_id, hours: hourStacks(s, data.hours) })),
    [data],
  );
  const max = maxHourTotal(stacks.map((s) => s.hours));
  const nameOf = (id: string) => data.databases.find((d) => d.entity_id === id)?.name ?? null;
  return (
    <div className="dbm-panel" data-testid="db-day">
      {data.peak !== null && (
        <p className="db-area-status" data-testid="db-day-peak">
          {t('dbm:analysis.day.peak', {
            at: format.dateTime(data.peak.ts),
            load: format.number(data.peak.load, 2),
          })}{' '}
          {nameOf(data.peak.entity_id) === null ? null : (
            <SafeText value={nameOf(data.peak.entity_id) ?? untrusted('')} />
          )}
        </p>
      )}
      {data.activity_retention_exceeded && (
        <Notice tone="info" data-testid="db-day-retention">
          {t('dbm:analysis.day.retention')}
        </Notice>
      )}
      <div className="db-analysis-hours">
        {stacks.map((s) => (
          <DayRow
            key={s.id}
            database={data.databases.find((d) => d.entity_id === s.id)}
            entityId={s.id}
            hours={s.hours}
            max={max}
            peak={data.peak}
            picked={pickedDb === s.id ? pickedHour : null}
            onPick={onPick}
          />
        ))}
      </div>
    </div>
  );
}

function DayRow({
  database,
  entityId,
  hours,
  max,
  peak,
  picked,
  onPick,
}: {
  readonly database: DbmDaySummary['databases'][number] | undefined;
  readonly entityId: string;
  readonly hours: ReturnType<typeof hourStacks>;
  readonly max: number;
  readonly peak: DbmDaySummary['peak'];
  readonly picked: number | null;
  readonly onPick: (entityId: string, hour: number) => void;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  return (
    <>
      <span className="db-analysis-hours__name">
        {database === undefined ? entityId : <SafeText value={database.name} />}
      </span>
      <div
        className="db-analysis-hours__bars"
        role="group"
        aria-label={t('dbm:analysis.day.rowLabel')}
        data-testid="db-day-row"
        data-entity={entityId}
      >
        {hours.map((h) => {
          const isPeak = peak !== null && peak.entity_id === entityId && peak.ts === h.hour;
          const label =
            h.total === null
              ? t('dbm:analysis.day.hourNone', { at: format.dateTime(h.hour) })
              : t('dbm:analysis.day.hour', {
                  at: format.dateTime(h.hour),
                  load: format.number(h.total, 2),
                  blocked: format.number(h.blocked ?? 0, 2),
                });
          const height = h.total === null || max <= 0 ? 100 : Math.max(2, (h.total / max) * 100);
          return (
            <button
              key={h.hour}
              type="button"
              className={`db-analysis-hour${h.total === null ? ' db-analysis-hour--none' : ''}`}
              aria-label={isPeak ? `${label} ${t('dbm:analysis.day.peakMark')}` : label}
              aria-pressed={picked === h.hour}
              title={label}
              onClick={() => {
                onPick(entityId, h.hour);
              }}
              data-testid="db-day-hour"
              data-hour={h.hour}
              data-total={h.total ?? ''}
              data-peak={isPeak ? 'true' : undefined}
            >
              {h.total !== null && (
                <span
                  style={{
                    height: `${String(height)}%`,
                    display: 'flex',
                    flexDirection: 'column-reverse',
                    width: '100%',
                  }}
                >
                  {h.parts.map((p) => (
                    <span
                      key={p.group}
                      className={`db-analysis-hour__part dbm-wait-bg--${p.group}`}
                      style={{ height: `${String((p.value / (h.total ?? 1)) * 100)}%` }}
                    />
                  ))}
                </span>
              )}
            </button>
          );
        })}
      </div>
    </>
  );
}

function HourDetail({
  scope,
  entityId,
  database,
  hour,
  state,
  retention,
  headline,
}: {
  readonly scope: DbmFleetScope;
  readonly entityId: string;
  readonly database: DbmDaySummary['databases'][number] | undefined;
  readonly hour: number;
  readonly state: DatabasesAnalysisState;
  readonly retention: boolean;
  readonly headline: string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const hourRange = { from: hour, to: hour + HOUR };
  const top = useDbmFleetQueries({ ...scope, db: [entityId] }, hourRange, {
    sort: 'total_time_ms:desc',
    limit: 10,
  });
  const blocked = useDbmAnalysisRead(
    entityId,
    'most-blocked',
    { from: String(hourRange.from), to: String(hourRange.to) },
    (id, signal) => getDbmMostBlocked(id, hourRange, signal),
  );
  const snapshot = blocked.data?.data.snapshot ?? null;
  const title = (
    <>
      {t('dbm:analysis.day.hourTitle', { at: headline })}{' '}
      {database === undefined ? entityId : <SafeText value={database.name} />}
    </>
  );
  return (
    <div className="db-area-grid">
      <Card title={title} data-testid="db-hour-top">
        <ReadState query={top} variant="table" data-testid="db-hour-top-read">
          {() => {
            const rows = (top.data?.data.rows ?? []).filter((r) => !r.other);
            if (rows.length === 0) {
              return <p className="dbm-muted">{t('dbm:analysis.day.noQueries')}</p>;
            }
            return (
              <table className="db-tags" data-testid="db-hour-top-table">
                <caption className="visually-hidden">{t('dbm:analysis.day.topQueries')}</caption>
                <thead>
                  <tr>
                    <th scope="col">{t('dbm:area.queries.col.query')}</th>
                    <th scope="col">{t('dbm:area.queries.col.total')}</th>
                    <th scope="col">{t('dbm:area.queries.col.calls')}</th>
                    <th scope="col">{t('dbm:area.queries.col.avg')}</th>
                  </tr>
                </thead>
                <tbody>
                  {rows.map((r) => {
                    const target = rowTarget(r) ?? entityId;
                    return (
                      <tr key={r.signature} data-testid="db-hour-top-row" data-sig={r.signature}>
                        <td className="dbm-lock__text">
                          <Link
                            to={hrefWithState(databaseQueryPath(target, r.signature), state)}
                            className="dbm-sql-cell"
                          >
                            {r.text === null ? (
                              r.signature
                            ) : (
                              <SafeText value={r.text} maxLines={1} mono />
                            )}
                          </Link>
                        </td>
                        <td className="dbm-num">{format.duration(r.total_time_ms)}</td>
                        <td className="dbm-num">{format.number(r.calls)}</td>
                        <td className="dbm-num">
                          {r.avg_ms === null ? '—' : format.duration(r.avg_ms)}
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            );
          }}
        </ReadState>
      </Card>
      <Card title={t('dbm:analysis.day.mostBlocked')} data-testid="db-hour-blocked">
        <ReadState query={blocked} variant="block" data-testid="db-hour-blocked-read">
          {() =>
            blocked.data?.data.retention_exceeded === true || (retention && snapshot === null) ? (
              <p className="dbm-muted" data-testid="db-hour-blocked-retention">
                {t('dbm:analysis.day.outOfRetention')}
              </p>
            ) : snapshot === null ? (
              <p className="dbm-muted" data-testid="db-hour-blocked-none">
                {t('dbm:analysis.day.noSnapshot')}
              </p>
            ) : (
              <div
                className="dbm-facts"
                data-testid="db-hour-blocked-snapshot"
                data-ts={snapshot.ts}
              >
                <span className="dbm-fact">
                  <span className="dbm-fact__label">{t('dbm:analysis.day.snapshotAt')}</span>
                  <span>{format.dateTime(snapshot.ts)}</span>
                </span>
                <span className="dbm-fact">
                  <span className="dbm-fact__label">{t('dbm:analysis.day.blocked')}</span>
                  <span className="dbm-num" data-testid="db-hour-blocked-count">
                    {format.number(snapshot.blocked)}
                  </span>
                </span>
                <span className="dbm-fact">
                  <span className="dbm-fact__label">{t('dbm:analysis.day.active')}</span>
                  <span className="dbm-num">{format.number(snapshot.active)}</span>
                </span>
                <Link
                  to={hrefWithState(
                    withParam(
                      withParam(databasePath(entityId), 'tab', 'sessions'),
                      'at',
                      String(snapshot.ts),
                    ),
                    state,
                  )}
                  data-testid="db-hour-blocked-open"
                >
                  {t('dbm:analysis.day.openSnapshot')}
                </Link>
              </div>
            )
          }
        </ReadState>
      </Card>
    </div>
  );
}

// ---------------------------------------------------------------------------------------------
// Period comparison
// ---------------------------------------------------------------------------------------------

type ChangeFilter = 'all' | 'new' | 'gone' | 'up' | 'down';

function CompareView({ scope, ready, range, state, set }: ViewProps) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const current = newestOf(range, COMPARE_MAX);
  const base = baseRangeOf(current, state.base, state.bat);
  const compare = useDbmPeriodCompare(scope, current, base ?? current, ready && base !== null);
  const data = compare.data?.data;
  const [filter, setFilter] = useState<ChangeFilter>('all');
  const toInput = (value: number) => {
    const d = new Date(value);
    const pad = (n: number) => String(n).padStart(2, '0');
    return `${String(d.getFullYear())}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
  };
  return (
    <>
      <ClampNote asked={range} read={current} />
      <div className="db-area-filters" role="group" aria-label={t('dbm:analysis.compare.base')}>
        <Select<string>
          ariaLabel={t('dbm:analysis.compare.base')}
          value={state.base}
          options={(['week', 'day', 'custom'] as const).map((b) => ({
            value: b,
            label: t(`dbm:analysis.compare.bases.${b}`),
          }))}
          width="md"
          onChange={(next) => {
            set({ base: next as 'week' | 'day' | 'custom' });
          }}
          data-testid="db-compare-base"
        />
        {state.base === 'custom' && (
          <label className="db-area-at">
            {t('dbm:analysis.compare.baseStart')}
            <input
              type="datetime-local"
              value={state.bat === undefined ? '' : toInput(state.bat)}
              onChange={(e) => {
                const parsed = Date.parse(e.target.value);
                set({ bat: Number.isFinite(parsed) ? parsed : undefined });
              }}
              data-testid="db-compare-base-start"
            />
          </label>
        )}
        {base !== null && (
          <span className="db-area-status" data-testid="db-compare-periods">
            {t('dbm:analysis.compare.periods', {
              from: format.dateTime(current.from),
              to: format.dateTime(current.to),
              baseFrom: format.dateTime(base.from),
              baseTo: format.dateTime(base.to),
            })}
          </span>
        )}
      </div>
      {base === null ? (
        <p className="dbm-muted" data-testid="db-compare-pick-base">
          {t('dbm:analysis.compare.pickBase')}
        </p>
      ) : (
        <ReadState query={compare} variant="table" data-testid="db-compare-read">
          {() =>
            data === undefined ? null : data.databases.length === 0 ? (
              <EmptyState
                compact
                title={t('dbm:analysis.noDatabases')}
                data-testid="db-compare-none"
              />
            ) : (
              <CompareTables data={data} filter={filter} onFilter={setFilter} state={state} />
            )
          }
        </ReadState>
      )}
    </>
  );
}

function CompareTables({
  data,
  filter,
  onFilter,
  state,
}: {
  readonly data: DbmPeriodCompare;
  readonly filter: ChangeFilter;
  readonly onFilter: (f: ChangeFilter) => void;
  readonly state: DatabasesAnalysisState;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const nameOf = (id: string) => data.databases.find((d) => d.entity_id === id)?.name ?? null;
  const dbCell = (id: string): ReactNode => {
    const name = nameOf(id);
    return name === null ? id : <SafeText value={name} />;
  };
  const queries = data.queries.filter((q) => filter === 'all' || q.change === filter);
  const changeText = (q: DbmQueryChange): string => {
    if (q.change === 'up' || q.change === 'down') {
      return t(`dbm:analysis.compare.change.${q.change}`, { n: Math.abs(q.rank_delta ?? 0) });
    }
    return t(`dbm:analysis.compare.change.${q.change}`);
  };
  return (
    <>
      {data.activity_retention_exceeded && (
        <Notice tone="info" data-testid="db-compare-retention">
          {t('dbm:analysis.compare.retention')}
        </Notice>
      )}
      <Card title={t('dbm:analysis.compare.load')} data-testid="db-compare-load">
        <table className="db-tags db-compare-table" data-testid="db-compare-load-table">
          <caption className="visually-hidden">{t('dbm:analysis.compare.load')}</caption>
          <thead>
            <tr>
              <th scope="col">{t('dbm:area.col.database')}</th>
              <th scope="col">{t('dbm:analysis.compare.col.aas')}</th>
              <th scope="col">{t('dbm:analysis.compare.col.aasBase')}</th>
              <th scope="col">{t('dbm:analysis.compare.col.dbTime')}</th>
              <th scope="col">{t('dbm:analysis.compare.col.dbTimeChange')}</th>
              <th scope="col">{t('dbm:analysis.compare.col.calls')}</th>
              <th scope="col">{t('dbm:analysis.compare.col.callsChange')}</th>
            </tr>
          </thead>
          <tbody>
            {data.load.map((l) => {
              const cur = loadTotal(l.current);
              const old = loadTotal(l.base);
              return (
                <tr key={l.entity_id} data-testid="db-compare-load-row" data-entity={l.entity_id}>
                  <td>{dbCell(l.entity_id)}</td>
                  <td className="dbm-num">{cur === null ? '—' : format.number(cur, 2)}</td>
                  <td className="dbm-num">{old === null ? '—' : format.number(old, 2)}</td>
                  <td className="dbm-num" data-testid="db-compare-dbtime">
                    {format.duration(l.current_db_time_ms)}
                  </td>
                  <td className="dbm-num">
                    <Change
                      ratio={
                        l.base_db_time_ms > 0 ? l.current_db_time_ms / l.base_db_time_ms : null
                      }
                    />
                  </td>
                  <td className="dbm-num">{format.number(l.current_calls)}</td>
                  <td className="dbm-num">
                    <Change
                      ratio={l.base_calls > 0 ? l.current_calls / l.base_calls : null}
                      worseWhenUp={false}
                    />
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </Card>
      <Card
        title={t('dbm:analysis.compare.queries')}
        data-testid="db-compare-queries"
        actions={
          <Segmented<ChangeFilter>
            ariaLabel={t('dbm:analysis.compare.filter')}
            value={filter}
            options={(['all', 'new', 'gone', 'up', 'down'] as const).map((f) => ({
              value: f,
              label: t(`dbm:analysis.compare.filters.${f}`),
            }))}
            onChange={onFilter}
            dense
            data-testid="db-compare-filter"
          />
        }
      >
        {queries.length === 0 ? (
          <p className="dbm-muted">{t('dbm:analysis.compare.noQueries')}</p>
        ) : (
          <table className="db-tags db-compare-table" data-testid="db-compare-queries-table">
            <caption className="visually-hidden">{t('dbm:analysis.compare.queries')}</caption>
            <thead>
              <tr>
                <th scope="col">{t('dbm:analysis.compare.col.change')}</th>
                <th scope="col">{t('dbm:area.queries.col.query')}</th>
                <th scope="col">{t('dbm:area.col.database')}</th>
                <th scope="col">{t('dbm:analysis.compare.col.total')}</th>
                <th scope="col">{t('dbm:analysis.compare.col.totalBase')}</th>
                <th scope="col">{t('dbm:analysis.compare.col.totalChange')}</th>
                <th scope="col">{t('dbm:analysis.compare.col.avgChange')}</th>
                <th scope="col">{t('dbm:analysis.compare.col.callsChange')}</th>
              </tr>
            </thead>
            <tbody>
              {queries.map((q) => (
                <tr
                  key={`${q.entity_id}-${q.signature}`}
                  data-testid="db-compare-query-row"
                  data-change={q.change}
                  data-sig={q.signature}
                  data-entity={q.entity_id}
                >
                  <td data-testid="db-compare-change">{changeText(q)}</td>
                  <td className="dbm-lock__text">
                    <Link
                      to={hrefWithState(databaseQueryPath(q.entity_id, q.signature), state)}
                      className="dbm-sql-cell"
                    >
                      {q.text === null ? (
                        q.signature
                      ) : (
                        <SafeText value={q.text} maxLines={1} mono />
                      )}
                    </Link>
                  </td>
                  <td>{dbCell(q.entity_id)}</td>
                  <td className="dbm-num" data-testid="db-compare-total">
                    {q.current === null ? '—' : format.duration(q.current.total_time_ms)}
                  </td>
                  <td className="dbm-num" data-testid="db-compare-total-base">
                    {q.base === null ? '—' : format.duration(q.base.total_time_ms)}
                  </td>
                  <td className="dbm-num">
                    <Change ratio={q.total_time_ratio} data-testid="db-compare-total-ratio" />
                  </td>
                  <td className="dbm-num">
                    <Change ratio={q.avg_ratio} data-testid="db-compare-avg-ratio" />
                  </td>
                  <td className="dbm-num">
                    <Change ratio={q.calls_ratio} worseWhenUp={false} />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </Card>
      <Card title={t('dbm:analysis.compare.apps')} data-testid="db-compare-apps">
        {data.apps.length === 0 ? (
          <p className="dbm-muted">{t('dbm:analysis.compare.noApps')}</p>
        ) : (
          <table className="db-tags db-compare-table" data-testid="db-compare-apps-table">
            <caption className="visually-hidden">{t('dbm:analysis.compare.apps')}</caption>
            <thead>
              <tr>
                <th scope="col">{t('dbm:analysis.compare.col.app')}</th>
                <th scope="col">{t('dbm:analysis.compare.col.calls')}</th>
                <th scope="col">{t('dbm:analysis.compare.col.callsBase')}</th>
                <th scope="col">{t('dbm:analysis.compare.col.callsChange')}</th>
              </tr>
            </thead>
            <tbody>
              {data.apps.map((a) => (
                <tr key={a.app_id} data-testid="db-compare-app-row" data-app={a.app_id}>
                  <td>
                    {a.app_name === null ? String(a.app_id) : <SafeText value={a.app_name} />}
                  </td>
                  <td className="dbm-num">{format.number(a.current_calls)}</td>
                  <td className="dbm-num">{format.number(a.base_calls)}</td>
                  <td className="dbm-num">
                    <Change ratio={a.calls_ratio} worseWhenUp={false} />
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </Card>
    </>
  );
}

// ---------------------------------------------------------------------------------------------
// Plan changes
// ---------------------------------------------------------------------------------------------

/** The `pc` URL value of a plan change. */
export function planChangeKey(c: DbmFleetPlanChange): string {
  return `${c.entity_id}:${c.signature}`;
}

function PlansView({ scope, ready, range, state, set }: ViewProps) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const read = newestOf(range, DBM_ANALYSIS_RANGE_MAX.planChanges);
  const changes = useDbmFleetPlanChanges(scope, read, ready);
  const data = changes.data?.data;
  const ms = (v: number | null | undefined) =>
    v === null || v === undefined ? '—' : format.duration(v);
  const num = (v: number | null | undefined, digits = 2) =>
    v === null || v === undefined ? '—' : format.number(v, digits);
  return (
    <>
      <ClampNote asked={range} read={read} />
      <Card title={t('dbm:analysis.plans.title')} data-testid="db-plans-card">
        <ReadState query={changes} variant="table" data-testid="db-plans-read">
          {() =>
            data === undefined ? null : data.items.length === 0 ? (
              <EmptyState
                compact
                title={t('dbm:analysis.plans.none')}
                description={t('dbm:analysis.plans.noneHint')}
                data-testid="db-plans-none"
              />
            ) : (
              <table className="db-tags db-compare-table" data-testid="db-plans-table">
                <caption className="visually-hidden">{t('dbm:analysis.plans.title')}</caption>
                <thead>
                  <tr>
                    <th scope="col">{t('dbm:analysis.plans.col.changedAt')}</th>
                    <th scope="col">{t('dbm:area.queries.col.query')}</th>
                    <th scope="col">{t('dbm:area.col.database')}</th>
                    <th scope="col">{t('dbm:analysis.plans.col.avg')}</th>
                    <th scope="col">{t('dbm:analysis.plans.col.calls')}</th>
                    <th scope="col">{t('dbm:analysis.plans.col.rows')}</th>
                    <th scope="col">{t('dbm:analysis.plans.col.cost')}</th>
                    <th scope="col">{t('dbm:analysis.plans.col.compare')}</th>
                  </tr>
                </thead>
                <tbody>
                  {data.items.map((c) => {
                    const key = planChangeKey(c);
                    const open = state.pc === key;
                    return (
                      <PlanChangeRow
                        key={key}
                        change={c}
                        open={open}
                        onToggle={() => {
                          set({ pc: open ? undefined : key });
                        }}
                        queryHref={hrefWithState(
                          databaseQueryPath(c.entity_id, c.signature),
                          state,
                        )}
                        cells={{
                          avg: (
                            <>
                              {ms(c.before.avg_ms)} → {ms(c.after.avg_ms)}{' '}
                              <Change ratio={c.avg_ratio} data-testid="db-plan-avg-ratio" />
                            </>
                          ),
                          calls: `${num(c.before.calls, 0)} → ${num(c.after.calls, 0)}`,
                          rows: `${num(c.before.rows, 0)} → ${num(c.after.rows, 0)}`,
                          cost: (
                            <>
                              {num(c.before.cost)} → {num(c.after.cost)}{' '}
                              <Change ratio={c.cost_ratio} data-testid="db-plan-cost-ratio" />
                            </>
                          ),
                          changedAt: format.dateTime(c.changed_at),
                        }}
                      />
                    );
                  })}
                </tbody>
              </table>
            )
          }
        </ReadState>
      </Card>
    </>
  );
}

function PlanChangeRow({
  change: c,
  open,
  onToggle,
  queryHref,
  cells,
}: {
  readonly change: DbmFleetPlanChange;
  readonly open: boolean;
  readonly onToggle: () => void;
  readonly queryHref: string;
  readonly cells: {
    readonly avg: ReactNode;
    readonly calls: string;
    readonly rows: string;
    readonly cost: ReactNode;
    readonly changedAt: string;
  };
}) {
  const { t } = useTranslation(['common', 'dbm']);
  return (
    <>
      <tr data-testid="db-plan-row" data-entity={c.entity_id} data-sig={c.signature}>
        <td className="dbm-num">{cells.changedAt}</td>
        <td className="dbm-lock__text">
          <Link to={queryHref} className="dbm-sql-cell" data-testid="db-plan-query">
            {c.text === null ? c.signature : <SafeText value={c.text} maxLines={1} mono />}
          </Link>
        </td>
        <td>
          <SafeText value={c.entity_name} />
        </td>
        <td className="dbm-num">{cells.avg}</td>
        <td className="dbm-num">{cells.calls}</td>
        <td className="dbm-num">{cells.rows}</td>
        <td className="dbm-num">{cells.cost}</td>
        <td>
          <button
            type="button"
            className="db-area-link-button"
            aria-expanded={open}
            onClick={onToggle}
            data-testid="db-plan-compare-toggle"
          >
            {open ? t('dbm:analysis.plans.hide') : t('dbm:analysis.plans.show')}
          </button>
        </td>
      </tr>
      {open && (
        <tr data-testid="db-plan-compare-row">
          <td colSpan={8}>
            <PlanCompareLoader
              entityId={c.entity_id}
              signature={c.signature}
              beforePlan={c.previous_plan_signature}
              afterPlan={c.plan_signature}
            />
          </td>
        </tr>
      )}
    </>
  );
}
