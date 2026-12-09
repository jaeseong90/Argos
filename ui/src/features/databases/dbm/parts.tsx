// SPDX-License-Identifier: Apache-2.0
//
// Small shared parts of the database monitoring screens (ADR-0011 C-306): the tab strip (WAI-ARIA
// tabs, one tab stop, arrows/Home/End), the state of a panel's read (loading, failed with retry,
// not offered by this server yet), key figures and the "now" refresh line (last refreshed time,
// and a clear warning when refreshes stop: the data on screen is then old, never silently).
import { useRef, type KeyboardEvent, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { isApiError, errorInfo } from '../../../api/errors';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { useFormat } from '../../../i18n/format';

export interface DbmTab<T extends string> {
  readonly id: T;
  readonly label: string;
  /** A count next to the label (blocked sessions, deadlocks), or null. */
  readonly count?: number | null;
}

export function DbmTabs<T extends string>({
  tabs,
  value,
  onChange,
  label,
  idPrefix,
}: {
  readonly tabs: readonly DbmTab<T>[];
  readonly value: T;
  readonly onChange: (tab: T) => void;
  readonly label: string;
  readonly idPrefix: string;
}) {
  const refs = useRef<(HTMLButtonElement | null)[]>([]);
  const move = (event: KeyboardEvent<HTMLButtonElement>, index: number): void => {
    let next: number;
    switch (event.key) {
      case 'ArrowRight':
        next = (index + 1) % tabs.length;
        break;
      case 'ArrowLeft':
        next = (index - 1 + tabs.length) % tabs.length;
        break;
      case 'Home':
        next = 0;
        break;
      case 'End':
        next = tabs.length - 1;
        break;
      default:
        return;
    }
    event.preventDefault();
    const tab = tabs[next];
    if (tab !== undefined) {
      onChange(tab.id);
      refs.current[next]?.focus();
    }
  };
  return (
    <div className="dbm-tabs" role="tablist" aria-label={label} data-testid="dbm-tabs">
      {tabs.map((tab, index) => (
        <button
          key={tab.id}
          ref={(el) => {
            refs.current[index] = el;
          }}
          type="button"
          role="tab"
          id={`${idPrefix}-tab-${tab.id}`}
          aria-selected={tab.id === value}
          aria-controls={`${idPrefix}-panel`}
          tabIndex={tab.id === value ? 0 : -1}
          className="dbm-tab"
          onClick={() => {
            onChange(tab.id);
          }}
          onKeyDown={(event) => {
            move(event, index);
          }}
          data-testid={`dbm-tab-${tab.id}`}
        >
          {tab.label}
          {tab.count !== undefined && tab.count !== null && tab.count > 0 && (
            <span className="dbm-tab__count">{tab.count}</span>
          )}
        </button>
      ))}
    </div>
  );
}

/** Whether a failed read means "this server does not offer it (yet)": 404 or 501. */
export function notOffered(error: unknown): boolean {
  return isApiError(error) && (error.status === 404 || error.status === 501);
}

/**
 * The state of a panel's read: children when there is data; else loading, "not available on this
 * server" (the endpoint is missing: an older server, or collection not enabled) or the error with
 * retry.
 */
export function ReadState({
  query,
  children,
  variant = 'block',
  'data-testid': testId,
}: {
  readonly query: {
    readonly isPending: boolean;
    readonly isError: boolean;
    readonly error: unknown;
    readonly data?: unknown;
    readonly refetch: () => unknown;
  };
  readonly children: () => ReactNode;
  readonly variant?: 'table' | 'chart' | 'block';
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  if (query.data !== undefined) {
    return <>{children()}</>;
  }
  if (query.isPending) {
    return <LoadingState variant={variant} />;
  }
  if (query.isError && notOffered(query.error)) {
    return (
      <p
        className="dbm-pending-api"
        data-testid={testId === undefined ? 'dbm-not-offered' : `${testId}-not-offered`}
      >
        {t('dbm:common.notOffered')}
      </p>
    );
  }
  return (
    <ErrorState
      error={errorInfo(query.error)}
      compact
      onRetry={() => {
        void query.refetch();
      }}
      data-testid={testId === undefined ? undefined : `${testId}-error`}
    />
  );
}

export function Kpi({
  label,
  value,
  tone = 'default',
  'data-testid': testId,
}: {
  readonly label: string;
  readonly value: ReactNode;
  readonly tone?: 'default' | 'warn' | 'down';
  readonly 'data-testid'?: string;
}) {
  return (
    <div
      className={`dbm-kpi${tone === 'default' ? '' : ` dbm-kpi--${tone}`}`}
      data-testid={testId}
      data-tone={tone}
    >
      <span className="dbm-kpi__label">{label}</span>
      <span className="dbm-kpi__value">{value}</span>
    </div>
  );
}

/**
 * The "now" refresh line: when the data was last refreshed, and a warning when it is older than
 * three refresh intervals (refreshes failing or paused): the screen then shows old data and says so.
 */
export function RefreshLine({
  updatedAt,
  now,
  intervalMs,
  failing,
  'data-testid': testId = 'dbm-refresh',
}: {
  readonly updatedAt: number | null;
  readonly now: number;
  readonly intervalMs: number;
  readonly failing: boolean;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const age = updatedAt === null ? null : Math.max(0, now - updatedAt);
  const stale = age !== null && age > intervalMs * 3;
  const state = failing ? 'down' : stale ? 'stale' : 'ok';
  return (
    <span
      className={`dbm-refresh${state === 'down' ? ' dbm-refresh--down' : state === 'stale' ? ' dbm-refresh--stale' : ''}`}
      role="status"
      data-testid={testId}
      data-state={state}
    >
      {updatedAt === null
        ? t('dbm:refresh.never')
        : failing
          ? t('dbm:refresh.failing', { time: format.time(updatedAt) })
          : stale
            ? t('dbm:refresh.stale', { time: format.time(updatedAt) })
            : t('dbm:refresh.live', {
                seconds: Math.round(intervalMs / 1000),
                time: format.time(updatedAt),
              })}
    </span>
  );
}

/**
 * Says that a read covered only the newest part of the selected range (its own range limit:
 * snapshots and samples 24 h, blocking and waits 15 days, ...), from when; nothing otherwise.
 */
export function ClampNote({
  clamped,
  'data-testid': testId = 'dbm-clamped',
}: {
  readonly clamped: { readonly from: number; readonly to: number } | null;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  if (clamped === null) {
    return null;
  }
  return (
    <span className="dbm-muted" data-testid={testId} data-from={clamped.from}>
      {t('dbm:common.clamped', { from: format.dateTime(clamped.from) })}
    </span>
  );
}

/**
 * The page was opened from an alert's link (`alert=`, docs/14 §6: a database alert leads to the
 * database or to the query it is about, ADR-0011 C-323): says so, with the way back to the alert.
 */
export function AlertNote({ alertId }: { readonly alertId: string | undefined }) {
  const { t } = useTranslation(['common', 'dbm']);
  if (alertId === undefined) {
    return null;
  }
  return (
    <p className="dbm-muted" role="status" data-testid="dbm-alert-note">
      {t('dbm:common.fromAlert')}{' '}
      <Link to={`/alerts?alert=${encodeURIComponent(alertId)}`} data-testid="dbm-alert-history">
        {t('dbm:common.alertHistory')}
      </Link>
    </p>
  );
}
