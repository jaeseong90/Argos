// SPDX-License-Identifier: Apache-2.0
//
// Profiling tab of the instance detail (F-A18, ADR-0010 C-279 (6), docs/15 §9.8): an
// administrator starts a profiling session on this instance (method patterns `<class glob>#<method
// glob>`, one per line, at most 50, checked as typed; a duration of 1 to 30 minutes), sees the
// running session with its remaining time and stops it early; operators and administrators read
// the sessions of the instance and the per-method summary of the selected one (calls, total,
// average and largest time, transactions, a link to the transaction with the slowest call). The
// agent ends a session by itself when its time is up, also without the server.
//
// The instance page chose this tab rather than the application page: a session is retransformed in
// one JVM, and its summary reads that instance's transactions (decision recorded in docs/15 §9.8).
// Method names in the summary are collected strings (SafeText, no title attribute).
import type { TFunction } from 'i18next';
import { useEffect, useId, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { errorInfo, isApiError } from '../../../api/errors';
import {
  isLiveSession,
  methodItemProblem,
  parseMethodItems,
  PROFILING_DEFAULT_MINUTES,
  PROFILING_MAX_METHODS,
  PROFILING_MAX_MINUTES,
  PROFILING_MIN_MINUTES,
  useProfilingSessions,
  useProfilingSummary,
  useStartProfiling,
  useStopProfiling,
  type ProfilingMethodSummary,
  type ProfilingSession,
} from '../../../api/profiling';
import { untrusted } from '../../../api/untrusted';
import { DataTable, type DataTableColumn } from '../../../components/DataTable';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { useCan } from '../../../state/permissions';
import { MISSING_DASH } from '../../../utils/missing';
import { transactionHref } from '../../stats/common/links';

import './profiling.css';

export interface ProfilingTabProps {
  readonly appId: number;
  readonly instanceId: number;
}

/** Durations offered (minutes). */
export const PROFILING_DURATIONS = [1, 5, 10, 15, 30] as const;

/** The form's problems: per line, and the count. */
export interface FormCheck {
  readonly items: readonly string[];
  readonly problems: readonly { readonly line: number; readonly kind: 'format' | 'forbidden' }[];
  readonly tooMany: boolean;
}

/** Checks the textarea of method patterns (the server checks again). */
export function checkMethods(text: string): FormCheck {
  const items = parseMethodItems(text);
  const problems: { line: number; kind: 'format' | 'forbidden' }[] = [];
  items.forEach((item, index) => {
    const kind = methodItemProblem(item);
    if (kind !== null) {
      problems.push({ line: index + 1, kind });
    }
  });
  return { items, problems, tooMany: items.length > PROFILING_MAX_METHODS };
}

function useNow(live: boolean): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    if (!live) {
      return undefined;
    }
    const id = setInterval(() => {
      setNow(Date.now());
    }, 1_000);
    return () => {
      clearInterval(id);
    };
  }, [live]);
  return now;
}

/** Session states (docs/14 §4.10). */
const SESSION_STATUSES = [
  'starting',
  'active',
  'stopping',
  'stopped',
  'expired',
  'failed',
] as const;
type SessionStatus = (typeof SESSION_STATUSES)[number];

function statusKey(status: string): SessionStatus | 'unknown' {
  return (SESSION_STATUSES as readonly string[]).includes(status)
    ? (status as SessionStatus)
    : 'unknown';
}

function errorText(t: TFunction<['common', 'commands']>, error: unknown): string {
  if (!isApiError(error)) {
    return t('commands:profiling.error.other');
  }
  const reason = error.details[0]?.reason ?? '';
  if (reason === 'profiling_not_allowed' || reason === 'profiling_running') {
    return t(`commands:profiling.error.${reason}`);
  }
  if (reason === 'forbidden_pattern') {
    return t('commands:profiling.error.forbidden_pattern');
  }
  switch (error.code) {
    case 'instance_offline':
      return t('commands:profiling.error.instance_offline');
    case 'forbidden':
      return t('commands:profiling.error.forbidden');
    case 'invalid_state':
      return t('commands:profiling.error.invalid_state');
    default:
      return t('commands:profiling.error.other');
  }
}

export function ProfilingTab({ appId, instanceId }: ProfilingTabProps) {
  const { t } = useTranslation(['common', 'commands']);
  const format = useFormat();
  const canManage = useCan('profiling.manage');
  const canView = useCan('profiling.view');
  const headingId = useId();
  const historyId = useId();
  const summaryId = useId();
  const methodsId = useId();
  const methodsHintId = useId();
  const durationId = useId();
  const sessions = useProfilingSessions(instanceId, canView);
  const start = useStartProfiling(instanceId);
  const stop = useStopProfiling(instanceId);
  const [text, setText] = useState('');
  const [minutes, setMinutes] = useState<number>(PROFILING_DEFAULT_MINUTES);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const list = useMemo(() => sessions.data ?? [], [sessions.data]);
  const live = list.find(isLiveSession) ?? null;
  const selected = list.find((s) => s.session_id === selectedId) ?? live ?? list[0] ?? null;
  const summary = useProfilingSummary(selected);
  const now = useNow(live !== null);
  const check = checkMethods(text);
  const formValid =
    check.items.length > 0 &&
    check.problems.length === 0 &&
    !check.tooMany &&
    minutes >= PROFILING_MIN_MINUTES &&
    minutes <= PROFILING_MAX_MINUTES;

  if (!canView) {
    return (
      <Notice tone="info" data-testid="profiling-forbidden">
        {t('commands:profiling.operatorOnly')}
      </Notice>
    );
  }

  const remainingS = (session: ProfilingSession): number | null => {
    if (session.ends_at === null) {
      return null;
    }
    const ends = Date.parse(session.ends_at);
    return Number.isNaN(ends) ? null : Math.max(0, Math.ceil((ends - now) / 1000));
  };

  const columns: DataTableColumn<ProfilingMethodSummary>[] = [
    {
      id: 'method',
      header: t('commands:profiling.summary.method'),
      value: (row) => row.method ?? row.method_id,
      render: (row) =>
        row.method === null ? (
          <span className="cmd-muted">{row.method_id}</span>
        ) : (
          <SafeText value={row.method} mono showTitle={false} />
        ),
    },
    {
      id: 'calls',
      header: t('commands:profiling.summary.calls'),
      value: (row) => row.calls,
      kind: 'count',
      width: 90,
    },
    {
      id: 'total_ms',
      header: t('commands:profiling.summary.total'),
      value: (row) => row.total_ms,
      kind: 'ms',
      width: 100,
    },
    {
      id: 'avg_ms',
      header: t('commands:profiling.summary.avg'),
      value: (row) => row.avg_ms,
      kind: 'ms',
      width: 90,
    },
    {
      id: 'max_ms',
      header: t('commands:profiling.summary.max'),
      value: (row) => row.max_ms,
      kind: 'ms',
      width: 90,
    },
    {
      id: 'transactions',
      header: t('commands:profiling.summary.transactions'),
      value: (row) => row.transactions,
      kind: 'count',
      width: 110,
    },
    {
      id: 'example',
      header: t('commands:profiling.summary.example'),
      value: () => null,
      sortable: false,
      width: 120,
      render: (row) =>
        row.example_ts === null ? (
          <span className="cmd-muted">{MISSING_DASH}</span>
        ) : (
          <Link
            to={transactionHref(appId, row.example_tx_id, row.example_ts)}
            data-testid={`profiling-example-${row.method_id}`}
          >
            {t('commands:profiling.summary.open')}
          </Link>
        ),
    },
  ];

  return (
    <div className="cmd-tab profiling-tab" data-testid="instance-profiling">
      <section className="cmd-panel" aria-labelledby={headingId} data-testid="profiling-start">
        <h2 id={headingId} className="cmd-panel__title">
          {t('commands:profiling.title')}
        </h2>
        <p className="cmd-muted">{t('commands:profiling.intro')}</p>
        {live !== null ? (
          <div className="profiling-live" data-testid="profiling-live" data-status={live.status}>
            <p className="cmd-feedback cmd-feedback--info" role="status" aria-live="polite">
              {live.status === 'starting'
                ? t('commands:profiling.live.starting')
                : live.status === 'stopping'
                  ? t('commands:profiling.live.stopping')
                  : t('commands:profiling.live.active', {
                      methods: format.number(live.methods.length),
                      remaining: format.duration((remainingS(live) ?? 0) * 1000),
                    })}
            </p>
            {canManage && live.status === 'active' ? (
              <button
                type="button"
                className="control-button"
                disabled={stop.isPending}
                onClick={() => {
                  stop.mutate(live.session_id);
                }}
                data-testid="profiling-stop"
              >
                {t('commands:profiling.stop')}
              </button>
            ) : null}
          </div>
        ) : null}
        {stop.error !== null && stop.error !== undefined ? (
          <Notice tone="error" data-testid="profiling-stop-error">
            {errorText(t, stop.error)}
          </Notice>
        ) : null}
        {!canManage ? (
          <Notice tone="info" data-testid="profiling-admin-only">
            {t('commands:profiling.adminOnly')}
          </Notice>
        ) : live === null ? (
          <form
            className="profiling-form"
            onSubmit={(event) => {
              event.preventDefault();
              if (formValid) {
                start.mutate(
                  { methods: check.items, ttlMinutes: minutes },
                  {
                    onSuccess: (session) => {
                      setSelectedId(session.session_id);
                    },
                  },
                );
              }
            }}
            data-testid="profiling-form"
          >
            <div className="cmd-field">
              <label htmlFor={methodsId}>{t('commands:profiling.methods')}</label>
              <textarea
                id={methodsId}
                className="cmd-input profiling-methods"
                rows={5}
                spellCheck={false}
                autoComplete="off"
                placeholder={t('commands:profiling.methodsPlaceholder')}
                value={text}
                aria-invalid={check.problems.length > 0 || check.tooMany}
                aria-describedby={methodsHintId}
                onChange={(event) => {
                  setText(event.target.value);
                }}
                data-testid="profiling-methods"
              />
              <span id={methodsHintId} className="cmd-muted" data-testid="profiling-methods-hint">
                {check.tooMany
                  ? t('commands:profiling.tooMany', { max: PROFILING_MAX_METHODS })
                  : check.problems.length > 0
                    ? t(`commands:profiling.problem.${check.problems[0]?.kind ?? 'format'}`, {
                        line: check.problems[0]?.line ?? 1,
                      })
                    : t('commands:profiling.methodsHint', {
                        count: check.items.length,
                        max: PROFILING_MAX_METHODS,
                      })}
              </span>
            </div>
            <div className="cmd-field">
              <label htmlFor={durationId}>{t('commands:profiling.duration')}</label>
              <select
                id={durationId}
                className="cmd-input profiling-duration"
                value={minutes}
                onChange={(event) => {
                  setMinutes(Number(event.target.value));
                }}
                data-testid="profiling-duration"
              >
                {PROFILING_DURATIONS.map((m) => (
                  <option key={m} value={m}>
                    {t('commands:profiling.minutes', { count: m })}
                  </option>
                ))}
              </select>
            </div>
            <p className="cmd-muted">{t('commands:profiling.limits')}</p>
            <div className="cmd-buttons">
              <button
                type="submit"
                className="control-button control-button--primary"
                disabled={!formValid || start.isPending}
                data-testid="profiling-submit"
              >
                {t('commands:profiling.start')}
              </button>
            </div>
            {start.error !== null && start.error !== undefined ? (
              <Notice tone="error" data-testid="profiling-start-error">
                {errorText(t, start.error)}
              </Notice>
            ) : null}
          </form>
        ) : null}
      </section>

      <section className="cmd-panel" aria-labelledby={historyId} data-testid="profiling-history">
        <h2 id={historyId} className="cmd-panel__title">
          {t('commands:profiling.history')}
        </h2>
        {sessions.isPending ? (
          <LoadingState variant="table" rows={3} slowHint="wait" />
        ) : sessions.isError ? (
          <ErrorState
            compact
            error={errorInfo(sessions.error)}
            onRetry={() => {
              void sessions.refetch();
            }}
          />
        ) : list.length === 0 ? (
          <p className="cmd-muted" data-testid="profiling-history-empty">
            {t('commands:profiling.empty')}
          </p>
        ) : (
          <ul className="profiling-sessions" data-testid="profiling-sessions">
            {list.map((session) => (
              <li key={session.session_id}>
                <button
                  type="button"
                  className={`profiling-session${
                    selected?.session_id === session.session_id
                      ? ' profiling-session--selected'
                      : ''
                  }`}
                  aria-pressed={selected?.session_id === session.session_id}
                  onClick={() => {
                    setSelectedId(session.session_id);
                  }}
                  data-testid={`profiling-session-${session.session_id}`}
                  data-status={session.status}
                >
                  <span className={`cmd-status cmd-status--${session.status}`}>
                    {t(`commands:profiling.status.${statusKey(session.status)}`)}
                    {session.reject_code === null ? null : ` (${session.reject_code})`}
                  </span>
                  <span>
                    {format.dateTime(Date.parse(session.requested_at))}
                    {' · '}
                    {t('commands:profiling.methodsCount', { count: session.methods.length })}
                    {' · '}
                    {t('commands:profiling.minutes', { count: Math.round(session.ttl_s / 60) })}
                  </span>
                </button>
              </li>
            ))}
          </ul>
        )}
      </section>

      {selected === null ? null : (
        <section
          className="cmd-panel"
          aria-labelledby={summaryId}
          data-testid="profiling-summary"
          data-session-id={selected.session_id}
        >
          <h2 id={summaryId} className="cmd-panel__title">
            {t('commands:profiling.summary.title')}
          </h2>
          <ul className="cmd-args" data-testid="profiling-summary-methods">
            {selected.methods.map((method) => (
              <li key={method}>
                <SafeText value={untrusted(method)} mono showTitle={false} />
              </li>
            ))}
          </ul>
          <p className="cmd-muted">{t('commands:profiling.summary.note')}</p>
          {summary.isPending ? (
            <LoadingState variant="table" rows={4} slowHint="wait" />
          ) : summary.isError ? (
            <ErrorState
              compact
              error={errorInfo(summary.error)}
              onRetry={() => {
                void summary.refetch();
              }}
            />
          ) : (
            <DataTable<ProfilingMethodSummary>
              tableId="profiling-summary"
              caption={t('commands:profiling.summary.caption')}
              columns={columns}
              rows={summary.data.methods}
              rowKey={(row) => row.method_id}
              dataComplete
              density="dense"
              maxHeight={420}
              empty={{
                title: t('commands:profiling.summary.empty'),
                description: t('commands:profiling.summary.emptyHint'),
              }}
              rowAttributes={(row) => ({ 'data-testid': `profiling-row-${row.method_id}` })}
            />
          )}
        </section>
      )}
    </div>
  );
}
