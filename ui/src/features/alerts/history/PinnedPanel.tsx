// SPDX-License-Identifier: Apache-2.0
//
// The pinned top of the alert history (05 §2.9-1): the active FIRING and ACKED alerts of every
// application or of the selected one (`GET /overview/alerts`, filtered here by application), the
// counts by severity, and the channel status (last success and failure, consecutive failures;
// `GET /alerts/channels`). Without any channel the status is one line above the list and the
// list takes the whole width (round 4: the targets were cut at 1366 px beside a "No channel" box).
// A FIRING row can be acknowledged from here. Rule, application and target names and channel
// names are entered or collected strings (SafeText, SEC-60).
import type { UseQueryResult } from '@tanstack/react-query';
import { useEffect, useRef } from 'react';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { ruleUnit, type AlertChannel, type AlertEventItem } from '../../../api/alerts';
import type { Enveloped } from '../../../api/client';
import { errorInfo } from '../../../api/errors';
import { AlertStateLabel } from '../../../components/AlertStateLabel';
import { AlertValue } from '../../../components/AlertValue';
import { Card } from '../../../components/Card';
import { EmptyState } from '../../../components/EmptyState';
import { ErrorState } from '../../../components/ErrorState';
import { LoadingState } from '../../../components/LoadingState';
import { Notice } from '../../../components/Notice';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { MISSING_DASH } from '../../../utils/missing';
import { channelTypeLabel, ruleDisplayName, targetTypeLabel } from '../common/labels';

import { severityCounts } from './model';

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
}

export function PinnedPanel({
  query,
  rows,
  allApps,
  channels,
  highlightId,
  canAck,
  onAck,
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

  // No channel at all: one line above the list instead of a column of its own.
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
        <div className={`alerts-pinned__body${noChannel ? ' alerts-pinned__body--wide' : ''}`}>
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
                    className="alerts-pinned__row"
                    data-testid="alerts-pinned-row"
                    data-event-id={row.event_id}
                    data-state={row.state}
                    data-severity={row.severity}
                    data-highlighted={row.event_id === highlightId ? 'true' : undefined}
                  >
                    <AlertStateLabel state={row.state} severity={row.severity} />
                    <SafeText
                      value={ruleDisplayName(t, row.rule.name)}
                      className="alerts-pinned__rule"
                    />
                    <span className="alerts-pinned__where">
                      {row.app === null ? (
                        <span className="alerts-muted">{t('alerts:common.serverTarget')}</span>
                      ) : (
                        <SafeText
                          value={row.app.name ?? String(row.app.id)}
                          className="alerts-pinned__app"
                        />
                      )}
                      {/* A rule on the whole application names it once ("app-01", not "app-01
                        Application app-01"); other targets say what they are. */}
                      {row.target.type === 'app' || row.target.type === 'server' ? null : (
                        <span className="alerts-pinned__target-part">
                          <span className="alerts-muted">
                            {targetTypeLabel(t, row.target.type)}
                          </span>{' '}
                          {row.target.name === null ? null : (
                            <SafeText value={row.target.name} className="alerts-pinned__target" />
                          )}
                        </span>
                      )}
                    </span>
                    <AlertValue
                      value={row.value}
                      threshold={row.threshold}
                      unit={ruleUnit(row.rule)}
                    />
                    <span className="alerts-pinned__since">
                      {t('alerts:history.pinned.since', {
                        time: Number.isNaN(Date.parse(row.ts))
                          ? MISSING_DASH
                          : format.relative(Date.parse(row.ts)),
                      })}
                    </span>
                    {/* The action column: the acknowledgement or its author, always in place. */}
                    <span className="alerts-pinned__action">
                      {row.state === 'ACKED' && row.acked_by !== null ? (
                        <span className="alerts-pinned__acked">
                          <span className="alerts-muted">{t('alerts:history.pinned.ackedBy')}</span>{' '}
                          <SafeText value={row.acked_by} />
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
        </div>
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

/** The channels' last deliveries (shown when at least one channel exists). */
function ChannelStatus({
  channels,
}: {
  readonly channels: UseQueryResult<Enveloped<AlertChannel[]>>;
}) {
  const { t } = useTranslation(['common', 'alerts']);
  const format = useFormat();
  const time = (iso: string | null): string => {
    const ms = iso === null ? Number.NaN : Date.parse(iso);
    return Number.isNaN(ms) ? MISSING_DASH : format.dateTime(ms);
  };
  const list = channels.data?.data ?? [];
  return (
    <div className="alerts-channel-status" data-testid="alerts-channel-status">
      <h3 className="alerts-panel__subtitle">{t('alerts:history.channelStatus.title')}</h3>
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
              <SafeText value={channel.name} className="alerts-channel-status__name" />
              <span className="alerts-muted">{channelTypeLabel(t, channel.type)}</span>
              <span>
                {t('alerts:history.channelStatus.lastSuccess', {
                  time: time(channel.last_success_at),
                })}
              </span>
              <span>
                {t('alerts:history.channelStatus.lastFailure', {
                  time: time(channel.last_failure_at),
                })}
              </span>
              {channel.consecutive_failures > 0 ? (
                <span className="alerts-delivery__error">
                  {t('alerts:history.channelStatus.failures', {
                    count: channel.consecutive_failures,
                  })}
                </span>
              ) : null}
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}
