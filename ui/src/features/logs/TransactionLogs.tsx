// SPDX-License-Identifier: Apache-2.0
//
// The Logs tab of the transaction detail and of the trace screen (docs/15 §8.6, §9.5, ADR-0010
// C-280 (5)): the lines the agent collected with this transaction's id (from a minute before its
// start to a minute after its end), or with this trace's id in every application the user may see.
// Each line opens like a row of the Logs screen; "Open in Logs" shows the application's lines of the
// same window there.
import { useQuery } from '@tanstack/react-query';
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';

import { errorInfo } from '../../api/errors';
import { searchLogs, traceLogs } from '../../api/logs';
import { EmptyState } from '../../components/EmptyState';
import { ErrorState } from '../../components/ErrorState';
import { LoadingState } from '../../components/LoadingState';
import { SafeLink } from '../../components/SafeLink';
import { hrefWithState } from '../../routes/navigation';

import { LogList } from './LogList';

import './logs.css';

/** Time added before the start and after the end of a transaction (lines just around it). */
export const TRANSACTION_MARGIN_MS = 60_000;

/** The Logs screen of an application for an absolute window (epoch ms). */
export function logsScreenHref(appId: number, from: number, to: number): string {
  return hrefWithState(`/apps/${String(appId)}/logs`, { time: { kind: 'absolute', from, to } });
}

export interface TransactionLogsProps {
  readonly appId: number;
  readonly txId: string;
  /** The transaction's start (ISO-8601). */
  readonly ts: string;
  readonly elapsedMs: number;
  readonly onNavigate: (href: string) => void;
}

export function TransactionLogs({ appId, txId, ts, elapsedMs, onNavigate }: TransactionLogsProps) {
  const { t } = useTranslation(['common', 'logs']);
  const start = Date.parse(ts);
  const from = start - TRANSACTION_MARGIN_MS;
  const to = start + Math.max(0, elapsedMs) + TRANSACTION_MARGIN_MS;
  const query = useQuery({
    queryKey: ['logs', 'transaction', appId, txId, from, to],
    queryFn: ({ signal }) => searchLogs({ appId, from, to, txId }, undefined, signal),
  });
  return (
    <div className="tx-tab logs-tab" data-testid="transaction-logs">
      <p className="logs-toolbar">
        <span>{t('logs:tab.description')}</span>
        <SafeLink
          href={logsScreenHref(appId, from, to)}
          onNavigate={onNavigate}
          data-testid="transaction-logs-open"
        >
          {t('logs:tab.openAll')}
        </SafeLink>
      </p>
      {query.status === 'pending' ? (
        <LoadingState variant="table" rows={3} slowHint="wait" />
      ) : query.status === 'error' ? (
        <ErrorState
          error={errorInfo(query.error)}
          onRetry={() => {
            void query.refetch();
          }}
          compact
        />
      ) : query.data.data.length === 0 ? (
        <EmptyState compact title={t('logs:tab.empty')} data-testid="transaction-logs-empty" />
      ) : (
        <LogList rows={query.data.data} hideTransaction onNavigate={onNavigate} />
      )}
    </div>
  );
}

export interface TraceLogsProps {
  readonly traceId: string;
  /** The trace's searched window (ISO-8601). */
  readonly from: string;
  readonly to: string;
  /** Application names of the trace's nodes (app id to name). */
  readonly appNames: ReadonlyMap<number, string>;
  readonly onNavigate: (href: string) => void;
}

export function TraceLogs({ traceId, from, to, appNames, onNavigate }: TraceLogsProps) {
  const { t } = useTranslation(['common', 'logs']);
  // The trace window can be longer than the log API's 24 h; its last day holds the trace.
  const window = useMemo(() => {
    const end = Date.parse(to);
    const start = Math.max(Date.parse(from), end - 24 * 60 * 60 * 1000);
    return { start, end };
  }, [from, to]);
  const query = useQuery({
    queryKey: ['logs', 'trace', traceId, window.start, window.end],
    queryFn: ({ signal }) => traceLogs(traceId, window.start, window.end, signal),
  });
  return (
    <div className="logs-tab" data-testid="trace-logs">
      <p className="logs-toolbar">{t('logs:tab.traceDescription')}</p>
      {query.status === 'pending' ? (
        <LoadingState variant="table" rows={3} slowHint="wait" />
      ) : query.status === 'error' ? (
        <ErrorState
          error={errorInfo(query.error)}
          onRetry={() => {
            void query.refetch();
          }}
          compact
        />
      ) : query.data.data.length === 0 ? (
        <EmptyState compact title={t('logs:tab.traceEmpty')} data-testid="trace-logs-empty" />
      ) : (
        <LogList rows={query.data.data} appNames={appNames} onNavigate={onNavigate} />
      )}
    </div>
  );
}
