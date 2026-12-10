// SPDX-License-Identifier: Apache-2.0
//
// Live sessions across the databases `/databases/live` (docs/26 §2.1.2, ADR-0011 C-326): "which
// database is in trouble right now, and who is blocking whom". Per database the newest snapshot
// at most 60 s old: active sessions as one bar split by statement elapsed time (the APM active
// screen's thresholds, the viewer's choice first) with the lock waits next to it, sorted by lock
// waits, then the slowest bucket, then active sessions. Below, across the databases: the root
// blockers (how many they block, the longest wait, the masked statement), the longest running
// statements (30 s and more highlighted) and the oldest idle transactions. It refreshes every 10 s
// unless paused; a past point (≤ 15 days) shows each database's newest snapshot at or before it and
// how far before. A bar opens the database's sessions tab at that snapshot, a statement its query
// detail, a session its sample, an application that is an APM application its active
// transactions. Every collected string renders as text (SEC-131).
import { Fragment, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { getDbmActivity, useDbmRead } from '../../../api/dbm';
import {
  LIVE_PAST_MAX,
  useDbmFleetLive,
  type DbmLiveDatabase,
  type DbmLiveSession,
} from '../../../api/dbmFleet';
import { Card } from '../../../components/Card';
import { EmptyState } from '../../../components/EmptyState';
import { Notice } from '../../../components/Notice';
import { PageHeader } from '../../../components/PageHeader';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { hrefWithState } from '../../../routes/navigation';
import { useApps } from '../../../routes/TopBar';
import { DatabasesLiveQ } from '../../../state/urlState';
import { useUrlState } from '../../../state/useUrlState';
import { sessionsOf } from '../dbm/adapters';
import { LockChainTree } from '../dbm/LockChainTree';
import { ReadState } from '../dbm/parts';
import { databasePath, databaseQueryPath, databaseSamplePath, withParam } from '../dbm/paths';

import { AreaScopeBar, useAreaScope } from './areaScope';
import {
  bucketBounds,
  bucketWidths,
  LONG_RUNNING_S,
  liveTotals,
  snapshotState,
  viewerThresholdsMs,
} from './liveModel';
import './area.css';

const BUCKET_CLASSES = ['b0', 'b1', 'b2', 'b3'] as const;

export function DatabasesLivePage() {
  const { t } = useTranslation(['common', 'databases', 'dbm']);
  const format = useFormat();
  const { state, set } = useUrlState(DatabasesLiveQ);
  const { scope, ready } = useAreaScope(state);
  const [paused, setPaused] = useState(false);
  const thresholds = useMemo(() => viewerThresholdsMs(), []);
  const at = state.at ?? null;
  const live = useDbmFleetLive(scope, at, thresholds, !paused && ready);
  const data = live.data?.data;
  const { apps } = useApps();
  const appByName = useMemo(() => {
    const out = new Map<string, number>();
    for (const app of apps) out.set(String(app.name), app.app_id);
    return out;
  }, [apps]);
  const bounds = bucketBounds(data?.thresholds_ms ?? []);
  const bucketLabels = [
    t('dbm:area.live.bucketBelow', { s: format.number(bounds[0]) }),
    t('dbm:area.live.bucketBetween', {
      from: format.number(bounds[0]),
      to: format.number(bounds[1]),
    }),
    t('dbm:area.live.bucketBetween', {
      from: format.number(bounds[1]),
      to: format.number(bounds[2]),
    }),
    t('dbm:area.live.bucketAbove', { s: format.number(bounds[2]) }),
  ];
  const databases = data?.databases ?? [];
  const widest = Math.max(1, ...databases.map((d) => d.active));
  const totals = liveTotals(databases);
  const dbRow =
    state.db === undefined ? null : (databases.find((d) => d.entity_id === state.db) ?? null);

  const sessionsHref = (entityId: string, snapshot: number | null): string => {
    const base = withParam(hrefWithState(databasePath(entityId), state), 'tab', 'sessions');
    return snapshot === null ? base : withParam(base, 'at', new Date(snapshot).toISOString());
  };
  const queryHref = (entityId: string, signature: string): string =>
    hrefWithState(databaseQueryPath(entityId, signature), state);
  const sampleHref = (s: DbmLiveSession): string =>
    withParam(
      hrefWithState(databaseSamplePath(s.entity_id, s.session_id), state),
      'ts',
      String(s.snapshot_at),
    );

  const pickPast = (value: string): void => {
    if (value === '') {
      set({ at: undefined });
      return;
    }
    const ms = Date.parse(value);
    if (Number.isFinite(ms)) {
      const now = Date.now();
      set({ at: Math.min(now, Math.max(now - LIVE_PAST_MAX, ms)) });
    }
  };

  return (
    <section
      className="db-area db-live"
      aria-labelledby="db-live-title"
      data-testid="db-live-page"
      aria-busy={live.isFetching}
    >
      <PageHeader
        title={t('dbm:area.live.title')}
        titleId="db-live-title"
        description={t('dbm:area.live.description')}
        actions={
          <span className="db-area-actions">
            <label className="db-area-at">
              <span>{t('dbm:area.live.at')}</span>
              <input
                type="datetime-local"
                step={1}
                value={at === null ? '' : localInput(at)}
                onChange={(e) => {
                  pickPast(e.target.value);
                }}
                data-testid="db-live-at"
              />
            </label>
            {at !== null && (
              <button
                type="button"
                className="control-button"
                onClick={() => {
                  set({ at: undefined });
                }}
                data-testid="db-live-now"
              >
                {t('dbm:area.live.now')}
              </button>
            )}
            <button
              type="button"
              className="control-button"
              aria-pressed={paused}
              disabled={at !== null}
              onClick={() => {
                setPaused((p) => !p);
              }}
              data-testid="db-live-pause"
            >
              {paused ? t('dbm:area.live.resume') : t('dbm:area.live.pause')}
            </button>
          </span>
        }
      />
      <AreaScopeBar state={state} set={(next) => set(next)} db={dbRow} />
      <p className="db-area-status" role="status" data-testid="db-live-status">
        {at !== null
          ? t('dbm:area.live.pastPoint', { time: format.dateTime(at) })
          : paused
            ? t('dbm:area.live.paused')
            : data === undefined
              ? t('common:component.loading.label')
              : t('dbm:area.live.updated', { time: format.time(data.at) })}
      </p>
      {live.data?.truncated === true && (
        <Notice tone="warn" data-testid="db-live-truncated">
          {t('dbm:area.truncated')}
        </Notice>
      )}
      <Card title={t('dbm:area.live.databases')} data-testid="db-live-databases">
        <ReadState query={live} variant="table" data-testid="db-live-read">
          {() =>
            databases.length === 0 ? (
              <EmptyState
                title={t('dbm:area.none')}
                description={t('dbm:area.noneHint')}
                data-testid="db-live-empty"
              />
            ) : (
              <>
                <p className="db-live-totals" data-testid="db-live-totals">
                  {t('dbm:area.live.totals', {
                    dbs: totals.withSnapshot,
                    active: totals.active,
                    lockWaits: totals.lockWaits,
                    slowest: totals.slowest,
                    above: format.number(bounds[2]),
                  })}
                </p>
                <ul className="db-live-legend" aria-label={t('dbm:area.live.legend')}>
                  {bucketLabels.map((label, i) => (
                    <li
                      key={label}
                      className={`db-live-legend__item db-live-seg--${BUCKET_CLASSES[i] ?? 'b0'}`}
                    >
                      <span className="db-live-swatch" aria-hidden="true" />
                      {label}
                    </li>
                  ))}
                </ul>
                <table className="db-tags db-live-table" data-testid="db-live-db-table">
                  <caption className="visually-hidden">{t('dbm:area.live.databases')}</caption>
                  <thead>
                    <tr>
                      <th scope="col">{t('dbm:area.col.database')}</th>
                      <th scope="col">{t('dbm:area.live.col.active')}</th>
                      <th scope="col">{t('dbm:area.live.col.lockWaits')}</th>
                      <th scope="col">{t('dbm:area.live.col.longest')}</th>
                      <th scope="col">{t('dbm:area.live.col.idle')}</th>
                      <th scope="col">{t('dbm:area.live.col.snapshot')}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {databases.map((d) => (
                      <DatabaseRow
                        key={d.entity_id}
                        db={d}
                        widest={widest}
                        labels={bucketLabels}
                        href={sessionsHref(d.entity_id, d.snapshot_at)}
                      />
                    ))}
                  </tbody>
                </table>
              </>
            )
          }
        </ReadState>
      </Card>
      <Card title={t('dbm:area.live.blockers')} data-testid="db-live-blockers">
        <ReadState query={live} variant="table">
          {() => (
            <SessionTable
              rows={data?.root_blockers ?? []}
              kind="blocker"
              empty={t('dbm:area.live.noBlockers')}
              queryHref={queryHref}
              sampleHref={sampleHref}
              appByName={appByName}
              testId="db-live-blocker"
            />
          )}
        </ReadState>
      </Card>
      <div className="db-area-grid">
        <Card title={t('dbm:area.live.longRunning')} data-testid="db-live-long">
          <ReadState query={live} variant="table">
            {() => (
              <SessionTable
                rows={data?.long_running ?? []}
                kind="running"
                empty={t('dbm:area.live.noLong')}
                queryHref={queryHref}
                sampleHref={sampleHref}
                appByName={appByName}
                testId="db-live-long-row"
              />
            )}
          </ReadState>
        </Card>
        <Card title={t('dbm:area.live.idle')} data-testid="db-live-idle">
          <ReadState query={live} variant="table">
            {() => (
              <SessionTable
                rows={data?.idle_in_transaction ?? []}
                kind="idle"
                empty={t('dbm:area.live.noIdle')}
                queryHref={queryHref}
                sampleHref={sampleHref}
                appByName={appByName}
                testId="db-live-idle-row"
              />
            )}
          </ReadState>
        </Card>
      </div>
    </section>
  );
}

/** One database: its bar of active sessions by elapsed bucket and its counts. */
function DatabaseRow({
  db,
  widest,
  labels,
  href,
}: {
  readonly db: DbmLiveDatabase;
  readonly widest: number;
  readonly labels: readonly string[];
  readonly href: string;
}) {
  const { t } = useTranslation(['common', 'databases', 'dbm']);
  const format = useFormat();
  const snapshot = snapshotState(db);
  const widths = bucketWidths(db.buckets, widest);
  const described = db.buckets.map((n, i) => `${labels[i] ?? ''}: ${format.number(n)}`).join(', ');
  return (
    <tr data-testid="db-live-db" data-entity={db.entity_id} data-snapshot={snapshot}>
      <th scope="row">
        <Link to={href} data-testid="db-live-db-link">
          <SafeText value={db.name} />
        </Link>{' '}
        <span className="dbm-muted">{t(`databases:vendor.${db.engine}`)}</span>
      </th>
      <td>
        {snapshot === 'none' ? (
          <span className="dbm-muted">—</span>
        ) : (
          <Link
            to={href}
            className="db-live-bar"
            aria-label={t('dbm:area.live.barLabel', { active: db.active, buckets: described })}
            data-testid="db-live-bar"
          >
            {widths.map((w, i) =>
              (db.buckets[i] ?? 0) > 0 ? (
                <span
                  key={BUCKET_CLASSES[i]}
                  className={`db-live-seg db-live-seg--${BUCKET_CLASSES[i] ?? 'b0'}`}
                  style={{ width: `${String(Math.max(w, 2))}%` }}
                  data-testid={`db-live-seg-${String(i)}`}
                  data-count={db.buckets[i]}
                />
              ) : null,
            )}
            <span className="db-live-bar__count dbm-num">{format.number(db.active)}</span>
          </Link>
        )}
      </td>
      <td className="dbm-num" data-testid="db-live-lock-waits">
        {snapshot === 'none' ? (
          '—'
        ) : db.lock_waits > 0 ? (
          <span className="pill pill--warn">
            {t('dbm:area.live.lockWaits', { count: db.lock_waits })}
          </span>
        ) : (
          format.number(0)
        )}
      </td>
      <td className="dbm-num">
        {db.longest_running_seconds === null
          ? '—'
          : format.duration(db.longest_running_seconds * 1000)}
      </td>
      <td className="dbm-num">
        {db.idle_in_transaction === 0
          ? format.number(0)
          : t('dbm:area.live.idleCount', {
              count: db.idle_in_transaction,
              age:
                db.idle_in_transaction_seconds === null
                  ? '—'
                  : format.duration(db.idle_in_transaction_seconds * 1000),
            })}
      </td>
      <td data-testid="db-live-snapshot">
        {snapshot === 'none'
          ? t('dbm:area.live.noSnapshot')
          : snapshot === 'late'
            ? t('dbm:area.live.gap', { s: db.gap_seconds ?? 0 })
            : format.time(db.snapshot_at ?? 0)}
        {db.truncated && (
          <span className="pill pill--warn" data-testid="db-live-db-truncated">
            {t('dbm:area.live.snapshotTruncated')}
          </span>
        )}
      </td>
    </tr>
  );
}

/** Root blockers, long statements or idle transactions across the databases. */
function SessionTable({
  rows,
  kind,
  empty,
  queryHref,
  sampleHref,
  appByName,
  testId,
}: {
  readonly rows: readonly DbmLiveSession[];
  readonly kind: 'blocker' | 'running' | 'idle';
  readonly empty: string;
  readonly queryHref: (entityId: string, signature: string) => string;
  readonly sampleHref: (s: DbmLiveSession) => string;
  readonly appByName: ReadonlyMap<string, number>;
  readonly testId: string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const [expanded, setExpanded] = useState<string | null>(null);
  if (rows.length === 0) {
    return (
      <p className="dbm-muted" data-testid={`${testId}-none`}>
        {empty}
      </p>
    );
  }
  return (
    <table className="db-tags db-live-sessions">
      <thead>
        <tr>
          <th scope="col">{t('dbm:area.col.database')}</th>
          <th scope="col">{t('dbm:area.live.col.session')}</th>
          {kind === 'blocker' && <th scope="col">{t('dbm:area.live.col.blocked')}</th>}
          <th scope="col">
            {kind === 'idle' ? t('dbm:area.live.col.txAge') : t('dbm:area.live.col.elapsed')}
          </th>
          {kind === 'blocker' && <th scope="col">{t('dbm:area.live.col.longestWait')}</th>}
          {kind === 'blocker' && <th scope="col">{t('dbm:area.live.col.txAge')}</th>}
          <th scope="col">{t('dbm:area.live.col.statement')}</th>
          <th scope="col">{t('dbm:area.live.col.app')}</th>
          <th scope="col">{t('dbm:area.live.col.client')}</th>
        </tr>
      </thead>
      <tbody>
        {rows.map((s) => {
          const elapsed = kind === 'idle' ? s.transaction_seconds : s.statement_seconds;
          const long = kind === 'running' && (s.statement_seconds ?? 0) >= LONG_RUNNING_S;
          const appId = s.application === null ? undefined : appByName.get(String(s.application));
          const key = `${s.entity_id}-${String(s.session_id)}`;
          const open = expanded === key;
          return (
            <Fragment key={key}>
              <tr
                data-testid={testId}
                data-entity={s.entity_id}
                data-session={sessionKey(s)}
                data-long={long ? 'true' : undefined}
                className={long ? 'db-live-long' : undefined}
              >
                <td>
                  {kind === 'blocker' && (
                    <button
                      type="button"
                      className="db-cluster-toggle"
                      aria-expanded={open}
                      aria-label={t('dbm:area.live.chain')}
                      onClick={() => {
                        setExpanded(open ? null : key);
                      }}
                      data-testid={`${testId}-expand`}
                    />
                  )}
                  <SafeText value={s.entity_name} />
                </td>
                <td>
                  <Link to={sampleHref(s)} data-testid={`${testId}-session`}>
                    <SafeText value={s.session_id} mono />
                  </Link>
                  {s.waiting && (
                    <span className="pill pill--warn">{t('dbm:area.live.waiting')}</span>
                  )}
                </td>
                {kind === 'blocker' && (
                  <td className="dbm-num" data-testid={`${testId}-blocked`}>
                    {format.number(s.blocked ?? 0)}
                  </td>
                )}
                <td className="dbm-num">
                  {elapsed === null ? '—' : format.duration(elapsed * 1000)}
                  {long && <span className="pill pill--warn">{t('dbm:area.live.long')}</span>}
                </td>
                {kind === 'blocker' && (
                  <td className="dbm-num">
                    {s.longest_wait_seconds === null
                      ? '—'
                      : format.duration(s.longest_wait_seconds * 1000)}
                  </td>
                )}
                {kind === 'blocker' && (
                  <td className="dbm-num" data-testid={`${testId}-tx-age`}>
                    {s.transaction_seconds === null
                      ? '—'
                      : format.duration(s.transaction_seconds * 1000)}
                  </td>
                )}
                <td className="dbm-lock__text">
                  {s.signature === null ? (
                    s.text === null ? (
                      '—'
                    ) : (
                      <SafeText value={s.text} mono />
                    )
                  ) : (
                    <Link to={queryHref(s.entity_id, s.signature)} data-testid={`${testId}-query`}>
                      {s.text === null ? s.signature : <SafeText value={s.text} mono />}
                    </Link>
                  )}
                </td>
                <td>
                  {appId === undefined ? (
                    <SafeText value={s.application} />
                  ) : (
                    <Link to={`/apps/${String(appId)}/active`} data-testid={`${testId}-app`}>
                      <SafeText value={s.application} />
                    </Link>
                  )}
                </td>
                <td>
                  <SafeText value={s.client} mono />
                </td>
              </tr>
              {open && (
                <tr data-testid={`${testId}-chain`}>
                  <td colSpan={10}>
                    <BlockerChain
                      entityId={s.entity_id}
                      at={s.snapshot_at}
                      session={s}
                      queryHref={(sig) => queryHref(s.entity_id, sig)}
                    />
                  </td>
                </tr>
              )}
            </Fragment>
          );
        })}
      </tbody>
    </table>
  );
}

/**
 * The session id of a row for its data attribute (E2E and tests find the row by it). Session ids
 * of the engines are numbers or short tokens (PostgreSQL pid, MySQL thread id, SQL Server spid,
 * Oracle "sid,serial#"); anything else stays out of attributes (SEC-60).
 */
function sessionKey(s: { readonly session_id: string }): string | undefined {
  return /^[0-9A-Za-z,:._-]{1,64}$/.test(s.session_id) ? s.session_id : undefined;
}

/** The lock chains of a database at one snapshot, the blocker selected (the sessions tab's tree). */
function BlockerChain({
  entityId,
  at,
  session,
  queryHref,
}: {
  readonly entityId: string;
  readonly at: number;
  /** The selected blocker (its id is compared with the tree's sessions, never rendered here). */
  readonly session: { readonly session_id: string };
  readonly queryHref: (signature: string) => string;
}) {
  const selectedId = session.session_id;
  const activity = useDbmRead(entityId, 'activity', { at: String(at) }, (id, signal) =>
    getDbmActivity(id, at, signal),
  );
  const snapshotAt = activity.data?.data.snapshot?.ts ?? at;
  const sessions = useMemo(
    () => (activity.data === undefined ? [] : sessionsOf(activity.data.data.sessions, snapshotAt)),
    [activity.data, snapshotAt],
  );
  return (
    <ReadState query={activity} variant="block">
      {() => (
        <LockChainTree
          sessions={sessions}
          at={snapshotAt}
          selectedId={selectedId}
          queryHref={queryHref}
          data-testid="db-live-chain-tree"
        />
      )}
    </ReadState>
  );
}

/** A `datetime-local` value of epoch ms (browser time zone, seconds). */
function localInput(ms: number): string {
  const d = new Date(ms);
  const pad = (n: number): string => String(n).padStart(2, '0');
  return `${String(d.getFullYear())}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}
