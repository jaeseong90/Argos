// SPDX-License-Identifier: Apache-2.0
//
// The query-centred tabs of a database (docs/21 §8 (2), ADR-0011 C-306): top queries (with SQL
// Server's stored-procedure grouping), blocking summary (root blockers and the queries that waited),
// wait events (load by group, the events and the queries behind them) and plans (pick a statement,
// see its plans and the chosen plan's node tree). Statement texts are the server's masked
// normalized SQL, shown as text and linked to the query page. Reads with a shorter range limit than
// the screen's range (blocking and waits: 15 days, procedures: 15 days) read the newest part and
// say so.
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import type { DatabaseVendor } from '../../../api/databases';
import {
  getDbmBlocking,
  getDbmPlan,
  getDbmProcedures,
  getDbmQueries,
  getDbmQuery,
  getDbmWaits,
  useDbmRead,
  type DbmPlanRef,
  type DbmProcedure,
  type DbmRange,
} from '../../../api/dbm';
import { getDbmQueriesPrevious, useDbmAnalysisRead } from '../../../api/dbmAnalysis';
import { TimeSeriesChart } from '../../../charts/TimeSeriesChart';
import { Card } from '../../../components/Card';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { Select } from '../../../components/Select';
import { useFormat } from '../../../i18n/format';
import { previousColumns } from '../analysis/DetailBlocks';

import { planViewOf, queryRowsOf, textOrNull } from './adapters';
import { ClampNote, ReadState } from './parts';
import { PlanTreeView } from './PlanTreeView';
import { groupKeysOf, QueryGroups } from './QueryGroups';
import { OTHER_SIGNATURE, type QuerySortKey } from './queryMetrics';
import { QueryMetricsTable } from './QueryMetricsTable';
import { parseWaitGroup, WAIT_GROUPS, type WaitGroupKey, type WaitLoad } from './waitGroups';
import { WaitLoadChart } from './WaitLoadChart';

interface TabBase {
  readonly entityId: string;
  readonly range: DbmRange;
  readonly queryHref: (signature: string) => string;
}

const API_SORT: Partial<Record<QuerySortKey, string>> = {
  total_time: 'total_time_ms',
  calls: 'calls',
  avg_time: 'avg_ms',
  rows: 'rows',
  errors: 'errors',
};

/** The statements of the list whose previous period is read (the server's limit). */
const PREVIOUS_SIGNATURES_MAX = 200;

export function QueriesTab({
  entityId,
  range,
  queryHref,
  vendor,
  q,
  group = null,
  onGroupChange,
  db = null,
  user = null,
  onFilterChange,
}: TabBase & {
  readonly vendor: DatabaseVendor;
  readonly q: string | null;
  /** The grouping keys in the URL (`database,user`), or null for the plain list. */
  readonly group?: string | null;
  readonly onGroupChange?: (group: string | null) => void;
  /** The list's database and user filters (a group's "all queries"). */
  readonly db?: string | null;
  readonly user?: string | null;
  /** Sets the list's filters; `group: null` also leaves the grouping (one URL change). */
  readonly onFilterChange?: (filter: {
    db: string | null;
    user: string | null;
    group?: null;
  }) => void;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const groupKeys = groupKeysOf(group);
  const [sort, setSort] = useState<{ key: QuerySortKey; desc: boolean }>({
    key: 'total_time',
    desc: true,
  });
  const [byProcedure, setByProcedure] = useState(false);
  const apiSort = API_SORT[sort.key] ?? 'total_time_ms';
  const queries = useDbmRead(
    entityId,
    'queries',
    {
      from: String(range.from),
      to: String(range.to),
      sort: apiSort,
      db: db ?? '',
      user: user ?? '',
    },
    (id, signal) =>
      getDbmQueries(id, range, { sort: `${apiSort}:desc`, database: db, user }, signal),
    { enabled: groupKeys.length === 0 || byProcedure },
  );
  const rows = useMemo(
    () => (queries.data === undefined ? [] : queryRowsOf(queries.data.data)),
    [queries.data],
  );
  const hasProcedures = rows.some((r) => r.procedure !== null);
  // The previous period of the same length for the listed statements (docs/26 §2.2).
  const signatures = useMemo(
    () =>
      rows
        .filter((r) => r.signature !== OTHER_SIGNATURE)
        .slice(0, PREVIOUS_SIGNATURES_MAX)
        .map((r) => r.signature),
    [rows],
  );
  const previous = useDbmAnalysisRead(
    entityId,
    'queries-previous',
    { from: String(range.from), to: String(range.to), sigs: signatures.join(',') },
    (id, signal) => getDbmQueriesPrevious(id, range, signatures, signal),
    signatures.length > 0 && !(groupKeys.length > 0 && !byProcedure),
  );
  const previousCells = useMemo(
    () => (previous.data === undefined ? null : previousColumns(rows, previous.data.data)),
    [rows, previous.data],
  );
  // SQL Server keeps statistics per stored procedure, function and trigger as a whole module.
  const moduleStats = vendor === 'sqlserver';
  const grouped = groupKeys.length > 0 && !byProcedure;
  const groupValue = groupKeys.join(',');
  return (
    <div className="dbm-panel" data-testid="dbm-queries">
      <div className="dbm-toolbar">
        {onGroupChange !== undefined && !byProcedure && (
          <Segmented
            ariaLabel={t('dbm:groups.groupBy')}
            value={groupValue === '' ? 'none' : groupValue}
            options={[
              { value: 'none', label: t('dbm:groups.none') },
              { value: 'database', label: t('dbm:groups.key.database') },
              { value: 'user', label: t('dbm:groups.key.user') },
              { value: 'database,user', label: t('dbm:groups.databaseUser') },
            ]}
            onChange={(v) => {
              onGroupChange(v === 'none' ? null : v);
            }}
            dense
            data-testid="dbm-queries-group"
          />
        )}
        {(db !== null || user !== null) && onFilterChange !== undefined && !grouped && (
          <span className="dbm-legend-item" data-testid="dbm-queries-filter">
            {db !== null && (
              <span>
                <span className="dbm-group__label">{t('dbm:groups.key.database')} </span>
                <SafeText value={db} mono />
              </span>
            )}
            {user !== null && (
              <span>
                <span className="dbm-group__label">{t('dbm:groups.key.user')} </span>
                <SafeText value={user} mono />
              </span>
            )}
            <button
              type="button"
              className="dbm-text-button"
              onClick={() => {
                onFilterChange({ db: null, user: null });
              }}
              data-testid="dbm-queries-filter-clear"
            >
              {t('dbm:explorer.clear')}
            </button>
          </span>
        )}
      </div>
      {(moduleStats || hasProcedures) && (
        <div className="dbm-toolbar">
          <Segmented
            ariaLabel={t('dbm:queries.view')}
            value={byProcedure ? 'procedures' : 'statements'}
            options={[
              { value: 'statements', label: t('dbm:queries.byStatement') },
              {
                value: 'procedures',
                label: t('dbm:queries.byProcedure'),
                disabled: !moduleStats && !hasProcedures,
              },
            ]}
            onChange={(v) => {
              setByProcedure(v === 'procedures');
            }}
            dense
            data-testid="dbm-queries-view"
          />
        </div>
      )}
      {byProcedure && moduleStats && <ProceduresTable entityId={entityId} range={range} />}
      {grouped ? (
        <QueryGroups
          entityId={entityId}
          range={range}
          keys={groupKeys}
          apiSort={apiSort}
          queryHref={queryHref}
          onOpenGroup={(filter) => {
            onFilterChange?.({ db: filter.database, user: filter.user, group: null });
          }}
        />
      ) : (
        <ReadState query={queries} variant="table" data-testid="dbm-queries">
          {() => (
            <QueryMetricsTable
              rows={rows}
              vendor={vendor}
              sort={sort}
              onSortChange={setSort}
              q={q ?? ''}
              byProcedure={byProcedure}
              queryHref={queryHref}
              truncated={queries.data?.truncated ?? false}
              previous={previousCells}
            />
          )}
        </ReadState>
      )}
    </div>
  );
}

export function BlockingTab({ entityId, range, queryHref }: TabBase) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const blocking = useDbmRead(
    entityId,
    'blocking',
    { from: String(range.from), to: String(range.to) },
    (id, signal) => getDbmBlocking(id, range, signal),
  );
  return (
    <ReadState query={blocking} variant="chart" data-testid="dbm-blocking">
      {() => {
        const data = blocking.data?.data;
        if (data === undefined) {
          return null;
        }
        const shown = blocking.data?.clamped ?? range;
        return (
          <div className="dbm-panel" data-testid="dbm-blocking">
            <div className="dbm-facts">
              <span className="dbm-fact">
                <span className="dbm-fact__label">{t('dbm:blocking.blockingTime')}</span>
                <span className="dbm-num">{format.duration(data.blocking_seconds * 1000)}</span>
              </span>
              <span className="dbm-fact">
                <span className="dbm-fact__label">{t('dbm:blocking.blockedExecutions')}</span>
                <span className="dbm-num">{format.number(data.blocked_executions)}</span>
              </span>
              <ClampNote clamped={blocking.data?.clamped ?? null} />
            </div>
            <Card title={t('dbm:blocking.chart')} compact>
              <TimeSeriesChart
                title={t('dbm:blocking.chart')}
                ts={data.buckets}
                range={shown}
                height={140}
                series={[
                  {
                    key: 'blocked',
                    label: t('dbm:overview.blockedSessions'),
                    unit: 'count',
                    values: data.blocked_sessions,
                    colorToken: 'series-6',
                  },
                  {
                    key: 'duration',
                    label: t('dbm:blocking.longest'),
                    unit: 'seconds',
                    values: data.blocking_duration_max_seconds,
                    colorToken: 'series-2',
                  },
                ]}
              />
            </Card>
            <Card title={t('dbm:blocking.rootBlockers')} data-testid="dbm-root-blockers">
              {data.root_blockers.length === 0 ? (
                <p className="dbm-muted">{t('dbm:blocking.noBlockers')}</p>
              ) : (
                <table className="db-tags">
                  <thead>
                    <tr>
                      <th scope="col">{t('dbm:activity.session')}</th>
                      <th scope="col">{t('dbm:activity.user')}</th>
                      <th scope="col">{t('dbm:activity.application')}</th>
                      <th scope="col">{t('dbm:blocking.maxBlocked')}</th>
                      <th scope="col">{t('dbm:blocking.longest')}</th>
                      <th scope="col">{t('dbm:blocking.seen')}</th>
                      <th scope="col">{t('dbm:activity.statement')}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {data.root_blockers.map((b, i) => {
                      const user = textOrNull(b.user);
                      const application = textOrNull(b.application);
                      return (
                        <tr
                          key={`${b.session_id}-${String(i)}`}
                          data-testid="dbm-root-blocker"
                          data-active={b.active ? 'true' : undefined}
                        >
                          <td className="dbm-mono">
                            <SafeText value={b.session_id} mono />
                            {b.active && (
                              <span
                                className="dbm-lock__role dbm-lock__role--root"
                                data-testid="dbm-root-blocker-active"
                              >
                                {t('dbm:blocking.active')}
                              </span>
                            )}
                          </td>
                          <td>{user === null ? '—' : <SafeText value={user} />}</td>
                          <td>
                            {application === null ? (
                              '—'
                            ) : (
                              <SafeText value={application} maxLines={1} />
                            )}
                          </td>
                          <td className="dbm-num">{format.number(b.max_blocked)}</td>
                          <td className="dbm-num">
                            {b.max_duration_seconds === null
                              ? '—'
                              : format.duration(b.max_duration_seconds * 1000)}
                          </td>
                          <td className="dbm-num">
                            {`${format.time(b.first_seen)} – ${format.time(b.last_seen)}`}
                          </td>
                          <td className="dbm-lock__text">
                            {b.text === null ? (
                              '—'
                            ) : b.signature !== null ? (
                              <Link to={queryHref(b.signature)}>
                                <SafeText value={b.text} maxLines={1} mono />
                              </Link>
                            ) : (
                              <SafeText value={b.text} maxLines={1} mono />
                            )}
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              )}
            </Card>
            <Card title={t('dbm:blocking.waitingQueries')} data-testid="dbm-waiting-queries">
              {data.waiting_queries.length === 0 ? (
                <p className="dbm-muted">{t('dbm:blocking.noWaiting')}</p>
              ) : (
                <table className="db-tags">
                  <thead>
                    <tr>
                      <th scope="col">{t('dbm:activity.statement')}</th>
                      <th scope="col">{t('dbm:blocking.samples')}</th>
                      <th scope="col">{t('dbm:blocking.maxWait')}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {data.waiting_queries.map((w, i) => (
                      <tr key={`${w.signature ?? ''}-${String(i)}`}>
                        <td className="dbm-lock__text">
                          {w.text === null ? (
                            '—'
                          ) : w.signature !== null ? (
                            <Link to={queryHref(w.signature)}>
                              <SafeText value={w.text} maxLines={1} mono />
                            </Link>
                          ) : (
                            <SafeText value={w.text} maxLines={1} mono />
                          )}
                        </td>
                        <td className="dbm-num">{format.number(w.samples)}</td>
                        <td className="dbm-num">
                          {w.max_wait_seconds === null
                            ? '—'
                            : format.duration(w.max_wait_seconds * 1000)}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              )}
            </Card>
          </div>
        );
      }}
    </ReadState>
  );
}

export function WaitsTab({ entityId, range, queryHref }: TabBase) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const [group, setGroup] = useState<WaitGroupKey | 'all'>('all');
  const waits = useDbmRead(
    entityId,
    'waits',
    { from: String(range.from), to: String(range.to) },
    (id, signal) => getDbmWaits(id, range, signal),
  );
  return (
    <ReadState query={waits} variant="chart" data-testid="dbm-waits">
      {() => {
        const data = waits.data?.data;
        if (data === undefined) {
          return null;
        }
        const groups = Object.fromEntries(
          WAIT_GROUPS.map((g) => [g, data.buckets.map((): number | null => null)]),
        ) as Record<WaitGroupKey, (number | null)[]>;
        for (const g of data.groups) {
          const target = groups[parseWaitGroup(g.wait_group)];
          g.series.forEach((v, i) => {
            if (v !== null && Number.isFinite(v)) {
              target[i] = (target[i] ?? 0) + v;
            }
          });
        }
        const load: WaitLoad = { ts: data.buckets, groups };
        const events = data.events
          .filter((e) => group === 'all' || parseWaitGroup(e.wait_group) === group)
          .sort((a, b) => b.load - a.load);
        const queries = data.queries
          .map((q) => ({
            ...q,
            groupLoad:
              group === 'all'
                ? q.load
                : Object.entries(q.by_group).reduce(
                    (sum, [name, v]) =>
                      parseWaitGroup(name) === group && Number.isFinite(v) ? sum + v : sum,
                    0,
                  ),
          }))
          .filter((q) => q.groupLoad > 0)
          .sort((a, b) => b.groupLoad - a.groupLoad);
        return (
          <div className="dbm-panel" data-testid="dbm-waits">
            <ClampNote clamped={waits.data?.clamped ?? null} />
            <Card title={t('dbm:overview.load')} compact>
              <WaitLoadChart
                title={t('dbm:overview.load')}
                load={load}
                range={waits.data?.clamped ?? range}
                data-testid="dbm-waits-chart"
              />
            </Card>
            <div className="dbm-toolbar">
              <Segmented
                ariaLabel={t('dbm:waits.group')}
                value={group}
                options={[
                  { value: 'all', label: t('dbm:waits.all') },
                  ...WAIT_GROUPS.map((g) => ({ value: g, label: t(`dbm:waitGroup.${g}`) })),
                ]}
                onChange={setGroup}
                dense
                data-testid="dbm-waits-group"
              />
            </div>
            <div className="dbm-grid-2">
              <Card title={t('dbm:waits.events')} data-testid="dbm-wait-events">
                {events.length === 0 ? (
                  <p className="dbm-muted">{t('dbm:waits.noEvents')}</p>
                ) : (
                  <table className="db-tags">
                    <thead>
                      <tr>
                        <th scope="col">{t('dbm:waits.event')}</th>
                        <th scope="col">{t('dbm:waits.load')}</th>
                      </tr>
                    </thead>
                    <tbody>
                      {events.slice(0, 50).map((e, i) => {
                        const g = parseWaitGroup(e.wait_group);
                        const name = textOrNull(e.wait_event);
                        return (
                          <tr
                            key={`${e.wait_event}-${String(i)}`}
                            data-testid="dbm-wait-event"
                            data-group={g}
                          >
                            <td>
                              <span className="dbm-legend-item">
                                <span
                                  className={`dbm-swatch dbm-wait-bg--${g}`}
                                  aria-hidden="true"
                                />
                                {name === null ? (
                                  t(`dbm:waitGroup.${g}`)
                                ) : (
                                  <SafeText value={name} mono />
                                )}
                              </span>
                            </td>
                            <td className="dbm-num">{format.number(e.load, 2)}</td>
                          </tr>
                        );
                      })}
                    </tbody>
                  </table>
                )}
              </Card>
              <Card title={t('dbm:waits.queries')} data-testid="dbm-wait-queries">
                {queries.length === 0 ? (
                  <p className="dbm-muted">{t('dbm:waits.noQueries')}</p>
                ) : (
                  <table className="db-tags">
                    <thead>
                      <tr>
                        <th scope="col">{t('dbm:activity.statement')}</th>
                        <th scope="col">{t('dbm:waits.load')}</th>
                      </tr>
                    </thead>
                    <tbody>
                      {queries.slice(0, 50).map((q, i) => (
                        <tr key={`${q.signature ?? ''}-${String(i)}`}>
                          <td className="dbm-lock__text">
                            {q.text === null ? (
                              '—'
                            ) : q.signature !== null ? (
                              <Link to={queryHref(q.signature)}>
                                <SafeText value={q.text} maxLines={1} mono />
                              </Link>
                            ) : (
                              <SafeText value={q.text} maxLines={1} mono />
                            )}
                          </td>
                          <td className="dbm-num">{format.number(q.groupLoad, 2)}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                )}
              </Card>
            </div>
          </div>
        );
      }}
    </ReadState>
  );
}

export function PlansTab({ entityId, range, queryHref }: TabBase) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const [signature, setSignature] = useState<string | null>(null);
  const [planSignature, setPlanSignature] = useState<string | null>(null);
  const queries = useDbmRead(
    entityId,
    'queries',
    { from: String(range.from), to: String(range.to), sort: 'total_time_ms' },
    (id, signal) => getDbmQueries(id, range, { sort: 'total_time_ms:desc' }, signal),
  );
  const options = (queries.data?.data ?? [])
    .filter((q) => !q.other && q.text !== null)
    .slice(0, 50)
    .map((q) => ({ value: q.signature, label: (q.text ?? '').slice(0, 120) }));
  const chosen = signature ?? options[0]?.value ?? null;
  const detail = useDbmRead(
    entityId,
    'query',
    { signature: chosen ?? '', from: String(range.from), to: String(range.to) },
    (id, signal) => getDbmQuery(id, chosen ?? '', range, signal),
    { enabled: chosen !== null },
  );
  const plans = detail.data?.data.plans ?? [];
  const chosenPlan = planSignature ?? plans[0]?.plan_signature ?? null;
  const plan = useDbmRead(
    entityId,
    'plan',
    { plan: chosenPlan ?? '', signature: chosen ?? '' },
    (id, signal) => getDbmPlan(id, chosenPlan ?? '', chosen ?? '', signal),
    { enabled: chosenPlan !== null && chosen !== null },
  );
  const view = useMemo(
    () => (plan.data === undefined ? null : planViewOf(plan.data.data)),
    [plan.data],
  );
  return (
    <div className="dbm-panel" data-testid="dbm-plans">
      <ReadState query={queries} variant="table" data-testid="dbm-plans-queries">
        {() =>
          options.length === 0 ? (
            <p className="dbm-muted">{t('dbm:plans.noQueries')}</p>
          ) : (
            <>
              <div className="dbm-toolbar">
                <Select
                  ariaLabel={t('dbm:plans.query')}
                  value={chosen}
                  options={options}
                  onChange={(v) => {
                    setSignature(v);
                    setPlanSignature(null);
                  }}
                  width="block"
                  searchable
                  data-testid="dbm-plans-query"
                />
                {chosen !== null && (
                  <Link to={queryHref(chosen)} data-testid="dbm-plans-open-query">
                    {t('dbm:plans.openQuery')}
                  </Link>
                )}
              </div>
              <ReadState query={detail} variant="table">
                {() =>
                  plans.length === 0 ? (
                    <p className="dbm-muted" data-testid="dbm-plans-none">
                      {t('dbm:plans.none')}
                    </p>
                  ) : (
                    <PlanList
                      plans={plans}
                      selected={chosenPlan}
                      onSelect={setPlanSignature}
                      format={format}
                    />
                  )
                }
              </ReadState>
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
            </>
          )
        }
      </ReadState>
    </div>
  );
}

/** The plans of one query: cost, relative cost, samples, first and last seen. */
export function PlanList({
  plans,
  selected,
  onSelect,
  format,
}: {
  readonly plans: readonly DbmPlanRef[];
  readonly selected: string | null;
  readonly onSelect: (planSignature: string) => void;
  readonly format: ReturnType<typeof useFormat>;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  return (
    <table className="db-tags" data-testid="dbm-plan-list">
      <caption className="visually-hidden">{t('dbm:plans.title')}</caption>
      <thead>
        <tr>
          <th scope="col">{t('dbm:plans.plan')}</th>
          <th scope="col">{t('dbm:plan.cost')}</th>
          <th scope="col">{t('dbm:plans.relative')}</th>
          <th scope="col">{t('dbm:plan.rows')}</th>
          <th scope="col">{t('dbm:plans.samples')}</th>
          <th scope="col">{t('dbm:plans.firstSeen')}</th>
          <th scope="col">{t('dbm:plans.lastSeen')}</th>
        </tr>
      </thead>
      <tbody>
        {plans.map((p) => (
          <tr
            key={p.plan_signature}
            data-testid="dbm-plan-ref"
            data-selected={selected === p.plan_signature ? 'true' : undefined}
            className={selected === p.plan_signature ? 'dbm-plan-row--selected' : undefined}
          >
            <td>
              <button
                type="button"
                className="dbm-text-button dbm-mono"
                aria-pressed={selected === p.plan_signature}
                onClick={() => {
                  onSelect(p.plan_signature);
                }}
              >
                {p.plan_signature}
              </button>
            </td>
            <td className="dbm-num">
              {p.total_cost === null ? '—' : format.number(p.total_cost, 2)}
            </td>
            <td className="dbm-num" data-testid="dbm-plan-relative">
              {p.relative_cost === null ? '—' : `×${format.number(p.relative_cost, 2)}`}
            </td>
            <td className="dbm-num">
              {p.estimated_rows === null ? '—' : format.number(p.estimated_rows)}
            </td>
            <td className="dbm-num">{format.number(p.samples)}</td>
            <td className="dbm-num">{format.dateTime(p.first_seen)}</td>
            <td className="dbm-num">{format.dateTime(p.last_seen)}</td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}

/**
 * SQL Server's statistics of whole modules (stored procedures, functions, triggers:
 * sys.dm_exec_procedure_stats), most total time first. Names are the engine's, shown as text.
 */
function ProceduresTable({
  entityId,
  range,
}: {
  readonly entityId: string;
  readonly range: DbmRange;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const procedures = useDbmRead(
    entityId,
    'procedures',
    { from: String(range.from), to: String(range.to) },
    (id, signal) => getDbmProcedures(id, range, signal),
  );
  return (
    <ReadState query={procedures} variant="table" data-testid="dbm-procedure-stats">
      {() => {
        const rows: readonly DbmProcedure[] = procedures.data?.data ?? [];
        return (
          <Card title={t('dbm:queries.procedureStats')} data-testid="dbm-procedure-stats">
            <ClampNote clamped={procedures.data?.clamped ?? null} />
            {rows.length === 0 ? (
              <p className="dbm-muted">{t('dbm:queries.noProcedures')}</p>
            ) : (
              <table className="db-tags">
                <caption className="visually-hidden">{t('dbm:queries.procedureStats')}</caption>
                <thead>
                  <tr>
                    <th scope="col">{t('dbm:queries.procedure')}</th>
                    <th scope="col">{t('dbm:queries.procedureType')}</th>
                    <th scope="col">{t('dbm:queries.database')}</th>
                    <th scope="col">{t('dbm:queries.calls')}</th>
                    <th scope="col">{t('dbm:queries.totalTime')}</th>
                    <th scope="col">{t('dbm:queries.avgTime')}</th>
                  </tr>
                </thead>
                <tbody>
                  {rows.map((p, i) => {
                    const schema = textOrNull(p.schema);
                    const database = textOrNull(p.database);
                    return (
                      <tr
                        key={`${p.database}.${p.schema}.${p.name}-${String(i)}`}
                        data-testid="dbm-procedure-stat"
                      >
                        <td className="dbm-lock__text">
                          {schema !== null && (
                            <>
                              <SafeText value={schema} mono />.
                            </>
                          )}
                          <SafeText value={p.name} mono />
                        </td>
                        <td>
                          {p.type === null
                            ? '—'
                            : t(`dbm:queries.procedureTypes.${procedureType(p.type)}`)}
                        </td>
                        <td>{database === null ? '—' : <SafeText value={database} />}</td>
                        <td className="dbm-num">{format.number(p.calls)}</td>
                        <td className="dbm-num">{format.duration(p.total_time_ms)}</td>
                        <td className="dbm-num">
                          {p.avg_ms === null ? '—' : format.duration(p.avg_ms)}
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            )}
          </Card>
        );
      }}
    </ReadState>
  );
}

/** The module kind of a SQL Server type code (P, FN, TR, ...; anything else is "other"). */
function procedureType(type: string): 'procedure' | 'function' | 'trigger' | 'other' {
  switch (type.trim().toUpperCase()) {
    case 'P':
    case 'PC':
    case 'X':
    case 'PROCEDURE':
    case 'SQL_STORED_PROCEDURE':
    case 'CLR_STORED_PROCEDURE':
    case 'EXTENDED_STORED_PROCEDURE':
      return 'procedure';
    case 'FN':
    case 'FS':
    case 'IF':
    case 'TF':
    case 'FT':
    case 'FUNCTION':
    case 'SQL_SCALAR_FUNCTION':
    case 'SQL_INLINE_TABLE_VALUED_FUNCTION':
    case 'SQL_TABLE_VALUED_FUNCTION':
      return 'function';
    case 'TR':
    case 'TA':
    case 'TRIGGER':
    case 'SQL_TRIGGER':
    case 'CLR_TRIGGER':
      return 'trigger';
    default:
      return 'other';
  }
}
