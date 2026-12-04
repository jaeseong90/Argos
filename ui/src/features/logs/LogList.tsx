// SPDX-License-Identifier: Apache-2.0
//
// The rows of collected log lines (docs/15 §9.18, ADR-0010 C-280 (7)) shared by the Logs screen and
// the Logs tabs of the transaction detail and the trace: time, level, logger, message (one line),
// instance, and a disclosure per row with the whole message, the exception stack, the MDC values and
// the links to the transaction and the trace. Every text is collected data: text nodes and SafeText
// only, never markup (SEC-60), never a `title` built from it beyond SafeText's own.
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';

import type { LogRow } from '../../api/logs';
import { untrustedEntries } from '../../api/untrusted';
import { CodeBlock } from '../../components/CodeBlock';
import { SafeLink } from '../../components/SafeLink';
import { SafeText } from '../../components/SafeText';
import { transactionHref } from '../stats/common/links';

import './logs.css';

export interface LogListProps {
  readonly rows: readonly LogRow[];
  /** Words to mark in the message (the screen's search text). */
  readonly mark?: string | undefined;
  /** Hides the transaction column and link (the transaction's own tab). */
  readonly hideTransaction?: boolean;
  /** Shows the application of each line (the trace tab: several applications). */
  readonly appNames?: ReadonlyMap<number, string> | undefined;
  readonly onNavigate: (href: string) => void;
  readonly 'data-testid'?: string;
}

/** Key of a row: no id exists, the line's own values are unique enough within one page. */
export function logRowKey(row: LogRow, index: number): string {
  return `${row.ts}|${String(row.instance_id)}|${String(index)}`;
}

/** The time of a line as HH:mm:ss.SSS in the browser's time zone (date shown when not today). */
export function formatLogTime(iso: string, now: number = Date.now()): string {
  const date = new Date(iso);
  const pad = (n: number, width = 2): string => String(n).padStart(width, '0');
  const time = `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}.${pad(date.getMilliseconds(), 3)}`;
  const today = new Date(now);
  const sameDay =
    date.getFullYear() === today.getFullYear() &&
    date.getMonth() === today.getMonth() &&
    date.getDate() === today.getDate();
  return sameDay
    ? time
    : `${String(date.getFullYear())}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ${time}`;
}

export function LogList({
  rows,
  mark,
  hideTransaction = false,
  appNames,
  onNavigate,
  'data-testid': testId = 'log-list',
}: LogListProps) {
  const { t } = useTranslation(['common', 'logs']);
  const idPrefix = useId();
  const [open, setOpen] = useState<ReadonlySet<string>>(new Set());
  const toggle = (key: string): void => {
    setOpen((current) => {
      const next = new Set(current);
      if (next.has(key)) {
        next.delete(key);
      } else {
        next.add(key);
      }
      return next;
    });
  };
  return (
    <ol className="log-list" aria-label={t('logs:table.label')} data-testid={testId}>
      {rows.map((row, index) => {
        const key = logRowKey(row, index);
        const expanded = open.has(key);
        const detailId = `${idPrefix}-${String(index)}`;
        return (
          <li
            key={key}
            className={`log-row log-row--${row.level.toLowerCase()}`}
            data-testid="log-row"
            data-level={row.level}
          >
            <button
              type="button"
              className="log-row__summary"
              aria-expanded={expanded}
              aria-controls={expanded ? detailId : undefined}
              aria-label={expanded ? t('logs:table.close') : t('logs:table.open')}
              onClick={() => {
                toggle(key);
              }}
              data-testid="log-row-toggle"
            >
              <span className="log-row__time">{formatLogTime(row.ts)}</span>
              <span className={`log-level log-level--${row.level.toLowerCase()}`}>
                {t(`logs:filters.level.${row.level}`)}
              </span>
              {appNames === undefined ? null : (
                <span className="log-row__app">
                  <SafeText value={appNames.get(row.app_id) ?? null} />
                </span>
              )}
              <span className="log-row__logger">
                <SafeText value={row.logger} mono />
              </span>
              <span className="log-row__message">
                <SafeText value={row.message} mark={mark} data-testid="log-row-message" />
              </span>
            </button>
            {expanded ? (
              <div
                id={detailId}
                className="log-detail"
                role="region"
                aria-label={t('logs:detail.label')}
                data-testid="log-detail"
              >
                <dl className="log-detail__facts">
                  <dt>{t('logs:detail.logger')}</dt>
                  <dd>
                    <SafeText value={row.logger} mono maxLines={0} />
                  </dd>
                  <dt>{t('logs:detail.thread')}</dt>
                  <dd>
                    <SafeText value={row.thread} mono maxLines={0} />
                  </dd>
                  <dt>{t('logs:detail.instance')}</dt>
                  <dd>
                    <SafeText value={row.instance ?? null} />
                  </dd>
                  {hideTransaction ? null : (
                    <>
                      <dt>{t('logs:detail.transaction')}</dt>
                      <dd>
                        {row.tx_id === null ? (
                          t('logs:detail.noTransaction')
                        ) : (
                          <SafeLink
                            href={transactionHref(row.app_id, row.tx_id, row.ts)}
                            onNavigate={onNavigate}
                            data-testid="log-detail-transaction"
                          >
                            {t('logs:detail.openTransaction')}
                          </SafeLink>
                        )}
                      </dd>
                    </>
                  )}
                  {row.trace_id === null ? null : (
                    <>
                      <dt>{t('logs:detail.trace')}</dt>
                      <dd>
                        <SafeLink
                          href={`/traces/${encodeURIComponent(row.trace_id)}?ts=${encodeURIComponent(row.ts)}`}
                          onNavigate={onNavigate}
                          data-testid="log-detail-trace"
                        >
                          {t('logs:detail.openTrace')}
                        </SafeLink>
                      </dd>
                    </>
                  )}
                </dl>
                <CodeBlock
                  value={row.message}
                  label={t('logs:detail.message')}
                  foldLines={0}
                  data-testid="log-detail-message"
                />
                {row.truncated ? (
                  <p className="log-detail__note" data-testid="log-detail-truncated">
                    {t('logs:detail.truncated')}
                  </p>
                ) : null}
                {row.stack === null ? null : (
                  <CodeBlock
                    value={row.stack}
                    label={t('logs:detail.stack')}
                    data-testid="log-detail-stack"
                  />
                )}
                {Object.keys(row.mdc).length === 0 ? null : (
                  <>
                    <h3 className="log-detail__heading">{t('logs:detail.mdc')}</h3>
                    <dl className="log-detail__mdc" data-testid="log-detail-mdc">
                      {untrustedEntries(row.mdc).map(([name, value]) => (
                        <div key={name} className="log-detail__mdc-entry">
                          <dt>
                            <SafeText value={name} mono />
                          </dt>
                          <dd>
                            <SafeText value={value} mono maxLines={0} />
                          </dd>
                        </div>
                      ))}
                    </dl>
                  </>
                )}
              </div>
            ) : null}
          </li>
        );
      })}
    </ol>
  );
}
