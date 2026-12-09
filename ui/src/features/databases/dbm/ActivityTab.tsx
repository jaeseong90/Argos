// SPDX-License-Identifier: Apache-2.0
//
// Active sessions of a database (docs/21 §3.3, §8 (2) "활성 세션", §8 (5), ADR-0011 C-306): "Now"
// refreshes the newest snapshot every 10 seconds and says when it last refreshed (a stopped
// refresh is a warning, never old data that looks current); a past time (`at`, from the snapshot
// list or a load-chart column) shows that snapshot and stays put. Lock chains come first when
// anything is blocked (the root blocker is the answer to "who is holding everyone up"); then the
// sessions with state, wait, how long the statement and the transaction have run, who and from
// where, and the statement linked to its query page. Idle sessions are hidden unless asked for,
// except a blocker. Session values are collected data: text only.
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { getDbmActivity, getDbmSnapshots, useDbmRead, type DbmRange } from '../../../api/dbm';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn, type SortSpec } from '../../../components/DataTable';
import { SafeText } from '../../../components/SafeText';
import { Segmented } from '../../../components/Segmented';
import { Select } from '../../../components/Select';
import { useFormat } from '../../../i18n/format';
import { useClock } from '../../../state/useTimeRange';

import { sessionsOf } from './adapters';
import { LockChainTree } from './LockChainTree';
import { ClampNote, Kpi, ReadState, RefreshLine } from './parts';
import {
  countSessions,
  distinctValues,
  elapsedMs,
  filterSessions,
  sortSessions,
  type ActiveSessionView,
  type SessionSortKey,
} from './sessions';

/** The "now" refresh interval (docs/21 §8 (5)). */
export const ACTIVITY_REFRESH_MS = 10_000;

const SORT_IDS: readonly SessionSortKey[] = ['duration', 'transaction', 'id', 'state', 'wait'];

export interface ActivityTabProps {
  readonly entityId: string;
  readonly range: DbmRange;
  /** The snapshot time (epoch ms), or null for "now". */
  readonly at: number | null;
  readonly onAtChange: (at: number | null) => void;
  readonly db: string | null;
  readonly user: string | null;
  readonly q: string | null;
  readonly onFilterChange: (filter: { db?: string | null; user?: string | null }) => void;
  readonly queryHref: (signature: string) => string;
}

export function ActivityTab({
  entityId,
  range,
  at,
  onAtChange,
  db,
  user,
  q,
  onFilterChange,
  queryHref,
}: ActivityTabProps) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const now = useClock(1_000);
  const live = at === null;
  const [includeIdle, setIncludeIdle] = useState(false);
  const [sort, setSort] = useState<{ key: SessionSortKey; desc: boolean }>({
    key: 'duration',
    desc: true,
  });
  const [selected, setSelected] = useState<string | null>(null);
  const activity = useDbmRead(
    entityId,
    'activity',
    { at: at === null ? 'now' : String(at) },
    (id, signal) => getDbmActivity(id, at, signal),
    { refetchMs: live ? ACTIVITY_REFRESH_MS : false },
  );
  const snapshots = useDbmRead(
    entityId,
    'snapshots',
    { from: String(range.from), to: String(range.to) },
    (id, signal) => getDbmSnapshots(id, range, signal),
  );
  const snapshotAt = activity.data?.data.snapshot?.ts ?? at ?? null;
  const sessions = useMemo(
    () =>
      activity.data === undefined ? [] : sessionsOf(activity.data.data.sessions, snapshotAt ?? now),
    [activity.data, snapshotAt, now],
  );
  const counts = useMemo(() => countSessions(sessions), [sessions]);
  const shown = useMemo(
    () =>
      sortSessions(
        filterSessions(sessions, {
          db,
          user,
          q,
          includeIdle,
          includeBackground: includeIdle,
        }),
        sort.key,
        snapshotAt ?? 0,
        sort.desc,
      ),
    [sessions, db, user, q, includeIdle, sort, snapshotAt],
  );
  const snapshotOptions = (snapshots.data?.data ?? [])
    .filter((s) => Number.isFinite(s.ts))
    .slice(-200)
    .reverse()
    .map((s) => ({
      value: String(s.ts),
      label: `${format.dateTime(s.ts)} · ${t('dbm:activity.snapshotCounts', {
        active: s.active,
        blocked: s.blocked,
      })}`,
    }));
  const columns: DataTableColumn<ActiveSessionView>[] = [
    {
      id: 'id',
      header: t('dbm:activity.session'),
      value: (s) => s.id,
      sortable: true,
      width: 96,
      render: (s) => (
        <button
          type="button"
          className="dbm-text-button dbm-mono"
          onClick={() => {
            setSelected(s.id);
          }}
          data-testid="dbm-session-id"
        >
          {s.id}
        </button>
      ),
    },
    {
      id: 'state',
      header: t('dbm:activity.state'),
      value: (s) => s.state,
      sortable: true,
      width: 132,
      render: (s) => (
        <span data-state={s.state}>
          {t(`dbm:sessionState.${s.state}`)}
          {s.blockedBy.length > 0 && (
            <span className="dbm-muted" data-testid="dbm-session-blocked">
              {' · '}
              {t('dbm:activity.blockedBy', { ids: s.blockedBy.join(', ') })}
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'wait',
      header: t('dbm:activity.wait'),
      value: (s) => s.waitEvent ?? s.waitGroup,
      sortable: true,
      width: 180,
      render: (s) =>
        s.waitGroup === null && s.waitEvent === null ? (
          s.state === 'active' ? (
            <span className="dbm-legend-item">
              <span className="dbm-swatch dbm-wait-bg--cpu" aria-hidden="true" />
              {t('dbm:waitGroup.cpu')}
            </span>
          ) : (
            '—'
          )
        ) : (
          <span className="dbm-legend-item">
            {s.waitGroup !== null && (
              <span className={`dbm-swatch dbm-wait-bg--${s.waitGroup}`} aria-hidden="true" />
            )}
            {s.waitEvent !== null ? (
              <SafeText value={s.waitEvent} mono />
            ) : s.waitGroup !== null ? (
              t(`dbm:waitGroup.${s.waitGroup}`)
            ) : null}
          </span>
        ),
    },
    {
      id: 'duration',
      header: t('dbm:activity.duration'),
      value: (s) => elapsedMs(s.statementStart, snapshotAt ?? 0),
      kind: 'ms',
      sortable: true,
      align: 'end',
    },
    {
      id: 'transaction',
      header: t('dbm:activity.transaction'),
      value: (s) => elapsedMs(s.transactionStart, snapshotAt ?? 0),
      kind: 'ms',
      sortable: true,
      align: 'end',
    },
    {
      id: 'user',
      header: t('dbm:activity.user'),
      value: (s) => s.user,
      width: 110,
      render: (s) => (s.user === null ? '—' : <SafeText value={s.user} />),
    },
    {
      id: 'database',
      header: t('dbm:activity.database'),
      value: (s) => s.database,
      width: 110,
      hideable: true,
      render: (s) => (s.database === null ? '—' : <SafeText value={s.database} />),
    },
    {
      id: 'application',
      header: t('dbm:activity.application'),
      value: (s) => s.application,
      width: 140,
      hideable: true,
      render: (s) =>
        s.app !== undefined && s.app !== null ? (
          <Link
            to={`/apps/${String(s.app.appId)}/dashboard`}
            data-testid="dbm-session-app"
            data-app={s.app.appId}
          >
            <SafeText value={s.application ?? s.app.appName} maxLines={1} />
          </Link>
        ) : s.application === null ? (
          '—'
        ) : (
          <SafeText value={s.application} maxLines={1} />
        ),
    },
    {
      id: 'client',
      header: t('dbm:activity.client'),
      value: (s) => s.client,
      width: 120,
      hideable: true,
      defaultHidden: true,
      render: (s) => (s.client === null ? '—' : <SafeText value={s.client} mono />),
    },
    {
      id: 'statement',
      header: t('dbm:activity.statement'),
      value: (s) => s.text,
      grow: 3,
      minWidth: 220,
      render: (s) =>
        s.text === null ? (
          '—'
        ) : s.signature !== null ? (
          <Link
            to={queryHref(s.signature)}
            className="dbm-sql-cell"
            data-testid="dbm-session-query"
          >
            <SafeText value={s.text} maxLines={1} mono />
          </Link>
        ) : (
          <span className="dbm-sql-cell">
            <SafeText value={s.text} maxLines={1} mono />
          </span>
        ),
    },
  ];
  const spec: SortSpec = { id: sort.key, desc: sort.desc };
  const dbOptions = distinctValues(sessions, 'database');
  const userOptions = distinctValues(sessions, 'user');
  return (
    <div className="dbm-panel" data-testid="dbm-activity" data-mode={live ? 'now' : 'past'}>
      <div className="dbm-toolbar">
        <Segmented
          ariaLabel={t('dbm:activity.mode')}
          value={live ? 'now' : 'past'}
          options={[
            { value: 'now', label: t('dbm:activity.now') },
            {
              value: 'past',
              label: t('dbm:activity.past'),
              disabled: snapshotOptions.length === 0 && at === null,
            },
          ]}
          onChange={(mode) => {
            if (mode === 'now') {
              onAtChange(null);
            } else {
              const first = snapshotOptions[0];
              if (first !== undefined) {
                onAtChange(Number(first.value));
              }
            }
          }}
          dense
          data-testid="dbm-activity-mode"
        />
        {!live && (
          <Select
            ariaLabel={t('dbm:activity.snapshot')}
            value={String(at)}
            options={
              !snapshotOptions.some((o) => o.value === String(at))
                ? [{ value: String(at), label: format.dateTime(at) }, ...snapshotOptions]
                : snapshotOptions
            }
            onChange={(value) => {
              onAtChange(Number(value));
            }}
            width="lg"
            dense
            data-testid="dbm-activity-snapshot"
          />
        )}
        {!live && <ClampNote clamped={snapshots.data?.clamped ?? null} />}
        {dbOptions.length > 1 && (
          <Select
            ariaLabel={t('dbm:activity.database')}
            value={db ?? ''}
            options={[
              { value: '', label: t('dbm:activity.allDatabases') },
              ...dbOptions.map((v) => ({ value: v, label: v })),
            ]}
            onChange={(value) => {
              onFilterChange({ db: value === '' ? null : value });
            }}
            dense
            data-testid="dbm-activity-db"
          />
        )}
        {userOptions.length > 1 && (
          <Select
            ariaLabel={t('dbm:activity.user')}
            value={user ?? ''}
            options={[
              { value: '', label: t('dbm:activity.allUsers') },
              ...userOptions.map((v) => ({ value: v, label: v })),
            ]}
            onChange={(value) => {
              onFilterChange({ user: value === '' ? null : value });
            }}
            dense
            data-testid="dbm-activity-user"
          />
        )}
        <label className="dbm-legend-item">
          <input
            type="checkbox"
            checked={includeIdle}
            onChange={(event) => {
              setIncludeIdle(event.target.checked);
            }}
            data-testid="dbm-activity-idle"
          />
          {t('dbm:activity.includeIdle')}
        </label>
        <span className="dbm-toolbar__spacer" />
        {live ? (
          <RefreshLine
            updatedAt={activity.dataUpdatedAt > 0 ? activity.dataUpdatedAt : null}
            now={now}
            intervalMs={ACTIVITY_REFRESH_MS}
            failing={activity.isError}
          />
        ) : (
          snapshotAt !== null && (
            <span className="dbm-refresh" data-testid="dbm-activity-at">
              {t('dbm:activity.snapshotAt', { time: format.dateTime(snapshotAt) })}
            </span>
          )
        )}
      </div>
      <ReadState query={activity} variant="table" data-testid="dbm-activity">
        {() => (
          <>
            <div className="dbm-kpis">
              <Kpi
                label={t('dbm:activity.total')}
                value={format.number(counts.total)}
                data-testid="dbm-activity-total"
              />
              <Kpi
                label={t('dbm:sessionState.active')}
                value={format.number(counts.byState.active)}
              />
              <Kpi
                label={t('dbm:sessionState.idle_in_transaction')}
                value={format.number(counts.byState.idle_in_transaction)}
                tone={counts.byState.idle_in_transaction > 0 ? 'warn' : 'default'}
              />
              <Kpi
                label={t('dbm:activity.blocked')}
                value={format.number(counts.blocked)}
                tone={counts.blocked > 0 ? 'down' : 'default'}
                data-testid="dbm-activity-blocked"
              />
            </div>
            {activity.data?.data.snapshot?.truncated === true && (
              <p className="dbm-muted" data-testid="dbm-activity-truncated">
                {t('dbm:activity.truncated')}
              </p>
            )}
            {counts.blocked > 0 && (
              <Card title={t('dbm:locks.title')} data-testid="dbm-activity-locks">
                <LockChainTree
                  sessions={sessions}
                  at={snapshotAt ?? 0}
                  selectedId={selected}
                  onSelect={setSelected}
                  queryHref={queryHref}
                />
              </Card>
            )}
            <DataTable<ActiveSessionView>
              tableId="dbm-sessions"
              caption={t('dbm:activity.title')}
              columns={columns}
              rows={shown}
              rowKey={(s) => s.id}
              sort={spec}
              onSortChange={(next) => {
                if (next !== null && (SORT_IDS as readonly string[]).includes(next.id)) {
                  setSort({ key: next.id as SessionSortKey, desc: next.desc });
                }
              }}
              empty={{ title: t('dbm:activity.empty'), compact: true }}
              rowAttributes={(s) => ({
                'data-session': s.id,
                'data-selected': selected === s.id ? 'true' : undefined,
              })}
            />
          </>
        )}
      </ReadState>
    </div>
  );
}
