// SPDX-License-Identifier: Apache-2.0
//
// The pinned top of the alert history (05 §2.9-1): the active FIRING and ACKED alerts of every
// application or of the selected one (`GET /overview/alerts`, filtered here by application), the
// counts by severity, and the channel status (last success and failure, consecutive failures;
// `GET /alerts/channels`).
// Design round 5 (ADR-0010 C-283, audit S-01, S-09): each active alert is the shared alert row
// (AlertSummaryRow: state and rule name on their own line, application, target, value and time on
// the second) across the whole card width, a link to where the alert happened, with the
// acknowledgement in a column of its own at the right edge, so the rule name is no longer cut to
// one letter and the Ack button is never hidden. The channel status is a strip under the list:
// failing channels first, times relative ("9 minutes ago") with the exact time as the tooltip.
// Without any channel the status is one line above the list. Rule, application and target names
// and channel names are entered or collected strings (SafeText, SEC-60).
// Outage preparedness (ADR-0010 C-285): a toolbar above the list (the "firing for longer than"
// filter and the bulk actions), a selection box per row for operators, the maintenance window that
// holds a row's notifications, the acknowledgement's expiry, taking an acknowledgement back and the
// automatic evidence of a critical alert.
import type { UseQueryResult } from '@tanstack/react-query';
import { useEffect, useRef, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { ruleUnit, type AlertChannel, type AlertEventItem } from '../../../api/alerts';
import type { Enveloped } from '../../../api/client';
import { errorInfo } from '../../../api/errors';
import { AlertSummaryRow, type AlertSummary } from '../../../components/AlertSummaryRow';
import { AlertValue } from '../../../components/AlertValue';
import { Card } from '../../../components/Card';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { useFormat, type Formatter } from '../../../i18n/format';
import { MISSING_DASH } from '../../../utils/missing';
import { declareFromAlert } from '../../incidents/declareAction';
import { DeclareIncidentButton } from '../../incidents/DeclareIncidentButton';
import { channelTypeLabel } from '../common/labels';

import { channelStatusOrder, severityCounts } from './model';

export interface PinnedPanelProps {
  readonly query: UseQueryResult<Enveloped<AlertEventItem[]>>;
  /** The rows to show (pinnedRows of the response). */
  readonly rows: readonly AlertEventItem[];
  /** The selected application (null: every application). */
  readonly allApps: boolean;
  readonly channels: UseQueryResult<Enveloped<AlertChannel[]>>;
  /** The deep-linked event (`alert=`), highlighted and scrolled into view. */
  readonly highlightId: string | null;
  /** Shows the ACK button on FIRING rows (operator and above). */
  readonly canAck: boolean;
  readonly onAck: (item: AlertEventItem) => void;
  /** Where a row leads: the place of the alert (its deep link) or, without one, its history row. */
  readonly hrefOf: (item: AlertEventItem) => string;
  /** Controls above the list (filter, bulk actions), or none. */
  readonly toolbar?: ReactNode;
  /** The selected rows (bulk actions); absent: no selection boxes. */
  readonly selected?: ReadonlySet<string>;
  readonly onSelect?: (eventId: string, on: boolean) => void;
  /** Takes the acknowledgement of an ACKED row back (operator and above). */
  readonly onUnack?: (item: AlertEventItem) => void;
  /** Opens the automatic evidence of a row. */
  readonly onEvidence?: (item: AlertEventItem) => void;
}

/** The target name a row shows: none for a rule on the whole application or on the server. */
function targetName(row: AlertEventItem): AlertEventItem['target']['name'] {
  return row.target.type === 'app' || row.target.type === 'server' ? null : row.target.name;
}

/** The shared alert row's view of an active alert (names stay Untrusted: SafeText inside). */
function summaryOf(row: AlertEventItem): AlertSummary {
  const since = Date.parse(row.ts);
  return {
    state: row.state,
    severity: row.severity,
    rule: row.rule.name,
    app: row.app === null ? null : (row.app.name ?? null),
    target: targetName(row),
    since: Number.isNaN(since) ? null : since,
  };
}

export function PinnedPanel({
  query,
  rows,
  allApps,
  channels,
  highlightId,
  canAck,
  onAck,
  hrefOf,
  toolbar,
  selected,
  onSelect,
  onUnack,
  onEvidence,
}: PinnedPanelProps) {
  const { t } = useTranslation(['common', 'alerts']);
  const format = useFormat();
  const counts = severityCounts(rows);
  const listRef = useRef<HTMLUListElement>(null);
  const highlightShown = highlightId !== null && rows.some((row) => row.event_id === highlightId);
  useEffect(() => {
    if (!highlightShown) {
      return;
    }
    const row = Array.from(
      listRef.current?.querySelectorAll<HTMLElement>('[data-event-id]') ?? [],
    ).find((element) => element.dataset.eventId === highlightId);
    if (row !== undefined && typeof row.scrollIntoView === 'function') {
      row.scrollIntoView({ block: 'nearest' });
    }
  }, [highlightShown, highlightId]);

  // No channel at all: one line above the list instead of a strip of its own.
  const noChannel = channels.isSuccess && channels.data.data.length === 0;
  // A count is a signal only when it is not zero (docs/15 §13.1: colour for signals only).
  const countClass = (severity: 'critical' | 'warn', count: number): string =>
    count === 0 ? 'alerts-count alerts-count--zero' : `alerts-count alerts-count--${severity}`;
  // The wrapper carries the panel's test id and scope (the e2e reads both on one element).
  return (
    <div
      className="alerts-pinned-wrap"
      data-testid="alerts-pinned"
      data-scope={allApps ? 'all' : 'app'}
    >
      <Card
        id="alerts-pinned"
        className="alerts-pinned"
        title={allApps ? t('alerts:history.pinned.titleAll') : t('alerts:history.pinned.titleApp')}
        actions={
          <span className="alerts-pinned__counts">
            <span
              className={countClass('critical', counts.critical)}
              data-testid="alerts-pinned-count-critical"
              data-count={counts.critical}
            >
              {t('alerts:history.pinned.critical', { count: counts.critical })}
            </span>
            <span
              className={countClass('warn', counts.warn)}
              data-testid="alerts-pinned-count-warn"
              data-count={counts.warn}
            >
              {t('alerts:history.pinned.warn', { count: counts.warn })}
            </span>
          </span>
        }
      >
        {noChannel ? <NoChannelNotice /> : null}
        {toolbar === undefined ? null : <div className="alerts-pinned__toolbar">{toolbar}</div>}
        <div className="alerts-pinned__active">
          {query.isError ? (
            <ErrorState
              compact
              error={errorInfo(query.error)}
              onRetry={() => {
                void query.refetch();
              }}
              data-testid="alerts-pinned-error"
            />
          ) : query.isPending ? (
            <LoadingState variant="block" />
          ) : rows.length === 0 ? (
            <EmptyState
              compact
              icon={<span className="alerts-ok-icon" />}
              title={t('alerts:history.pinned.none')}
              description={t('alerts:history.pinned.noneNext')}
              data-testid="alerts-pinned-empty"
            />
          ) : (
            <ul ref={listRef} className="alerts-pinned__list">
              {rows.map((row) => (
                <li
                  key={row.event_id}
                  className={
                    selected === undefined || onSelect === undefined
                      ? 'alerts-pinned__row'
                      : 'alerts-pinned__row alerts-pinned__row--selectable'
                  }
                  data-testid="alerts-pinned-row"
                  data-event-id={row.event_id}
                  data-state={row.state}
                  data-severity={row.severity}
                  data-highlighted={row.event_id === highlightId ? 'true' : undefined}
                  data-maintenance={row.held_by_maintenance === null ? undefined : 'true'}
                >
                  {selected === undefined || onSelect === undefined ? null : (
                    <input
                      type="checkbox"
                      className="alerts-pinned__select"
                      checked={selected.has(row.event_id)}
                      onChange={(event) => {
                        onSelect(row.event_id, event.target.checked);
                      }}
                      aria-label={t('alerts:bulk.selectRow')}
                      data-testid="alerts-pinned-select"
                    />
                  )}
                  <AlertSummaryRow
                    href={hrefOf(row)}
                    className="alerts-pinned__summary"
                    alert={summaryOf(row)}
                    appFallback={
                      row.app === null
                        ? t('alerts:common.serverTarget')
                        : row.app.name === null
                          ? String(row.app.id)
                          : undefined
                    }
                    // A rule without a value (instance down) shows no value part, not a dash.
                    value={
                      row.value === null && row.threshold === null ? null : (
                        <AlertValue
                          value={row.value}
                          threshold={row.threshold}
                          unit={ruleUnit(row.rule)}
                        />
                      )
                    }
                    ruleTestId="alerts-pinned-rule"
                    targetTestId="alerts-pinned-target"
                  />
                  {/* The action column: the acknowledgement or its author, always in view. */}
                  <span className="alerts-pinned__action">
                    {row.held_by_maintenance === null ? null : (
                      <span
                        className="alerts-pinned__maintenance"
                        data-testid="alerts-pinned-maintenance"
                      >
                        {t('alerts:maintenance.heldBy')}{' '}
                        {row.held_by_maintenance.name === null ? null : (
                          <SafeText value={row.held_by_maintenance.name} maxLines={1} />
                        )}
                      </span>
                    )}
                    {row.state === 'ACKED' && row.ack_expires_at !== null ? (
                      <span className="alerts-muted" data-testid="alerts-pinned-ack-expires">
                        {t('alerts:history.pinned.ackUntil', {
                          time: format.dateTimeWithOffset(Date.parse(row.ack_expires_at)),
                        })}
                      </span>
                    ) : null}
                    <DeclareIncidentButton
                      dense
                      alert={declareFromAlert(row)}
                      data-testid="alerts-pinned-declare-incident"
                    />
                    {onEvidence === undefined || row.severity !== 'critical' ? null : (
                      <button
                        type="button"
                        className="control-button control-button--dense"
                        onClick={() => {
                          onEvidence(row);
                        }}
                        data-testid="alerts-pinned-evidence"
                      >
                        {t('alerts:history.action.evidence')}
                      </button>
                    )}
                    {canAck && onUnack !== undefined && row.state === 'ACKED' ? (
                      <button
                        type="button"
                        className="control-button control-button--dense"
                        onClick={() => {
                          onUnack(row);
                        }}
                        data-testid="alerts-pinned-unack"
                      >
                        {t('alerts:history.action.unack')}
                      </button>
                    ) : null}
                    {row.state === 'ACKED' && row.acked_by !== null ? (
                      <span className="alerts-pinned__acked">
                        <span className="alerts-muted">{t('alerts:history.pinned.ackedBy')}</span>{' '}
                        <SafeText value={row.acked_by} className="alerts-pinned__acked-by" />
                      </span>
                    ) : null}
                    {canAck && row.state === 'FIRING' ? (
                      <button
                        type="button"
                        className="control-button control-button--dense alerts-pinned__ack"
                        onClick={() => {
                          onAck(row);
                        }}
                        data-testid="alerts-pinned-ack"
                      >
                        {t('alerts:history.action.ack')}
                      </button>
                    ) : null}
                  </span>
                </li>
              ))}
            </ul>
          )}
          {query.data?.meta.truncated === true ? (
            <p className="alerts-muted" data-testid="alerts-pinned-truncated">
              {t('alerts:history.pinned.truncated')}
            </p>
          ) : null}
        </div>
        {noChannel ? null : <ChannelStatus channels={channels} />}
      </Card>
    </div>
  );
}

/** No notification channel: the fact and the way to add one, on one line above the list. */
function NoChannelNotice() {
  const { t } = useTranslation(['common', 'alerts']);
  const navigate = useNavigate();
  return (
    <div
      className="alerts-channel-status alerts-channel-status--none"
      data-testid="alerts-channel-status"
    >
      <Notice
        tone="warn"
        actions={
          <button
            type="button"
            className="control-button control-button--dense"
            onClick={() => {
              void navigate('/alerts/channels');
            }}
            data-testid="alerts-channel-status-open"
          >
            {t('alerts:history.channelStatus.open')}
          </button>
        }
        data-testid="alerts-channel-status-empty"
      >
        {t('alerts:history.channelStatus.noneLine')}
      </Notice>
    </div>
  );
}

/**
 * A time relative to now with the exact local time and offset as its tooltip (a formatted
 * timestamp, not a collected string); the dash without a time.
 */
function RelativeTime({
  iso,
  format,
}: {
  readonly iso: string | null;
  readonly format: Formatter;
}) {
  const ms = iso === null ? Number.NaN : Date.parse(iso);
  if (Number.isNaN(ms)) {
    return <span>{MISSING_DASH}</span>;
  }
  return (
    <time dateTime={new Date(ms).toISOString()} title={format.dateTimeWithOffset(ms)}>
      {format.relative(ms)}
    </time>
  );
}

/** The channels' last deliveries (shown when at least one channel exists), failing ones first. */
function ChannelStatus({
  channels,
}: {
  readonly channels: UseQueryResult<Enveloped<AlertChannel[]>>;
}) {
  const { t } = useTranslation(['common', 'alerts']);
  const format = useFormat();
  const list = channelStatusOrder(channels.data?.data ?? []);
  return (
    <div className="alerts-channel-status" data-testid="alerts-channel-status">
      <h3 className="alerts-channel-status__title">{t('alerts:history.channelStatus.title')}</h3>
      {channels.isError ? (
        <ErrorState
          compact
          error={errorInfo(channels.error)}
          onRetry={() => {
            void channels.refetch();
          }}
        />
      ) : channels.isPending ? (
        <LoadingState variant="block" />
      ) : (
        <ul className="alerts-channel-status__list">
          {list.map((channel) => (
            <li
              key={channel.channel_id}
              className={`alerts-channel-status__row alerts-channel-status__row--${channel.status}`}
              data-testid="alerts-channel-status-row"
              data-channel-id={channel.channel_id}
              data-status={channel.status}
              data-last-success={channel.last_success_at ?? ''}
              data-last-failure={channel.last_failure_at ?? ''}
            >
              <span className="alerts-channel-status__dot" aria-hidden="true" />
              <SafeText value={channel.name} className="alerts-channel-status__name" />
              <span className="alerts-muted">{channelTypeLabel(t, channel.type)}</span>
              {channel.consecutive_failures > 0 ? (
                <span className="alerts-delivery__error">
                  {t('alerts:history.channelStatus.failures', {
                    count: channel.consecutive_failures,
                  })}
                </span>
              ) : null}
              <span className="alerts-channel-status__time">
                {t('alerts:history.channelStatus.lastSuccessLabel')}{' '}
                <RelativeTime iso={channel.last_success_at} format={format} />
              </span>
              {channel.last_failure_at === null ? null : (
                <span className="alerts-channel-status__time">
                  {t('alerts:history.channelStatus.lastFailureLabel')}{' '}
                  <RelativeTime iso={channel.last_failure_at} format={format} />
                </span>
              )}
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}
