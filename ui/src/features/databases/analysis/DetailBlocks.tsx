// SPDX-License-Identifier: Apache-2.0
//
// The analysis blocks inside one database's screens (docs/26 §2.2 and §2.3, ADR-0011 C-326):
// - the previous period of the queries list (the share of database time and the average latency
//   against the period of the same length before; previousColumns),
// - the blocked minutes of the sessions history: a minute opens its most blocked snapshot,
// - the connection pools of the calling applications and their JDBC issue count,
// - the stored first and last sighting of a recommendation,
// - a query's plans side by side (any two of its plans, the newest two first) and the history of
//   what it blocked and what blocked it,
// - a session's neighbouring snapshots (±1 minute) with the sessions it waits for and the sessions
//   waiting for it.
// Statements, names and session ids are collected text (SafeText, SEC-131).
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import {
  getDbmBlocking,
  useDbmRead,
  type DbmPlanRef,
  type DbmRange,
  type DbmSample,
} from '../../../api/dbm';
import {
  getDbmCallingJdbc,
  getDbmMostBlocked,
  getDbmQueryBlocking,
  getDbmSessionAround,
  useDbmAnalysisRead,
  type DbmFleetRecommendationLike,
  type DbmPreviousPeriod,
} from '../../../api/dbmAnalysis';
import { Card } from '../../../components/Card';
import type { DataTableColumn } from '../../../components/DataTable';
import { SafeText } from '../../../components/SafeText';
import { Select } from '../../../components/Select';
import { useFormat } from '../../../i18n/format';
import { ReadState } from '../dbm/parts';

import { Change } from './parts';
import { PlanCompareLoader } from './PlanCompareView';
import './analysis.css';

// ---------------------------------------------------------------------------------------------
// Queries list: previous period
// ---------------------------------------------------------------------------------------------

/** One query's change against the previous period. */
export interface PreviousCell {
  /** Share of database time now minus the share then, in percentage points (null: unknown). */
  readonly shareDelta: number | null;
  /** Average latency now / then (null: no calls then). */
  readonly avgRatio: number | null;
  /** The query did not run in the previous period. */
  readonly isNew: boolean;
}

/** The previous-period cells of the listed queries (by signature). */
export function previousColumns(
  rows: readonly {
    readonly signature: string;
    readonly totalTimeMs: number | null;
    readonly calls: number | null;
  }[],
  previous: DbmPreviousPeriod,
): Map<string, PreviousCell> {
  const total = rows.reduce((sum, r) => sum + Math.max(0, r.totalTimeMs ?? 0), 0);
  const then = new Map(previous.queries.map((q) => [q.signature, q]));
  const out = new Map<string, PreviousCell>();
  for (const r of rows) {
    const p = then.get(r.signature);
    const share = total > 0 && r.totalTimeMs !== null ? Math.max(0, r.totalTimeMs) / total : null;
    const shareThen =
      p === undefined
        ? 0
        : previous.total_time_ms > 0
          ? p.total_time_ms / previous.total_time_ms
          : null;
    const avg =
      r.calls !== null && r.calls > 0 && r.totalTimeMs !== null ? r.totalTimeMs / r.calls : null;
    const avgThen = p?.avg_ms ?? null;
    out.set(r.signature, {
      shareDelta: share === null || shareThen === null ? null : (share - shareThen) * 100,
      avgRatio: avg === null || avgThen === null || !(avgThen > 0) ? null : avg / avgThen,
      isNew: p === undefined || p.calls === 0,
    });
  }
  return out;
}

/** The share change (percentage points) of a query, or New when it did not run before. */
function ShareChangeCell({ cell }: { readonly cell: PreviousCell | undefined }) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  if (cell === undefined) {
    return <span className="dbm-muted">—</span>;
  }
  if (cell.isNew) {
    return (
      <span className="pill pill--info" data-testid="dbm-query-prev-new">
        {t('dbm:analysis.compare.change.new')}
      </span>
    );
  }
  if (cell.shareDelta === null) {
    return <span className="dbm-muted">—</span>;
  }
  const d = cell.shareDelta;
  return (
    <span className="db-change" data-testid="dbm-query-prev-share" data-delta={d.toFixed(3)}>
      {t('dbm:analysis.detail.points', {
        value: `${d > 0 ? '+' : ''}${format.number(d, Math.abs(d) >= 10 ? 0 : 1)}`,
      })}
    </span>
  );
}

/**
 * The share change and average latency change columns of the queries list (docs/26 §2.2): the
 * listed rows against the previous period of the same length.
 */
export function previousTableColumns<
  Row extends { readonly signature: string; readonly isOther: boolean },
>(
  previous: ReadonlyMap<string, PreviousCell>,
  labels: { readonly share: string; readonly avg: string },
): DataTableColumn<Row>[] {
  const cellOf = (row: Row) => (row.isOther ? undefined : previous.get(row.signature));
  return [
    {
      id: 'share_change',
      header: labels.share,
      value: (row) => cellOf(row)?.shareDelta ?? null,
      width: 110,
      align: 'end',
      hideable: true,
      render: (row) => <ShareChangeCell cell={cellOf(row)} />,
    },
    {
      id: 'avg_change',
      header: labels.avg,
      value: (row) => cellOf(row)?.avgRatio ?? null,
      width: 120,
      align: 'end',
      hideable: true,
      render: (row) => (
        <Change ratio={cellOf(row)?.avgRatio ?? null} data-testid="dbm-query-prev-avg" />
      ),
    },
  ];
}

// ---------------------------------------------------------------------------------------------
// Sessions history: a minute opens its most blocked snapshot
// ---------------------------------------------------------------------------------------------

/** The buckets of a blocked-sessions series with any blocked session, most blocked first. */
export function blockedMinutes(
  buckets: readonly number[],
  blocked: readonly (number | null)[],
  limit = 12,
): { readonly ts: number; readonly blocked: number }[] {
  const out: { ts: number; blocked: number }[] = [];
  buckets.forEach((ts, i) => {
    const v = blocked[i];
    if (typeof v === 'number' && Number.isFinite(v) && v > 0) {
      out.push({ ts, blocked: v });
    }
  });
  return out.sort((a, b) => b.blocked - a.blocked || b.ts - a.ts).slice(0, limit);
}

export function BlockedMinutes({
  entityId,
  range,
  onOpenSnapshot,
}: {
  readonly entityId: string;
  readonly range: DbmRange;
  /** Opens the sessions and locks view at a snapshot. */
  readonly onOpenSnapshot: (ts: number) => void;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const blocking = useDbmRead(
    entityId,
    'blocking',
    { from: String(range.from), to: String(range.to) },
    (id, signal) => getDbmBlocking(id, range, signal),
  );
  const [picked, setPicked] = useState<number | null>(null);
  const data = blocking.data?.data;
  const stepMs = (data?.step_seconds ?? 60) * 1000;
  const minutes = useMemo(
    () => (data === undefined ? [] : blockedMinutes(data.buckets, data.blocked_sessions)),
    [data],
  );
  const bucket = picked === null ? null : { from: picked, to: picked + stepMs };
  const most = useDbmAnalysisRead(
    entityId,
    'most-blocked',
    { from: String(bucket?.from ?? 0), to: String(bucket?.to ?? 0) },
    (id, signal) => getDbmMostBlocked(id, bucket ?? range, signal),
    bucket !== null,
  );
  const snapshot = most.data?.data.snapshot ?? null;
  return (
    <Card
      title={t('dbm:analysis.detail.blockedMinutes')}
      description={t('dbm:analysis.detail.blockedMinutesHint')}
      data-testid="dbm-blocked-minutes"
    >
      <ReadState query={blocking} variant="block">
        {() =>
          minutes.length === 0 ? (
            <p className="dbm-muted" data-testid="dbm-blocked-minutes-none">
              {t('dbm:analysis.detail.noBlockedMinutes')}
            </p>
          ) : (
            <>
              <ul className="db-inline-list" data-testid="dbm-blocked-minutes-list">
                {minutes.map((m) => (
                  <li key={m.ts}>
                    <button
                      type="button"
                      className="pill pill--info"
                      aria-pressed={picked === m.ts}
                      onClick={() => {
                        setPicked(m.ts);
                      }}
                      data-testid="dbm-blocked-minute"
                      data-ts={m.ts}
                    >
                      {t('dbm:analysis.detail.minute', {
                        at: format.dateTime(m.ts),
                        blocked: format.number(m.blocked, 1),
                      })}
                    </button>
                  </li>
                ))}
              </ul>
              {bucket !== null && (
                <ReadState query={most} variant="block">
                  {() =>
                    snapshot === null ? (
                      <p className="dbm-muted" data-testid="dbm-blocked-minute-none">
                        {most.data?.data.retention_exceeded === true
                          ? t('dbm:analysis.day.outOfRetention')
                          : t('dbm:analysis.day.noSnapshot')}
                      </p>
                    ) : (
                      <p
                        className="dbm-facts"
                        data-testid="dbm-blocked-minute-snapshot"
                        data-ts={snapshot.ts}
                      >
                        <span className="dbm-fact">
                          <span className="dbm-fact__label">
                            {t('dbm:analysis.day.snapshotAt')}
                          </span>
                          <span>{format.dateTime(snapshot.ts)}</span>
                        </span>
                        <span className="dbm-fact">
                          <span className="dbm-fact__label">{t('dbm:analysis.day.blocked')}</span>
                          <span className="dbm-num">{format.number(snapshot.blocked)}</span>
                        </span>
                        <button
                          type="button"
                          className="db-area-link-button"
                          onClick={() => {
                            onOpenSnapshot(snapshot.ts);
                          }}
                          data-testid="dbm-blocked-minute-open"
                        >
                          {t('dbm:analysis.day.openSnapshot')}
                        </button>
                      </p>
                    )
                  }
                </ReadState>
              )}
            </>
          )
        }
      </ReadState>
    </Card>
  );
}

// ---------------------------------------------------------------------------------------------
// Calling services: JDBC pools and issues
// ---------------------------------------------------------------------------------------------

export function CallingJdbcSection({
  entityId,
  range,
}: {
  readonly entityId: string;
  readonly range: DbmRange;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const jdbc = useDbmAnalysisRead(
    entityId,
    'jdbc',
    { from: String(range.from), to: String(range.to) },
    (id, signal) => getDbmCallingJdbc(id, range, signal),
  );
  const num = (v: number | null | undefined, digits = 1) =>
    v === null || v === undefined ? '—' : format.number(v, digits);
  return (
    <Card
      title={t('dbm:analysis.detail.jdbc')}
      description={t('dbm:analysis.detail.jdbcHint')}
      data-testid="dbm-callers-jdbc"
    >
      <ReadState query={jdbc} variant="table">
        {() => {
          const apps = jdbc.data?.data ?? [];
          if (apps.length === 0) {
            return (
              <p className="dbm-muted" data-testid="dbm-callers-jdbc-none">
                {t('dbm:analysis.detail.jdbcNone')}
              </p>
            );
          }
          return (
            <table className="db-tags" data-testid="dbm-callers-jdbc-table">
              <caption className="visually-hidden">{t('dbm:analysis.detail.jdbc')}</caption>
              <thead>
                <tr>
                  <th scope="col">{t('dbm:analysis.compare.col.app')}</th>
                  <th scope="col">{t('dbm:analysis.detail.pool')}</th>
                  <th scope="col">{t('dbm:analysis.detail.active')}</th>
                  <th scope="col">{t('dbm:analysis.detail.usage')}</th>
                  <th scope="col">{t('dbm:analysis.detail.waiting')}</th>
                  <th scope="col">{t('dbm:analysis.detail.waits')}</th>
                  <th scope="col">{t('dbm:analysis.detail.issues')}</th>
                </tr>
              </thead>
              <tbody>
                {apps.flatMap((a) => {
                  const pools = a.pools.length === 0 ? [null] : a.pools;
                  return pools.map((p, i) => (
                    <tr
                      key={`${String(a.app_id)}-${p === null ? '-' : String(p.pool)}`}
                      data-testid="dbm-callers-jdbc-row"
                      data-app={a.app_id}
                    >
                      <td>
                        {i === 0 ? (
                          a.app_name === null ? (
                            String(a.app_id)
                          ) : (
                            <SafeText value={a.app_name} />
                          )
                        ) : null}
                      </td>
                      <td>{p === null ? '—' : <SafeText value={p.pool} mono />}</td>
                      <td className="dbm-num" data-testid="dbm-jdbc-active">
                        {p === null
                          ? '—'
                          : `${num(p.active_avg)} / ${num(p.active_max, 0)} / ${num(p.max, 0)}`}
                      </td>
                      <td className="dbm-num" data-testid="dbm-jdbc-usage">
                        {p === null || p.usage_max === null
                          ? '—'
                          : `${format.number(p.usage_max * 100, 0)}%`}
                      </td>
                      <td className="dbm-num">{p === null ? '—' : num(p.waiting_max, 0)}</td>
                      <td className="dbm-num" data-testid="dbm-jdbc-waits">
                        {p === null
                          ? '—'
                          : `${format.number(p.wait_count, 0)} · ${format.duration(p.wait_seconds * 1000)}`}
                      </td>
                      <td className="dbm-num" data-testid="dbm-jdbc-issues">
                        {i === 0
                          ? a.issues === null
                            ? '—'
                            : format.number(a.issues.total, 0)
                          : null}
                      </td>
                    </tr>
                  ));
                })}
              </tbody>
            </table>
          );
        }}
      </ReadState>
    </Card>
  );
}

// ---------------------------------------------------------------------------------------------
// Recommendations: stored sighting
// ---------------------------------------------------------------------------------------------

export function StoredSighting({ rec }: { readonly rec: DbmFleetRecommendationLike }) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  if (rec.first_seen === null) {
    return (
      <p className="dbm-muted" data-testid="dbm-rec-sighting" data-state="new">
        {t('dbm:analysis.detail.notStoredYet')}
      </p>
    );
  }
  return (
    <p className="dbm-muted" data-testid="dbm-rec-sighting" data-state={rec.state ?? 'open'}>
      {t('dbm:analysis.detail.sighting', {
        first: format.dateTime(rec.first_seen),
        last: rec.last_seen === null ? '—' : format.dateTime(rec.last_seen),
      })}
      {rec.state === 'resolved' && (
        <>
          {' · '}
          <span className="pill" data-testid="dbm-rec-resolved">
            {t('dbm:analysis.recs.resolvedAt', {
              at: rec.resolved_at === null ? '—' : format.dateTime(rec.resolved_at),
            })}
          </span>
        </>
      )}
    </p>
  );
}

// ---------------------------------------------------------------------------------------------
// Query detail: plans side by side, blocking history
// ---------------------------------------------------------------------------------------------

/** The two plans compared first: the newest (by last seen) after the one before it. */
export function defaultPlanPair(
  plans: readonly DbmPlanRef[],
): { readonly before: string; readonly after: string } | null {
  if (plans.length < 2) {
    return null;
  }
  const sorted = [...plans].sort((a, b) => b.last_seen - a.last_seen);
  const after = sorted[0];
  const before = sorted[1];
  return after === undefined || before === undefined
    ? null
    : { before: before.plan_signature, after: after.plan_signature };
}

export function QueryPlanCompare({
  entityId,
  signature,
  plans,
}: {
  readonly entityId: string;
  readonly signature: string;
  readonly plans: readonly DbmPlanRef[];
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const pair = defaultPlanPair(plans);
  const [before, setBefore] = useState<string | null>(null);
  const [after, setAfter] = useState<string | null>(null);
  if (pair === null) {
    return null;
  }
  const b = before ?? pair.before;
  const a = after ?? pair.after;
  const options = [...plans]
    .sort((x, y) => y.last_seen - x.last_seen)
    .map((p) => ({
      value: p.plan_signature,
      label: t('dbm:analysis.detail.planOption', {
        plan: p.plan_signature,
        at: format.dateTime(p.last_seen),
      }),
    }));
  return (
    <Card
      title={t('dbm:planCompare.title')}
      description={t('dbm:analysis.detail.planCompareHint')}
      data-testid="dbm-query-plan-compare"
    >
      <div className="db-area-filters">
        <Select<string>
          ariaLabel={t('dbm:planCompare.before')}
          value={b}
          options={options}
          width="md"
          onChange={setBefore}
          data-testid="dbm-plan-compare-before"
        />
        <Select<string>
          ariaLabel={t('dbm:planCompare.after')}
          value={a}
          options={options}
          width="md"
          onChange={setAfter}
          data-testid="dbm-plan-compare-after"
        />
      </div>
      {a === b ? (
        <p className="dbm-muted">{t('dbm:analysis.detail.samePlan')}</p>
      ) : (
        <PlanCompareLoader
          entityId={entityId}
          signature={signature}
          beforePlan={b}
          afterPlan={a}
          data-testid="dbm-query-plan-diff"
        />
      )}
    </Card>
  );
}

export function QueryBlockingHistory({
  entityId,
  signature,
  range,
  queryHref,
  sampleHref,
}: {
  readonly entityId: string;
  readonly signature: string;
  readonly range: DbmRange;
  readonly queryHref: (signature: string) => string;
  readonly sampleHref: (sessionId: string, ts: number) => string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const history = useDbmAnalysisRead(
    entityId,
    'query-blocking',
    { signature, from: String(range.from), to: String(range.to) },
    (id, signal) => getDbmQueryBlocking(id, signature, range, signal),
  );
  const episodeHref = (e: { readonly session_id: string; readonly ts: number }): string =>
    sampleHref(e.session_id, e.ts);
  const ms = (v: number | null | undefined) =>
    v === null || v === undefined ? '—' : format.duration(v);
  return (
    <Card
      title={t('dbm:analysis.detail.blocking')}
      description={t('dbm:analysis.detail.blockingHint')}
      data-testid="dbm-query-blocking"
    >
      <ReadState query={history} variant="table">
        {() => {
          const d = history.data?.data;
          if (d === undefined) {
            return null;
          }
          if (d.blocked.samples === 0 && d.blocking.samples === 0) {
            return (
              <p className="dbm-muted" data-testid="dbm-query-blocking-none">
                {d.retention_exceeded
                  ? t('dbm:analysis.day.outOfRetention')
                  : t('dbm:analysis.detail.blockingNone')}
              </p>
            );
          }
          return (
            <>
              <div className="dbm-facts">
                <span className="dbm-fact" data-testid="dbm-query-blocked-side">
                  <span className="dbm-fact__label">{t('dbm:analysis.detail.wasBlocked')}</span>
                  <span className="dbm-num">
                    {t('dbm:analysis.detail.side', {
                      samples: d.blocked.samples,
                      minutes: d.blocked.minutes,
                      max: ms(d.blocked.max_ms),
                    })}
                  </span>
                </span>
                <span className="dbm-fact" data-testid="dbm-query-blocking-side">
                  <span className="dbm-fact__label">{t('dbm:analysis.detail.blockedOthers')}</span>
                  <span className="dbm-num">
                    {t('dbm:analysis.detail.blockingSide', {
                      samples: d.blocking.samples,
                      minutes: d.blocking.minutes,
                      most: d.blocking.max_blocked,
                    })}
                  </span>
                </span>
              </div>
              {d.counterparts.length > 0 && (
                <table className="db-tags" data-testid="dbm-query-counterparts">
                  <caption className="visually-hidden">
                    {t('dbm:analysis.detail.counterparts')}
                  </caption>
                  <thead>
                    <tr>
                      <th scope="col">{t('dbm:analysis.detail.role')}</th>
                      <th scope="col">{t('dbm:area.queries.col.query')}</th>
                      <th scope="col">{t('dbm:analysis.detail.samples')}</th>
                      <th scope="col">{t('dbm:analysis.col.lastSeen')}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {d.counterparts.map((c) => (
                      <tr
                        key={`${c.role}-${c.signature ?? '-'}`}
                        data-testid="dbm-query-counterpart"
                        data-role={c.role}
                      >
                        <td>{t(`dbm:analysis.detail.roles.${c.role}`)}</td>
                        <td className="dbm-lock__text">
                          {c.signature === null ? (
                            <span className="dbm-muted">
                              {t('dbm:analysis.detail.noStatement')}
                            </span>
                          ) : (
                            <Link to={queryHref(c.signature)} className="dbm-sql-cell">
                              {c.text === null ? (
                                c.signature
                              ) : (
                                <SafeText value={c.text} maxLines={1} mono />
                              )}
                            </Link>
                          )}
                        </td>
                        <td className="dbm-num">{format.number(c.samples)}</td>
                        <td className="dbm-num">{format.dateTime(c.last_seen)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              )}
              {d.episodes.length > 0 && (
                <table className="db-tags" data-testid="dbm-query-episodes">
                  <caption className="visually-hidden">{t('dbm:analysis.detail.episodes')}</caption>
                  <thead>
                    <tr>
                      <th scope="col">{t('dbm:analysis.col.time')}</th>
                      <th scope="col">{t('dbm:analysis.detail.role')}</th>
                      <th scope="col">{t('dbm:activity.session')}</th>
                      <th scope="col">{t('dbm:analysis.detail.others')}</th>
                      <th scope="col">{t('dbm:analysis.detail.wait')}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {d.episodes.slice(0, 50).map((e) => (
                      <tr
                        key={`${String(e.ts)}-${String(e.session_id)}-${e.role}`}
                        data-testid="dbm-query-episode"
                        data-role={e.role}
                      >
                        <td className="dbm-num">
                          <Link to={episodeHref(e)}>{format.dateTime(e.ts)}</Link>
                        </td>
                        <td>{t(`dbm:analysis.detail.episodeRoles.${e.role}`)}</td>
                        <td>
                          <SafeText value={e.session_id} mono />
                        </td>
                        <td>
                          {e.other_sessions.length === 0
                            ? '—'
                            : e.other_sessions.map((s, i) => (
                                <span key={`${String(s)}-${String(i)}`}>
                                  {i > 0 && ', '}
                                  <SafeText value={s} mono />
                                </span>
                              ))}
                        </td>
                        <td className="dbm-num">
                          {ms(e.wait_ms)}
                          {e.wait_event !== null && (
                            <>
                              {' '}
                              <SafeText value={e.wait_event} mono />
                            </>
                          )}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              )}
            </>
          );
        }}
      </ReadState>
    </Card>
  );
}

// ---------------------------------------------------------------------------------------------
// Sample detail: the same session ±1 minute, its blockers and the sessions it blocks
// ---------------------------------------------------------------------------------------------

export function SessionAroundPanel({
  entityId,
  sessionId,
  at,
  sampleHref,
}: {
  readonly entityId: string;
  readonly sessionId: string;
  readonly at: number;
  readonly sampleHref: (sample: DbmSample) => string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const around = useDbmAnalysisRead(
    entityId,
    'session-around',
    { session: sessionId, at: String(at) },
    (id, signal) => getDbmSessionAround(id, sessionId, at, signal),
    at > 0,
  );
  const sessionLink = (s: DbmSample) => (
    <Link to={sampleHref(s)} data-testid="dbm-around-session">
      <SafeText value={s.session_id} mono />
    </Link>
  );
  return (
    <Card
      title={t('dbm:analysis.detail.around')}
      description={t('dbm:analysis.detail.aroundHint')}
      data-testid="dbm-sample-around"
    >
      <ReadState query={around} variant="block">
        {() => {
          const d = around.data?.data;
          if (d === undefined) {
            return null;
          }
          if (d.retention_exceeded) {
            return <p className="dbm-muted">{t('dbm:analysis.day.outOfRetention')}</p>;
          }
          return (
            <>
              <h3 className="dbm-install__purpose">{t('dbm:analysis.detail.timeline')}</h3>
              <ul className="dbm-items" data-testid="dbm-around-samples">
                {d.samples.map((s) => (
                  <li
                    key={s.ts}
                    className="dbm-item"
                    data-testid="dbm-around-sample"
                    data-ts={s.ts}
                    aria-current={s.ts === d.snapshot_ts ? 'true' : undefined}
                  >
                    <Link to={sampleHref(s)}>{format.dateTime(s.ts)}</Link>
                    <span>{t(`dbm:sessionState.${s.state}` as never)}</span>
                    <span>
                      {s.wait_event === '' ? (
                        t(
                          `dbm:waitGroup.${s.wait_group === 'none' ? 'cpu' : s.wait_group}` as never,
                        )
                      ) : (
                        <SafeText value={s.wait_event} mono />
                      )}
                    </span>
                    <span className="dbm-num">
                      {s.statement_elapsed_ms === null
                        ? '—'
                        : format.duration(s.statement_elapsed_ms)}
                    </span>
                  </li>
                ))}
              </ul>
              <h3 className="dbm-install__purpose">{t('dbm:analysis.detail.blockers')}</h3>
              {d.blockers.length === 0 ? (
                <p className="dbm-muted" data-testid="dbm-around-blockers-none">
                  {t('dbm:analysis.detail.noBlockers')}
                </p>
              ) : (
                <ol className="dbm-items" data-testid="dbm-around-blockers">
                  {d.blockers.map((s) => (
                    <li
                      key={String(s.session_id)}
                      className="dbm-item"
                      data-testid="dbm-around-blocker"
                    >
                      {sessionLink(s)}
                      {s.text !== null && <SafeText value={s.text} maxLines={1} mono />}
                    </li>
                  ))}
                </ol>
              )}
              <h3 className="dbm-install__purpose">{t('dbm:analysis.detail.blockedList')}</h3>
              {d.blocked.length === 0 ? (
                <p className="dbm-muted" data-testid="dbm-around-blocked-none">
                  {t('dbm:analysis.detail.noBlocked')}
                </p>
              ) : (
                <ul className="dbm-items" data-testid="dbm-around-blocked">
                  {d.blocked.map((b) => (
                    <li
                      key={String(b.session.session_id)}
                      className="dbm-item"
                      data-testid="dbm-around-blocked-row"
                      data-depth={b.depth}
                    >
                      {sessionLink(b.session)}
                      <span>
                        {b.depth === 1
                          ? t('dbm:analysis.detail.direct')
                          : t('dbm:analysis.detail.indirect', { depth: b.depth })}
                      </span>
                      {b.session.text !== null && (
                        <SafeText value={b.session.text} maxLines={1} mono />
                      )}
                    </li>
                  ))}
                </ul>
              )}
            </>
          );
        }}
      </ReadState>
    </Card>
  );
}
