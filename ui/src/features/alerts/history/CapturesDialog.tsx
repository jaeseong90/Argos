// SPDX-License-Identifier: Apache-2.0
//
// The automatic evidence of an alert (ADR-0010 C-285 (6), `GET /alerts/events/{id}/captures`):
// the thread dumps and heap histograms the server requested when the alert became critical, with
// the command's status and a link to the dump viewer of the instance (a thread dump: the dumps
// tab; a heap histogram: the commands tab), or why nothing was captured. Instance names are
// collected strings (SafeText, SEC-60).
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { listAlertCaptures, type AlertCapture } from '../../../api/alerts';
import { errorInfo } from '../../../api/errors';
import { queryKeys } from '../../../api/queryKeys';
import type { Untrusted } from '../../../api/untrusted';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { AlertDialog } from '../common/AlertDialog';

export interface CapturesTarget {
  readonly eventId: string;
  readonly appId: number | null;
  readonly rule: Untrusted;
}

/** The dump viewer of a capture's command, or null (skipped, no instance or no application). */
export function captureHref(capture: AlertCapture, appId: number | null): string | null {
  if (capture.command_id === null || capture.instance_id === null || appId === null) {
    return null;
  }
  const tab = capture.kind === 'thread_dump' ? 'dumps' : 'commands';
  return `/apps/${String(appId)}/instances/${String(capture.instance_id)}?tab=${tab}&cmd=${encodeURIComponent(
    capture.command_id,
  )}`;
}

export function CapturesDialog({
  target,
  onClose,
}: {
  readonly target: CapturesTarget | null;
  readonly onClose: () => void;
}) {
  return target === null ? null : (
    <CapturesBody key={target.eventId} target={target} onClose={onClose} />
  );
}

function CapturesBody({
  target,
  onClose,
}: {
  readonly target: CapturesTarget;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation(['common', 'alerts']);
  const format = useFormat();
  const navigate = useNavigate();
  const query = useQuery({
    queryKey: queryKeys.alerts.captures(target.eventId),
    queryFn: ({ signal }) => listAlertCaptures(target.eventId, signal),
    refetchInterval: 5_000,
  });
  const rows = query.data?.data ?? [];
  return (
    <AlertDialog
      open
      title={t('alerts:captures.title')}
      onClose={onClose}
      data-testid="alerts-captures-modal"
      footer={
        <button type="button" className="control-button" onClick={onClose}>
          {t('alerts:captures.close')}
        </button>
      }
    >
      <p className="alerts-dialog__subject">
        <SafeText value={target.rule} maxLines={2} />
      </p>
      {query.isError ? (
        <ErrorState compact error={errorInfo(query.error)} data-testid="alerts-captures-error" />
      ) : query.isPending ? (
        <LoadingState variant="block" />
      ) : rows.length === 0 ? (
        <EmptyState
          compact
          title={t('alerts:captures.empty.title')}
          description={t('alerts:captures.empty.description')}
          data-testid="alerts-captures-empty"
        />
      ) : (
        <ul className="alerts-captures" data-testid="alerts-captures-list">
          {rows.map((c) => {
            const href = captureHref(c, target.appId);
            return (
              <li
                key={c.capture_id}
                className="alerts-captures__row"
                data-testid="alerts-capture"
                data-kind={c.kind}
                data-skip={c.skip_reason ?? undefined}
              >
                <span className="alerts-captures__kind">{t(`alerts:captures.kind.${c.kind}`)}</span>
                {c.instance_name === null ? (
                  <span className="alerts-muted">
                    {c.instance_id === null
                      ? t('alerts:captures.noInstance')
                      : String(c.instance_id)}
                  </span>
                ) : (
                  <SafeText value={c.instance_name} className="alerts-captures__instance" />
                )}
                <time className="alerts-muted" dateTime={c.created_at}>
                  {format.dateTimeWithOffset(Date.parse(c.created_at))}
                </time>
                {c.skip_reason !== null ? (
                  <span className="alerts-captures__skip">
                    {t(`alerts:captures.skip.${c.skip_reason}`)}
                  </span>
                ) : (
                  <span className="alerts-captures__status">
                    {t(`alerts:captures.status.${c.command_status ?? 'queued'}`)}
                  </span>
                )}
                {href === null ? null : (
                  <button
                    type="button"
                    className="control-button control-button--dense"
                    onClick={() => {
                      void navigate(href);
                    }}
                    data-testid="alerts-capture-open"
                  >
                    {t('alerts:captures.open')}
                  </button>
                )}
              </li>
            );
          })}
        </ul>
      )}
    </AlertDialog>
  );
}
