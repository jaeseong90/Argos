// SPDX-License-Identifier: Apache-2.0
//
// The request details card of the transaction detail. Every item of the docs/05 §2.2 first bullet
// (ADR-0010 C-207 (4)) is on the screen: the status, response time, time, instance, version, thread,
// trace id and remote IP are in the header card (HeaderCard.tsx, docs/15 §9.13), and this card holds
// the rest as label/value pairs in the order of that list: service with the request URL as stored
// (HTTP method and `url` of docs/14 §4.6, a collected string of docs/05 §2.0; "Not collected"
// when the server sent none), environment, kind, CPU time and allocated memory ("Not measurable" when the
// agent could not measure them, e.g. on a virtual thread: D-23, T-UI-007, T-ACC-23), SQL count and
// time, connection wait total, external call count and time, error, user id as stored with its
// collection mode, the collected headers and request id, and the calling application, service and
// instance with "Go to caller" (`caller.tx_id`, C-207 (2); disabled with its visible reason when the
// calling transaction is not known). The flags of the row (streaming, cut at the max duration,
// virtual thread, late, leaked, summary mode) and the uninstrumented time (docs/15 §8.3, highlighted
// from 20 %) follow. Collected strings render through SafeText only (SEC-60); a value the server did
// not send is the dash, never 0.
import { useTranslation } from 'react-i18next';

import { Card } from '../../components/Card';
import { CopyValueButton } from '../../components/CopyValueButton';
import { SafeLink } from '../../components/SafeLink';
import { SafeText } from '../../components/SafeText';
import { ValueText } from '../../components/ValueText';

import type { TransactionDetail } from './data/transactionApi';
import { allocatedBytes, cpuTime, userIdMode } from './data/transactionModel';
import { kindOf } from './model/links';
import { uninstrumentedTime } from './model/selfTime';
import { Field } from './parts';

export interface SummaryBarProps {
  readonly detail: TransactionDetail;
  /** Opens the headers tab (the summary lists the collected header names). */
  readonly onShowHeaders?: () => void;
  /** The calling transaction's detail (callerHref), null when it is not known. */
  readonly callerHref?: string | null;
  readonly onNavigate?: (path: string) => void;
}

export function SummaryBar({
  detail,
  onShowHeaders,
  callerHref = null,
  onNavigate,
}: SummaryBarProps) {
  const { t } = useTranslation(['common', 'tx']);
  const cpu = cpuTime(detail);
  const alloc = allocatedBytes(detail);
  const user = userIdMode(detail.user_id_mode);
  const kind = kindOf(detail);
  const headerNames = Object.keys(detail.headers);
  // Why "Go to caller" is unavailable: no caller, an unknown caller, or no calling transaction found.
  const callerReason =
    callerHref !== null
      ? null
      : detail.caller === null
        ? detail.flags.incoming_trace
          ? t('tx:summary.callerUnknown')
          : t('tx:summary.callerNone')
        : t('tx:actions.callerNotFound');
  const uninstrumented = uninstrumentedTime(detail);
  const flags = detail.flags;
  const activeFlags = (
    [
      ['streaming', flags.streaming],
      ['timeout', flags.timeout],
      ['virtualThread', flags.virtual_thread],
      ['late', flags.late],
      ['leaked', flags.leaked],
      ['summarized', flags.summarized],
    ] as const
  ).filter(([, on]) => on);

  return (
    <Card
      id="tx-summary"
      title={t('tx:details.title')}
      className="tx-summary"
      data-testid="transaction-summary"
    >
      <dl className="tx-summary__grid">
        <Field label={t('tx:summary.service')} data-testid="transaction-field-service">
          <SafeText value={detail.service} />
        </Field>
        <Field label={t('tx:summary.url')} data-testid="transaction-field-url">
          {detail.url === null ? (
            // No URL stored: say so in words, not "GET —" (round 3 review P2).
            <span className="tx-muted" data-testid="transaction-url-value" data-missing="true">
              {t('tx:summary.notCollected')}
            </span>
          ) : (
            <span className="tx-pair">
              {detail.http_method === '' ? null : (
                <SafeText value={detail.http_method} mono data-testid="transaction-http-method" />
              )}
              <SafeText value={detail.url} mono data-testid="transaction-url-value" />
              <CopyValueButton
                value={detail.url}
                label={t('tx:summary.copyUrlLabel')}
                data-testid="transaction-url-copy"
              />
            </span>
          )}
        </Field>
        <Field label={t('tx:summary.env')} data-testid="transaction-field-env">
          <SafeText value={detail.app.env} />
        </Field>
        <Field label={t('tx:summary.kind')} data-testid="transaction-field-kind">
          <span data-testid="transaction-kind-value" data-kind={kind}>
            {t(
              `common:term.kind.${kind === 'BATCH' ? 'batch' : kind === 'MESSAGE' ? 'message' : 'http'}`,
            )}
          </span>
        </Field>
        <Field
          label={t('tx:summary.cpu')}
          value={detail.measured.cpu ? detail.cpu_time_ms : 'not_measured'}
          data-testid="transaction-field-cpu"
          note={cpu.reason === 'notMeasurable' ? t('tx:summary.notMeasuredNote') : undefined}
        >
          <ValueText
            value={detail.cpu_time_ms}
            unit="ms"
            measured={detail.measured.cpu}
            data-testid="transaction-cpu-value"
          />
        </Field>
        <Field
          label={t('tx:summary.alloc')}
          value={detail.measured.alloc ? detail.alloc_bytes : 'not_measured'}
          data-testid="transaction-field-alloc"
          note={alloc.reason === 'notMeasurable' ? t('tx:summary.notMeasuredNote') : undefined}
        >
          <ValueText
            value={detail.alloc_bytes}
            unit="bytes"
            measured={detail.measured.alloc}
            data-testid="transaction-alloc-value"
          />
        </Field>
        <Field
          label={t('tx:summary.sql')}
          value={detail.sql.time_ms}
          data-testid="transaction-field-sql"
        >
          <span className="tx-pair">
            <span data-testid="transaction-sql-count" data-value={detail.sql.count}>
              {t('tx:summary.calls', { count: detail.sql.count })}
            </span>
            <span className="tx-sep" aria-hidden="true">
              ·
            </span>
            <ValueText value={detail.sql.time_ms} unit="ms" data-testid="transaction-sql-time" />
          </span>
        </Field>
        <Field
          label={t('tx:summary.connectionWait')}
          value={detail.sql.wait_ms}
          data-testid="transaction-field-sql-wait"
        >
          <ValueText value={detail.sql.wait_ms} unit="ms" data-testid="transaction-sql-wait" />
        </Field>
        <Field
          label={t('tx:summary.ext')}
          value={detail.ext.time_ms}
          data-testid="transaction-field-ext"
        >
          <span className="tx-pair">
            <span data-testid="transaction-ext-count" data-value={detail.ext.count}>
              {t('tx:summary.calls', { count: detail.ext.count })}
            </span>
            <span className="tx-sep" aria-hidden="true">
              ·
            </span>
            <ValueText value={detail.ext.time_ms} unit="ms" data-testid="transaction-ext-time" />
          </span>
        </Field>
        <Field
          label={t('tx:summary.error')}
          data-testid="transaction-field-error"
          emphasis={detail.error}
        >
          <span
            className="tx-pair"
            data-testid="transaction-error-value"
            data-error={String(detail.error)}
          >
            <span>{detail.error ? t('tx:summary.errorYes') : t('tx:summary.errorNo')}</span>
            {detail.error ? <SafeText value={detail.error_class} mono /> : null}
          </span>
        </Field>
        <Field
          label={t('tx:summary.userId')}
          data-testid="transaction-field-user-id"
          note={
            <span data-testid="transaction-user-id-mode" data-mode={user}>
              {t(`tx:summary.userIdMode.${user}`)}
            </span>
          }
        >
          {user === 'off' && detail.user_id === null ? (
            <span className="tx-muted">{t('tx:summary.notCollected')}</span>
          ) : (
            <SafeText value={detail.user_id} mono data-testid="transaction-user-id" />
          )}
        </Field>
        <Field label={t('tx:summary.headers')} data-testid="transaction-field-headers">
          {headerNames.length === 0 ? (
            <span className="tx-muted" data-testid="transaction-header-names" data-count="0">
              {t('tx:summary.noHeaders')}
            </span>
          ) : (
            <span
              className="tx-pair"
              data-testid="transaction-header-names"
              data-count={headerNames.length}
            >
              <span className="tx-header-names">
                {headerNames.map((name) => (
                  <SafeText key={name} value={name} mono />
                ))}
              </span>
              {onShowHeaders === undefined ? null : (
                <button type="button" className="tx-link-button" onClick={onShowHeaders}>
                  {t('tx:summary.showHeaders')}
                </button>
              )}
            </span>
          )}
        </Field>
        <Field label={t('tx:summary.requestId')} data-testid="transaction-field-request-id">
          <SafeText value={detail.request_id} mono data-testid="transaction-request-id-value" />
        </Field>
        <Field
          label={t('tx:summary.caller')}
          data-testid="transaction-field-caller"
          note={
            callerReason === null || detail.caller === null ? undefined : (
              <span id="tx-caller-reason" data-testid="transaction-caller-reason">
                {callerReason}
              </span>
            )
          }
        >
          {detail.caller === null ? (
            // No caller: the reason is the value (visible text; the disabled button refers to it).
            <span
              id="tx-caller-reason"
              className="tx-caller__reason"
              data-testid="transaction-caller-reason"
            >
              {callerReason}
            </span>
          ) : (
            <span className="tx-caller" data-testid="transaction-caller-value">
              <SafeText value={detail.caller.app} data-testid="transaction-caller-app" />
              <SafeText value={detail.caller.service} data-testid="transaction-caller-service" />
              <span data-testid="transaction-caller-instance">
                {detail.caller.instance_id === null
                  ? t('tx:summary.callerInstanceUnknown')
                  : t('tx:summary.instanceId', { id: detail.caller.instance_id })}
              </span>
            </span>
          )}
          {callerHref === null ? (
            <button
              type="button"
              className="control-button control-button--dense tx-caller__go"
              disabled
              aria-describedby="tx-caller-reason"
              data-testid="transaction-caller"
            >
              {t('tx:actions.caller')}
            </button>
          ) : (
            <SafeLink
              href={callerHref}
              onNavigate={onNavigate}
              className="control-button control-button--dense tx-caller__go"
              data-testid="transaction-caller"
            >
              {t('tx:actions.caller')}
            </SafeLink>
          )}
        </Field>
        <Field
          label={t('tx:summary.uninstrumented')}
          data-testid="transaction-field-uninstrumented"
          emphasis={uninstrumented?.highlight === true}
          note={
            uninstrumented === null ||
            (!uninstrumented.highlight && uninstrumented.serverMs === null) ? undefined : (
              <>
                {uninstrumented.highlight ? (
                  <span>{t('tx:summary.uninstrumentedNote')}</span>
                ) : null}
                {uninstrumented.serverMs === null ? null : (
                  // The server's self_time_ms is a plain sum of the top-level steps; the value shown is
                  // the timeline's (union, clipped, orphans included): say both (docs/15 §1).
                  <span data-testid="transaction-uninstrumented-server">
                    {t('tx:summary.uninstrumentedServerDiffers')}{' '}
                    <ValueText value={uninstrumented.serverMs} unit="ms" />
                  </span>
                )}
              </>
            )
          }
        >
          {uninstrumented === null ? (
            <SafeText value={null} />
          ) : (
            <span
              className="tx-pair"
              data-testid="transaction-uninstrumented"
              data-ms={uninstrumented.ms}
              data-ratio={uninstrumented.ratio}
              data-source={uninstrumented.source}
              data-server-ms={uninstrumented.serverMs ?? undefined}
              data-highlight={String(uninstrumented.highlight)}
            >
              <ValueText value={uninstrumented.ms} unit="ms" />
              <span>
                (<ValueText value={uninstrumented.ratio} unit="ratio" />)
              </span>
            </span>
          )}
        </Field>
        <Field label={t('tx:summary.flags')} data-testid="transaction-field-flags">
          {activeFlags.length === 0 ? (
            <span className="tx-muted">{t('tx:summary.noFlags')}</span>
          ) : (
            <span className="tx-flags">
              {activeFlags.map(([name]) => (
                <span key={name} className="tx-flag" data-testid={`transaction-flag-${name}`}>
                  {t(`tx:summary.flag.${name}`)}
                </span>
              ))}
            </span>
          )}
        </Field>
      </dl>
    </Card>
  );
}
