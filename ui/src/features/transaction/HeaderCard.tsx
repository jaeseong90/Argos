// SPDX-License-Identifier: Apache-2.0
//
// The header card of the transaction detail (docs/15 §9.13 "트랜잭션 상세", ADR-0010 C-265 (3)):
// the status pill (HTTP status and error), the service as the page title in mono, the actions
// (DetailActions.tsx HeaderActions), the facts row of seven cells (response time, time, instance,
// version, thread, trace id with copy, remote IP with its collection mode), and the time composition
// bar (SQL / external calls / connection wait when present / code), and beside both the position
// among the same service's requests (PercentilePosition). The facts and the composition share the
// left column and the position box spans their height, so the card has no blank band beside the
// box (ADR-0010 C-271); the response time is the card's key figure (KpiValue, 22px). The other items of the 05 §2.2 first bullet are in
// the request details card (SummaryBar.tsx). Collected strings through SafeText only (SEC-60);
// a value the server did not send is the dash, never 0 (T-UI-007).
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { jdbcIssueKindKey } from '../../api/jdbcIssues';
import {
  CompositionBar,
  CompositionSwatch,
  type CompositionPart,
} from '../../components/CompositionBar';
import { InstanceName } from '../../components/InstanceName';
import { KpiValue } from '../../components/KpiValue';
import { SafeLink } from '../../components/SafeLink';
import { SafeText } from '../../components/SafeText';
import { useFormattedValue, ValueText } from '../../components/ValueText';
import { parseInstant } from '../../state/urlState';
import {
  formatDateTime,
  formatDateTimeWithOffset,
  formatDuration,
  formatPercent,
} from '../../utils/format';

import type { TransactionDetail } from './data/transactionApi';
import { ipMode } from './data/transactionModel';
import { distinctStatements, transactionComposition } from './model/composition';
import { CopyButton, Field } from './parts';

/** The time of the transaction in the browser zone, the UTC offset and ISO instant as tooltip. */
export function TimeValue({ ts }: { readonly ts: string }) {
  const { i18n } = useTranslation();
  const locale = i18n.resolvedLanguage ?? 'en';
  const ms = parseInstant(ts) ?? Date.parse(ts);
  if (!Number.isFinite(ms)) {
    return <SafeText value={ts} mono />;
  }
  return (
    <time
      dateTime={ts}
      title={`${formatDateTimeWithOffset(ms, locale)} · ${ts}`}
      data-testid="transaction-time-value"
      data-ts={ts}
    >
      {formatDateTime(ms, locale)}
    </time>
  );
}

/** A thread name that ends in a separator: the pool's prefix (the agent drops the number). */
export function isPoolThreadName(thread: string | null): boolean {
  return thread !== null && /[-_#.]$/.test(thread);
}

/** HTTP status and error as one pill: red for a failed request, neutral otherwise. */
export function StatusPill({ detail }: { readonly detail: TransactionDetail }) {
  const { t } = useTranslation(['common', 'tx']);
  const status = detail.http_status;
  return (
    <span
      className={`tx-status${detail.error ? ' tx-status--error' : ''}`}
      data-testid="transaction-field-status"
      data-error={String(detail.error)}
    >
      <span data-testid="transaction-status-value" data-status={status}>
        {status > 0 ? String(status) : detail.error ? '' : t('tx:summary.noStatus')}
      </span>
      {detail.error ? (
        <span className="tx-status__label">{t('tx:head.statusError')}</span>
      ) : status > 0 ? (
        <span className="tx-status__label">{t('tx:head.statusOk')}</span>
      ) : null}
    </span>
  );
}

/**
 * The JDBC resource issues of the transaction (xlog.jdbc_issues, ADR-0011 C-310, docs/15 §9.4) as
 * one warning pill with the kind names; nothing when the transaction has none.
 */
export function JdbcIssuePill({ detail }: { readonly detail: TransactionDetail }) {
  const { t } = useTranslation(['common', 'tx']);
  const kinds = detail.flags.jdbc_issues;
  if (kinds.length === 0) {
    return null;
  }
  return (
    <span
      className="tx-status tx-status--warning"
      data-testid="transaction-jdbc-issues"
      data-kinds={kinds.join(',')}
    >
      <span className="tx-status__label">{t('tx:jdbc.pill')}</span>
      <span>
        {kinds.map((kind) => t(`common:term.jdbcIssue.kind.${jdbcIssueKindKey(kind)}`)).join(', ')}
      </span>
    </span>
  );
}

export interface FactsRowProps {
  readonly detail: TransactionDetail;
  /** The instance detail link (null: the instance is shown as text). */
  readonly instanceHref?: string | null;
  readonly onNavigate?: (path: string) => void;
}

/** The seven facts of the header (docs/15 §9.13 "사실 줄 7칸"). */
export function FactsRow({ detail, instanceHref = null, onNavigate }: FactsRowProps) {
  const { t } = useTranslation(['common', 'tx']);
  const ip = ipMode(detail.ip_mode);
  return (
    <dl className="tx-facts" aria-label={t('tx:facts.label')} data-testid="transaction-facts">
      <Field
        label={t('tx:summary.elapsed')}
        value={detail.elapsed_ms}
        data-testid="transaction-field-elapsed"
      >
        <KpiValue
          value={detail.elapsed_ms}
          unit="ms"
          className="tx-facts__lead"
          data-testid="transaction-elapsed-value"
        />
      </Field>
      <Field label={t('tx:summary.time')} data-testid="transaction-field-time">
        <TimeValue ts={detail.ts} />
      </Field>
      <Field label={t('tx:summary.instance')} data-testid="transaction-field-instance">
        {instanceHref === null ? (
          <InstanceName name={detail.instance.name} />
        ) : (
          <SafeLink
            href={instanceHref}
            onNavigate={onNavigate}
            data-testid="transaction-instance-link"
          >
            <InstanceName name={detail.instance.name} />
          </SafeLink>
        )}
      </Field>
      <Field label={t('tx:summary.version')} data-testid="transaction-field-version">
        <SafeText value={detail.version} />
      </Field>
      <Field
        label={t('tx:summary.thread')}
        data-testid="transaction-field-thread"
        note={
          // The agent names a pool thread by its pool ("http-nio-8080-exec-"): say so, or the
          // name reads as cut (round 3 review P2).
          isPoolThreadName(detail.thread) ? (
            <span data-testid="transaction-thread-pool">{t('tx:summary.threadPool')}</span>
          ) : undefined
        }
      >
        <SafeText value={detail.thread} mono />
      </Field>
      <Field label={t('tx:summary.traceId')} data-testid="transaction-field-trace-id">
        {detail.trace_id === null ? (
          <SafeText value={null} />
        ) : (
          <span className="tx-facts__copy">
            <SafeText value={detail.trace_id} mono data-testid="transaction-trace-id" />
            <CopyButton
              text={detail.trace_id}
              label={t('tx:summary.copyTraceId')}
              data-testid="transaction-copy-trace-id"
            />
          </span>
        )}
      </Field>
      <Field label={t('tx:summary.remoteIp')} data-testid="transaction-field-remote-ip">
        <span className="tx-facts__copy">
          {ip === 'off' && detail.remote_ip === null ? (
            <span className="tx-muted">{t('tx:summary.notCollected')}</span>
          ) : (
            <SafeText value={detail.remote_ip} mono data-testid="transaction-remote-ip" />
          )}
          <span
            className="tx-muted"
            title={t(`tx:summary.ipMode.${ip}`)}
            data-testid="transaction-ip-mode"
            data-mode={ip}
          >
            ({t(`tx:facts.ipMode.${ip}`)})
          </span>
        </span>
      </Field>
    </dl>
  );
}

/** One legend entry of the composition: swatch, name, value and what it counts. */
function LegendItem({
  part,
  name,
  extra,
}: {
  readonly part: CompositionPart | undefined;
  readonly name: string;
  readonly extra?: ReactNode;
}) {
  if (part === undefined) {
    return null;
  }
  return (
    <span
      className="tx-composition__item"
      data-testid={`transaction-composition-${part.key}`}
      data-ms={part.ms}
    >
      <CompositionSwatch tone={part.tone} />
      <span>{name}</span>
      <ValueText value={part.ms} unit="ms" className="tx-composition__value" />
      {extra === undefined ? null : <span className="tx-muted">{extra}</span>}
    </span>
  );
}

/** The time composition bar with its legend (docs/15 §9.13). */
export function TimeComposition({ detail }: { readonly detail: TransactionDetail }) {
  const { t, i18n } = useTranslation(['common', 'tx']);
  const locale = i18n.resolvedLanguage ?? 'en';
  const parts = transactionComposition(detail);
  const byKey = new Map(parts.map((part) => [part.key, part]));
  const names: Record<string, string> = {
    sql: t('tx:composition.sql'),
    ext: t('tx:composition.ext'),
    wait: t('tx:composition.wait'),
    code: t('tx:composition.code'),
  };
  const statements = distinctStatements(detail.profile.steps);
  const elapsed = useFormattedValue(detail.elapsed_ms, 'ms');
  const label = t('tx:composition.aria', {
    parts: parts
      .map((part) =>
        t('tx:composition.part', {
          name: names[part.key] ?? part.key,
          value: formatDuration(part.ms, locale),
          share: formatPercent(part.share, locale, 0),
        }),
      )
      .join(', '),
  });
  return (
    <section
      className="tx-composition"
      aria-labelledby="tx-composition-title"
      data-testid="transaction-composition"
      data-total-ms={detail.elapsed_ms}
    >
      <h2 id="tx-composition-title" className="visually-hidden">
        {t('tx:composition.title')} {elapsed.text}
      </h2>
      {parts.length === 0 ? (
        <p className="tx-muted" data-testid="transaction-composition-none">
          {t('tx:composition.none')}
        </p>
      ) : (
        <>
          <CompositionBar parts={parts} label={label} size="lg" />
          <p className="tx-composition__legend">
            <LegendItem
              part={byKey.get('sql')}
              name={names.sql ?? ''}
              extra={
                <>
                  {statements === null
                    ? null
                    : `${t('tx:composition.statements', { count: statements })} · `}
                  {t('tx:composition.calls', { count: detail.sql.count })}
                </>
              }
            />
            <LegendItem
              part={byKey.get('ext')}
              name={names.ext ?? ''}
              extra={t('tx:composition.calls', { count: detail.ext.count })}
            />
            <LegendItem part={byKey.get('wait')} name={names.wait ?? ''} />
            <LegendItem part={byKey.get('code')} name={names.code ?? ''} />
          </p>
        </>
      )}
    </section>
  );
}

export interface HeaderCardProps {
  readonly detail: TransactionDetail;
  /** The toolbar (HeaderActions). */
  readonly actions: ReactNode;
  /** The position among the same service's requests (PercentilePosition). */
  readonly position: ReactNode;
  readonly instanceHref: string | null;
  readonly onNavigate: (path: string) => void;
}

/** The header card: status, service, actions, facts, time composition and position. */
export function HeaderCard({
  detail,
  actions,
  position,
  instanceHref,
  onNavigate,
}: HeaderCardProps) {
  const { t } = useTranslation(['common', 'tx']);
  return (
    <section
      className={`tx-head${detail.error ? ' tx-head--error' : ''}`}
      aria-label={t('tx:head.label')}
      data-testid="transaction-head"
    >
      <div className="tx-head__top">
        <StatusPill detail={detail} />
        <JdbcIssuePill detail={detail} />
        <h1 className="tx-head__title">
          <span className="visually-hidden">{t('tx:page.title')} </span>
          <SafeText value={detail.service} mono data-testid="transaction-service" />
        </h1>
        {actions}
      </div>
      <div className="tx-head__body">
        <div className="tx-head__main">
          <FactsRow detail={detail} instanceHref={instanceHref} onNavigate={onNavigate} />
          <TimeComposition detail={detail} />
        </div>
        <div className="tx-head__aside">{position}</div>
      </div>
    </section>
  );
}
