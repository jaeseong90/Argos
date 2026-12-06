// SPDX-License-Identifier: Apache-2.0
//
// Bulk acknowledgement and bulk mute of the selected active alerts (ADR-0010 C-285 (4), `POST
// /alerts/events/bulk-ack|bulk-mute`, at most 100 per request): one note and expiry, or one
// duration and reason, for every selected alert; the server answers one result per alert (done,
// not found, no longer firing, a duplicate target, the window limit), shown as counts before the
// dialog closes. On success the ['alerts'] prefix is invalidated.
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import {
  bulkAckAlerts,
  bulkMuteAlerts,
  BULK_MAX,
  MUTE_REASON_MAX_CHARS,
  type AckExpiryHours,
  type AlertBulkItemResult,
} from '../../../api/alerts';
import { errorInfo } from '../../../api/errors';
import { queryKeys } from '../../../api/queryKeys';
import { ErrorState } from '../../../components/ErrorState';
import { AlertDialog } from '../common/AlertDialog';

import { AckExpiryField } from './AckDialog';
import { alertTextFits, MUTE_DURATIONS_H } from './model';

export type BulkMode = 'ack' | 'mute';

export interface BulkTarget {
  readonly mode: BulkMode;
  readonly eventIds: readonly string[];
}

type BulkOutcome = AlertBulkItemResult['result'];

/** The outcomes in the order of the summary. */
const OUTCOMES: readonly BulkOutcome[] = [
  'acked',
  'muted',
  'not_found',
  'not_firing',
  'duplicate',
  'limit_exceeded',
];

/** The results by outcome (acked, muted, not_found, ...), for the summary line. */
export function bulkCounts(
  results: readonly AlertBulkItemResult[],
): Partial<Record<BulkOutcome, number>> {
  const out: Partial<Record<BulkOutcome, number>> = {};
  for (const r of results) {
    out[r.result] = (out[r.result] ?? 0) + 1;
  }
  return out;
}

export function BulkDialog({
  target,
  onClose,
  now = Date.now,
}: {
  readonly target: BulkTarget | null;
  readonly onClose: () => void;
  readonly now?: () => number;
}) {
  return target === null ? null : (
    <BulkBody
      key={`${target.mode}|${target.eventIds.join(',')}`}
      target={target}
      onClose={onClose}
      now={now}
    />
  );
}

function BulkBody({
  target,
  onClose,
  now,
}: {
  readonly target: BulkTarget;
  readonly onClose: () => void;
  readonly now: () => number;
}) {
  const { t } = useTranslation(['common', 'alerts']);
  const queryClient = useQueryClient();
  const [text, setText] = useState('');
  const [expiry, setExpiry] = useState<AckExpiryHours | null>(null);
  const [hours, setHours] = useState<number>(4);
  const ids = target.eventIds.slice(0, BULK_MAX);
  const fits = alertTextFits(text);
  const mutation = useMutation({
    mutationFn: () =>
      target.mode === 'ack'
        ? bulkAckAlerts(ids, text, expiry)
        : bulkMuteAlerts(ids, new Date(now() + hours * 3_600_000).toISOString(), text),
    onSuccess: () => {
      void queryClient.invalidateQueries({ queryKey: queryKeys.alerts.all() });
    },
  });
  const counts = mutation.data === undefined ? null : bulkCounts(mutation.data);
  const durationLabel = (h: number): string =>
    h % 24 === 0
      ? t('alerts:mutes.days', { count: h / 24 })
      : t('alerts:mutes.hours', { count: h });
  return (
    <AlertDialog
      open
      title={
        target.mode === 'ack'
          ? t('alerts:bulk.ackTitle', { count: ids.length })
          : t('alerts:bulk.muteTitle', { count: ids.length })
      }
      onClose={onClose}
      data-testid="alerts-bulk-modal"
      footer={
        counts === null ? (
          <>
            <button type="button" className="control-button" onClick={onClose}>
              {t('alerts:common.cancel')}
            </button>
            <button
              type="button"
              className="control-button control-button--primary"
              disabled={!fits || mutation.isPending}
              onClick={() => {
                mutation.mutate();
              }}
              data-testid="alerts-bulk-submit"
            >
              {target.mode === 'ack' ? t('alerts:bulk.ackSubmit') : t('alerts:bulk.muteSubmit')}
            </button>
          </>
        ) : (
          <button type="button" className="control-button" onClick={onClose}>
            {t('alerts:captures.close')}
          </button>
        )
      }
    >
      {counts !== null ? (
        <ul className="alerts-bulk-result" data-testid="alerts-bulk-result">
          {OUTCOMES.filter((result) => (counts[result] ?? 0) > 0).map((result) => (
            <li key={result} data-result={result} data-count={counts[result]}>
              {t(`alerts:bulk.result.${result}`, { count: counts[result] ?? 0 })}
            </li>
          ))}
        </ul>
      ) : (
        <>
          {target.mode === 'ack' ? (
            <AckExpiryField value={expiry} onChange={setExpiry} />
          ) : (
            <label className="alerts-field">
              <span className="alerts-field__label">{t('alerts:mutes.duration')}</span>
              <select
                className="alerts-select"
                value={String(hours)}
                onChange={(event) => {
                  setHours(Number(event.target.value));
                }}
                data-testid="alerts-bulk-duration"
              >
                {MUTE_DURATIONS_H.map((h) => (
                  <option key={h} value={String(h)}>
                    {durationLabel(h)}
                  </option>
                ))}
              </select>
            </label>
          )}
          <label className="alerts-field">
            <span className="alerts-field__label">
              {target.mode === 'ack' ? t('alerts:history.ack.note') : t('alerts:mutes.reason')}
            </span>
            <textarea
              className="alerts-textarea"
              value={text}
              maxLength={MUTE_REASON_MAX_CHARS}
              rows={3}
              onChange={(event) => {
                setText(event.target.value);
              }}
              data-testid="alerts-bulk-text"
            />
          </label>
          {fits ? null : (
            <p className="alerts-field__error" role="alert">
              {t('alerts:history.ack.tooLong')}
            </p>
          )}
          {mutation.isError ? (
            <ErrorState compact error={errorInfo(mutation.error)} data-testid="alerts-bulk-error" />
          ) : null}
        </>
      )}
    </AlertDialog>
  );
}
