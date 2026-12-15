// SPDX-License-Identifier: Apache-2.0
//
// The rows of collected log lines (docs/15 §9.18, ADR-0010 C-280 (7), ADR-0011 C-340) shared by the
// Logs screens and the Logs tabs of the transaction detail and the trace: time, level, logger,
// message (one line), on the screen of every application and host also the source and where the
// line comes from (the host of a host agent line, the application of a Java line), and a disclosure
// per row with the whole message, the exception stack, the MDC values, the host, file and source,
// the parsed fields of a host agent line (nginx: method, path, status, client, user agent, request
// and upstream times, upstream address, status and failure) and the links to the transaction, the
// trace, the host and the application's logs. Every text is collected data: text nodes and
// SafeText only, never markup (SEC-60), never a `title` built from it beyond SafeText's own.
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { isKnownLogSource, type LogRow } from '../../api/logs';
import { untrusted, untrustedEntries, type Untrusted } from '../../api/untrusted';
import { CodeBlock } from '../../components/CodeBlock';
import { SafeLink } from '../../components/SafeLink';
import { SafeText } from '../../components/SafeText';
import { hostPath } from '../infra/paths';
import { transactionHref } from '../stats/common/links';

import { appLogsAroundHref } from './links';

import './logs.css';

/**
 * The parsed fields of a host agent line in the order the detail lists them (server
 * hostagent/logs/Attributes): the request, its timing and the upstream first, then the client and
 * the rest; other keys follow by name.
 */
export const ATTRIBUTE_ORDER: readonly string[] = [
  'http.method',
  'http.path',
  'http.status',
  'http.status_class',
  'nginx.request_time',
  'nginx.upstream_addr',
  'nginx.upstream_status',
  'nginx.upstream_failure',
  'nginx.upstream_response_time',
  'nginx.upstream_connect_time',
  'nginx.upstream_header_time',
  'nginx.upstream',
  'network.client.ip',
  'http.x_forwarded_for',
  'http.user_agent',
  'http.referer',
  'http.host',
  'nginx.server',
  'http.bytes_sent',
  'http.request_length',
  'log.severity',
  'journald.unit',
  'syslog.identifier',
  'syslog.priority',
];

/** The attributes of a row in display order (known fields first, then by name). */
export function orderedAttributes(
  attributes: Readonly<Record<string, Untrusted>>,
): [Untrusted, Untrusted][] {
  const rank = (key: string): number => {
    const index = ATTRIBUTE_ORDER.indexOf(key);
    return index < 0 ? ATTRIBUTE_ORDER.length : index;
  };
  return untrustedEntries(attributes).sort(
    ([a], [b]) => rank(a) - rank(b) || (a < b ? -1 : a > b ? 1 : 0),
  );
}

/** Whether a row was sent by a host agent (files, nginx, the journal), not by a Java agent. */
export function isHostLine(row: LogRow): boolean {
  return row.host_entity_id !== null;
}

export interface LogListProps {
  readonly rows: readonly LogRow[];
  /** Words to mark in the message (the screen's search text). */
  readonly mark?: string | undefined;
  /** Hides the transaction column and link (the transaction's own tab). */
  readonly hideTransaction?: boolean;
  /** Shows the application of each line (the trace tab: several applications). */
  readonly appNames?: ReadonlyMap<number, string> | undefined;
  /**
   * The screen of every application and host (ADR-0011 C-340): each row shows its source and its
   * host (host agent lines) or application (Java lines, named from these names).
   */
  readonly origin?: { readonly appNames: ReadonlyMap<number, string> } | undefined;
  readonly onNavigate: (href: string) => void;
  readonly 'data-testid'?: string;
}

/** The names of the known sources (logs:source.*). */
const SOURCE_KEYS = {
  java: 'logs:source.java',
  file: 'logs:source.file',
  nginx: 'logs:source.nginx',
  nginx_error: 'logs:source.nginx_error',
  journald: 'logs:source.journald',
} as const;

/**
 * The translation key of a known source; null for any other name (a `--log …=<name>`), which is
 * collected text and is shown with SafeText.
 */
export function sourceKey(source: string): (typeof SOURCE_KEYS)[keyof typeof SOURCE_KEYS] | null {
  return isKnownLogSource(source) ? SOURCE_KEYS[source] : null;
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
  origin,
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
        const hostLine = isHostLine(row);
        const sourceName = sourceKey(row.source);
        const source = sourceName === null ? <SafeText value={row.source} /> : <>{t(sourceName)}</>;
        const appName = (origin?.appNames ?? appNames)?.get(row.app_id);
        return (
          <li
            key={key}
            className={`log-row log-row--${row.level.toLowerCase()}`}
            data-testid="log-row"
            data-level={row.level}
            data-host-line={hostLine}
          >
            <button
              type="button"
              className={
                origin === undefined && appNames === undefined
                  ? 'log-row__summary'
                  : 'log-row__summary log-row__summary--wide'
              }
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
              {origin === undefined ? null : (
                <span className="log-row__origin" data-testid="log-row-origin">
                  <span className="log-row__source" data-testid="log-row-source">
                    {source}
                  </span>
                  <SafeText
                    value={hostLine ? row.host : (appName ?? row.instance)}
                    data-testid="log-row-where"
                  />
                </span>
              )}
              {origin !== undefined || appNames === undefined ? null : (
                <span className="log-row__app">
                  <SafeText value={appName ?? null} />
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
                  {row.source === 'java' ? null : (
                    <>
                      <dt>{t('logs:detail.source')}</dt>
                      <dd data-testid="log-detail-source">{source}</dd>
                    </>
                  )}
                  {row.host_entity_id === null ? null : (
                    <>
                      <dt>{t('logs:detail.host')}</dt>
                      <dd>
                        <SafeLink
                          href={hostPath(row.host_entity_id)}
                          onNavigate={onNavigate}
                          data-testid="log-detail-host"
                        >
                          <SafeText value={row.host ?? untrusted(row.host_entity_id)} />
                        </SafeLink>
                      </dd>
                    </>
                  )}
                  {row.file === null ? null : (
                    <>
                      <dt>{t('logs:detail.file')}</dt>
                      <dd>
                        <SafeText
                          value={row.file}
                          mono
                          maxLines={0}
                          data-testid="log-detail-file"
                        />
                      </dd>
                    </>
                  )}
                  <dt>{t('logs:detail.logger')}</dt>
                  <dd>
                    <SafeText value={row.logger} mono maxLines={0} />
                  </dd>
                  {hostLine ? null : (
                    <>
                      <dt>{t('logs:detail.thread')}</dt>
                      <dd>
                        <SafeText value={row.thread} mono maxLines={0} />
                      </dd>
                      <dt>{t('logs:detail.instance')}</dt>
                      <dd>
                        <SafeText value={row.instance ?? null} />
                      </dd>
                    </>
                  )}
                  {origin === undefined || hostLine ? null : (
                    <>
                      <dt>{t('logs:detail.application')}</dt>
                      <dd>
                        <SafeLink
                          href={appLogsAroundHref(row.app_id, row.ts)}
                          onNavigate={onNavigate}
                          data-testid="log-detail-app-logs"
                        >
                          {appName === undefined ? (
                            t('logs:detail.openApplicationLogs')
                          ) : (
                            <SafeText value={appName} />
                          )}
                        </SafeLink>
                      </dd>
                    </>
                  )}
                  {hideTransaction || hostLine ? null : (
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
                {Object.keys(row.attributes).length === 0 ? null : (
                  <>
                    <h3 className="log-detail__heading">{t('logs:detail.attributes')}</h3>
                    <dl className="log-detail__mdc" data-testid="log-detail-attributes">
                      {orderedAttributes(row.attributes).map(([name, value]) => (
                        <div
                          key={name}
                          className="log-detail__mdc-entry"
                          data-testid="log-detail-attribute"
                        >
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
