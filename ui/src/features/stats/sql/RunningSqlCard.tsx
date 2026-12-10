// SPDX-License-Identifier: Apache-2.0
//
// "Running now" card above the SQL Top N (docs/15 §9.13 "SQL 통계", ADR-0010 C-265 (4)): the
// requests of the application's latest active snapshot that are running a SQL statement, grouped by
// statement (runningSql.ts), with how many run it, the longest elapsed time and the instances, and
// the "possible lock wait" badge (≥ 3 concurrent requests and ≥ 3 s). When database monitoring
// covers a database the application calls, the badge opens the live sessions of those databases
// (who blocks whom, docs/26 §2.4, ADR-0011 C-326); otherwise its tooltip says the locks inside the
// database are not collected. Data as on the active
// screen (useActiveSnapshot): `GET /apps/{appId}/active?kind=ALL` first, then every `active` push
// replaces it (5 s), REST polling while the socket is silent. A group opens the active screen
// filtered to state SQL. The statement is collected text: SafeText only.
// When nothing runs, the card is one muted line (`data-state="empty"`) instead of a large empty
// state, so the Top N stays near the top (ADR-0010 C-271).
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate } from 'react-router';

import { useDbmFleetStatus } from '../../../api/dbmFleet';
import { errorInfo } from '../../../api/errors';
import { untrusted } from '../../../api/untrusted';
import { Card } from '../../../components/Card';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { ErrorState } from '../../../components/ErrorState';
import { Hint } from '../../../components/Hint';
import { InstanceName } from '../../../components/InstanceName';
import { NavIcon } from '../../../components/NavIcon';
import { SafeLink } from '../../../components/SafeLink';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import type { CommonState } from '../../../state/urlState';
import { asOfSeconds } from '../../active/model';
import { useActiveSnapshot } from '../../active/useActiveSnapshot';
import { StatusPill } from '../../overview/StatusPill';
import { activeStateHref } from '../common/links';

import {
  RUNNING_SQL_MAX_GROUPS,
  RUNNING_SQL_STATE,
  runningSql,
  type RunningSqlGroup,
} from './runningSql';

import './runningSql.css';

export interface RunningSqlCardProps {
  readonly appId: number;
  /** The carried keys of the SQL list (range, kind, environment, kiosk). */
  readonly carried: Partial<CommonState>;
}

/** Instances of a group: up to two names, then "+N". */
const SHOWN_INSTANCES = 2;

export function RunningSqlCard({ appId, carried }: RunningSqlCardProps) {
  const { t } = useTranslation(['common', 'stats']);
  const format = useFormat();
  const navigate = useNavigate();
  const snapshot = useActiveSnapshot(appId);
  const shown = snapshot.latest;
  const running = useMemo(() => runningSql(shown?.data), [shown]);
  const href = activeStateHref(appId, carried, RUNNING_SQL_STATE);
  const groups = running.groups.slice(0, RUNNING_SQL_MAX_GROUPS);
  const more = running.groups.length - groups.length;
  // Monitored databases this application calls: the badge then opens their live sessions.
  const dbScope = useMemo(() => ({ caller: appId }), [appId]);
  const anyLockWait = running.groups.some((g) => g.lockWait);
  const monitoredDbs = useDbmFleetStatus(dbScope, anyLockWait).data?.data.monitored ?? 0;
  const liveHref = `/databases/live?caller=${String(appId)}`;

  const columns = useMemo<DataTableColumn<RunningSqlGroup>[]>(
    () => [
      {
        id: 'sql',
        header: t('stats:columns.sql'),
        value: (group) => group.sql ?? t('stats:sqlRunning.noText'),
        mono: true,
        maxLines: 1,
        hideable: false,
        render: (group) => <SafeText value={group.sql ?? t('stats:sqlRunning.noText')} mono />,
      },
      {
        id: 'count',
        header: t('stats:sqlRunning.count'),
        kind: 'count',
        value: (group) => group.count,
        width: 96,
      },
      {
        id: 'longest_ms',
        header: t('stats:sqlRunning.longest'),
        kind: 'ms',
        value: (group) => group.longestMs,
        width: 110,
      },
      {
        id: 'instances',
        header: t('stats:sqlRunning.instances'),
        value: (group) => group.instances.length,
        width: 200,
        render: (group) => {
          const named = group.instances.slice(0, SHOWN_INSTANCES);
          const rest = group.instances.length - named.length;
          return (
            <span className="running-sql__instances" data-testid="stats-sql-running-instances">
              {named.map((instance, index) => (
                <span key={instance.instanceId}>
                  {index > 0 ? ', ' : null}
                  {/* Pods of one application differ at the end (audit X-01). */}
                  <InstanceName name={instance.name ?? untrusted(String(instance.instanceId))} />
                </span>
              ))}
              {rest > 0 ? (
                <span>{t('stats:sqlRunning.moreInstances', { count: rest })}</span>
              ) : null}
            </span>
          );
        },
      },
      {
        id: 'lock_wait',
        header: t('stats:sqlRunning.signal'),
        value: (group) => (group.lockWait ? t('stats:sqlRunning.lockWait') : null),
        width: 170,
        render: (group) =>
          group.lockWait ? (
            monitoredDbs > 0 ? (
              <Hint title={t('stats:sqlRunning.lockWaitLiveTip')}>
                <Link
                  className="running-sql__lock"
                  to={liveHref}
                  onClick={(e) => {
                    e.stopPropagation();
                  }}
                  data-testid="stats-sql-lock-wait"
                  data-live="true"
                >
                  <StatusPill
                    tone="warn"
                    label={t('stats:sqlRunning.lockWait')}
                    description={t('stats:sqlRunning.lockWaitLiveTip')}
                  />
                </Link>
              </Hint>
            ) : (
              <Hint title={t('stats:sqlRunning.lockWaitTip')}>
                <span className="running-sql__lock" data-testid="stats-sql-lock-wait">
                  <StatusPill
                    tone="warn"
                    label={t('stats:sqlRunning.lockWait')}
                    description={t('stats:sqlRunning.lockWaitTip')}
                  />
                </span>
              </Hint>
            )
          ) : null,
      },
    ],
    [t, monitoredDbs, liveHref],
  );

  let state: 'loading' | 'error' | 'empty' | 'ready';
  if (shown === null) {
    state = snapshot.query.isError ? 'error' : 'loading';
  } else {
    state = running.groups.length === 0 ? 'empty' : 'ready';
  }
  const age = shown === null ? null : asOfSeconds(shown, snapshot.now);
  const onNavigate = (path: string): void => {
    void navigate(path);
  };

  let body;
  switch (state) {
    case 'loading':
      body = (
        <div
          className="running-sql__skeleton"
          aria-hidden="true"
          data-testid="stats-sql-running-loading"
        >
          <span className="running-sql__skeleton-bar" />
          <span className="running-sql__skeleton-bar" />
        </div>
      );
      break;
    case 'error':
      body = (
        <ErrorState
          compact
          error={errorInfo(snapshot.query.error)}
          onRetry={() => {
            void snapshot.query.refetch();
          }}
          data-testid="stats-sql-running-error"
        />
      );
      break;
    case 'empty':
      body = null;
      break;
    case 'ready':
      body = (
        <>
          <DataTable
            tableId="stats-sql-running"
            caption={t('stats:sqlRunning.title')}
            columns={columns}
            rows={groups}
            rowKey={(group) => group.sql ?? ''}
            dataComplete
            density="dense"
            onRowOpen={() => {
              onNavigate(href);
            }}
            openOnClick
            rowAttributes={(group) => ({
              'data-count': String(group.count),
              'data-longest': String(group.longestMs),
              'data-lock-wait': group.lockWait ? 'true' : 'false',
            })}
          />
          {more > 0 ? (
            <p className="running-sql__more" data-testid="stats-sql-running-more">
              {t('stats:sqlRunning.moreStatements', { count: more })}
            </p>
          ) : null}
        </>
      );
      break;
  }

  const asOf = (
    <span data-testid="stats-sql-running-as-of">
      {snapshot.staleSeconds !== null
        ? t('stats:sqlRunning.stale', { seconds: format.number(snapshot.staleSeconds) })
        : age === null
          ? t('stats:sqlRunning.subtitle')
          : t(age < 1 ? 'stats:sqlRunning.asOfNow' : 'stats:sqlRunning.asOf', {
              count: running.requests,
              requests: format.number(running.requests),
              seconds: format.number(age),
            })}
    </span>
  );
  const openLink = (
    <SafeLink
      href={href}
      onNavigate={onNavigate}
      className="running-sql__link"
      data-testid="stats-sql-running-open"
    >
      {t('stats:sqlRunning.openActive')}
    </SafeLink>
  );

  // One root element in every state: a test (or a screen reader) holding it sees the state change.
  return (
    <div data-testid="stats-sql-running" data-state={state} data-requests={running.requests}>
      {state === 'empty' ? (
        <section className="running-sql-strip" aria-label={t('stats:sqlRunning.title')}>
          <span className="running-sql-strip__icon" aria-hidden="true">
            <NavIcon name="sql" />
          </span>
          <span className="running-sql-strip__text" data-testid="stats-sql-running-empty">
            {t('stats:sqlRunning.emptyTitle')}
          </span>
          <span className="running-sql-strip__age">{asOf}</span>
          {openLink}
        </section>
      ) : (
        <Card
          className="running-sql"
          title={t('stats:sqlRunning.title')}
          description={asOf}
          actions={openLink}
          flush={state === 'ready'}
        >
          {body}
        </Card>
      )}
    </div>
  );
}
