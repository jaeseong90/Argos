// SPDX-License-Identifier: Apache-2.0
//
// The ten required items of the alert history (05 §2.9-2) in nine columns: time, application
// (environment) with the target (type and name; ADR-0010 C-271 round 3 merged the two columns so
// the deliveries and the acknowledgement stay visible at 1366 px), rule, severity, state transition
// (from → to with the reason, C-227 (3)), current value / threshold with the rule's unit (C-227
// (4)), duration, deliveries per channel (status, attempts, error code; F-S27) and the
// acknowledging user with the note; a transition whose notification an inhibition rule held shows
// "Held by <rule>" there (ADR-0010 C-274 (3)). The time is the row's link to where the alert happened (the
// server's deep link); within one day it is the clock time only. Rule, target, application,
// environment, user, note and channel names are entered or collected strings and render through
// SafeText (SEC-60). The row actions ("⋯") are a separate column.
import type { TFunction } from 'i18next';
import type { ReactNode } from 'react';

import { eventReason, ruleUnit, type AlertEvent } from '../../../api/alerts';
import type { Untrusted } from '../../../api/untrusted';
import { AlertStateLabel } from '../../../components/AlertStateLabel';
import { AlertValue } from '../../../components/AlertValue';
import { COLUMN_WIDTH, type DataTableColumn } from '../../../components/DataTable';
import { InstanceName } from '../../../components/InstanceName';
import { SafeText } from '../../../components/SafeText';
import { ValueText } from '../../../components/ValueText';
import type { Formatter } from '../../../i18n/format';
import { MISSING_DASH } from '../../../utils/missing';
import { GroupValues } from '../common/GroupValues';
import {
  deliveryErrorLabel,
  deliveryStatusLabel,
  reasonLabel,
  ruleDisplayName,
  severityLabel,
  targetTypeLabel,
} from '../common/labels';

/** Column ids of the required columns, in display order (E2E contract, plan §1.4). */
export const EVENT_COLUMN_IDS = [
  'ts',
  'app',
  'rule',
  'severity',
  'transition',
  'value',
  'duration',
  'deliveries',
  'acked_by',
] as const;

export interface EventColumnsContext {
  readonly t: TFunction<['common', 'alerts']>;
  readonly format: Formatter;
  /** Channel id → name (GET /alerts/channels); unknown ids show a short id. */
  readonly channelNames: ReadonlyMap<string, Untrusted>;
  /** Team id → name (GET /teams) for the deliveries to a team (ADR-0010 C-284 (7)). */
  readonly teamNames?: ReadonlyMap<string, Untrusted>;
  /** The signed-in user: an e-mail delivered to this user reads "to you". */
  readonly selfUserId?: string | null;
  /** The row actions cell; absent: no actions column (nothing to do for this role). */
  readonly actions?: (event: AlertEvent) => ReactNode;
  /** The time of a row as the link to where the alert happened (the deep link). */
  readonly timeLink: (event: AlertEvent, time: ReactNode) => ReactNode;
  /** Every row of the range falls on one local day: the time column shows the clock time only. */
  readonly sameDay: boolean;
}

function shortId(id: string): string {
  return id.length > 8 ? `${id.slice(0, 8)}…` : id;
}

/**
 * The columns at 1366 px (round 3, design round 5): the fixed widths with the header minimums
 * (en "Value / threshold" 129 px, "Actions" 63 px, "Time UTC+9" 80 px) and the card's 16 px edges
 * add up to 1,124 px of the 1,132 px the card has, so the deliveries and the acknowledgement stay
 * in view on a range within one day.
 */
export function eventColumns(ctx: EventColumnsContext): DataTableColumn<AlertEvent>[] {
  // GET /alerts/events has one order (newest first) and no sort parameter: no sortable header.
  return columnsOf(ctx).map((column) => ({ ...column, sortable: false }));
}

/** The target of an event when it says more than its application (an instance, service, host). */
function ownTarget(row: AlertEvent): boolean {
  if (row.target.type !== 'app') {
    return true;
  }
  return row.app === null || (row.target.name !== null && row.target.name !== row.app.name);
}

function columnsOf(ctx: EventColumnsContext): DataTableColumn<AlertEvent>[] {
  const { t, format, channelNames } = ctx;
  const teamNames = ctx.teamNames ?? new Map<string, Untrusted>();
  const columns: DataTableColumn<AlertEvent>[] = [
    {
      id: 'ts',
      header: t('alerts:history.column.ts'),
      value: (row) => Date.parse(row.ts),
      // The times are local: the header says which zone ("Time UTC+9", audit X-06).
      timeZone: true,
      // "Time UTC+9" over "14:30:00" (88); a range over several days shows the date too.
      width: ctx.sameDay ? 88 : COLUMN_WIDTH.datetime,
      render: (row) => {
        const ms = Date.parse(row.ts);
        return Number.isNaN(ms)
          ? MISSING_DASH
          : ctx.timeLink(
              row,
              <time dateTime={new Date(ms).toISOString()} title={format.dateTimeWithOffset(ms)}>
                {ctx.sameDay ? format.time(ms) : format.dateTime(ms)}
              </time>,
            );
      },
    },
    {
      id: 'app',
      header: t('alerts:history.column.app'),
      value: (row) => row.app?.name ?? null,
      width: 156,
      grow: 1,
      render: (row) => (
        <span className="alerts-cell-pair alerts-app-target">
          {row.app === null ? (
            <span className="alerts-muted">
              {row.target.type === 'metric'
                ? t('alerts:common.metricTarget')
                : t('alerts:common.serverTarget')}
            </span>
          ) : (
            <span className="alerts-app-target__app">
              <SafeText value={row.app.name ?? String(row.app.id)} />
              {row.env === null ? null : (
                <span className="alerts-env">
                  <SafeText value={row.env} />
                </span>
              )}
            </span>
          )}
          {ownTarget(row) ? (
            <span
              className="alerts-target"
              data-testid="alerts-target"
              data-target-type={row.target.type}
            >
              <span className="alerts-muted">{targetTypeLabel(t, row.target.type)}</span>{' '}
              {row.target.type === 'metric' &&
              row.group !== null &&
              Object.keys(row.group).length > 0 ? (
                // ADR-0011 C-295 (3): the group of a metric query alert, key by key.
                <GroupValues group={row.group} />
              ) : row.target.name === null ? (
                row.target.id === null ? null : (
                  <SafeText value={row.target.id} mono />
                )
              ) : row.target.type === 'instance' ? (
                // Pods of one application differ at the end (audit X-01): keep the tail.
                <InstanceName name={row.target.name} />
              ) : (
                <SafeText value={row.target.name} />
              )}
            </span>
          ) : null}
        </span>
      ),
    },
    {
      id: 'rule',
      header: t('alerts:history.column.rule'),
      value: (row) => row.rule.name,
      width: 120,
      // Round 4: the rule no longer takes most of a wide table (about 500 px at 1920 while the
      // transition had none to spare); the extra width goes to the transition as well.
      grow: 1,
      render: (row) => (
        <SafeText
          value={ruleDisplayName(t, row.rule.name)}
          className="alerts-rule-name"
          data-testid="alerts-rule-name"
        />
      ),
    },
    {
      id: 'severity',
      header: t('alerts:history.column.severity'),
      value: (row) => row.severity,
      width: 72,
      render: (row) => (
        <span
          className={`alerts-severity alerts-severity--${row.severity ?? 'none'}`}
          data-severity={row.severity ?? 'none'}
        >
          {severityLabel(t, row.severity)}
        </span>
      ),
    },
    {
      id: 'transition',
      header: t('alerts:history.column.transition'),
      value: (row) => row.state,
      width: 192,
      grow: 1,
      // The states on the first line (the earlier state as quiet text, the new one as the pill),
      // the reason on a muted second line (alerts.css, design round 5, audit S-02).
      render: (row) => {
        const reason = eventReason(row);
        const reasonText = reason === null ? MISSING_DASH : reasonLabel(t, reason);
        return (
          <span className="alerts-transition">
            <span className="alerts-transition__states">
              {row.from_state === null ? null : (
                <>
                  <span className="alerts-transition__from">
                    <AlertStateLabel state={row.from_state} data-testid="alerts-from-state" />
                  </span>
                  <span className="alerts-transition__arrow" aria-hidden="true" />
                  <span className="visually-hidden">{t('alerts:history.transitionTo')}</span>
                </>
              )}
              <AlertStateLabel state={row.state} data-testid="alerts-to-state" />
            </span>
            <span
              className="alerts-reason"
              data-testid="alerts-reason"
              data-reason={reason ?? 'none'}
              // The reason is cut with an ellipsis in a narrow column: the whole (translated) text
              // is its tooltip.
              title={`${reasonText} · ${t('alerts:history.reasonTitle')}`}
            >
              {reasonText}
            </span>
          </span>
        );
      },
    },
    {
      id: 'value',
      header: t('alerts:history.column.value'),
      value: (row) => row.value,
      width: 112,
      render: (row) => (
        <AlertValue value={row.value} threshold={row.threshold} unit={ruleUnit(row.rule)} />
      ),
    },
    {
      id: 'duration',
      header: t('alerts:history.column.duration'),
      value: (row) => row.duration_s,
      kind: 'seconds',
      width: 72,
      render: (row) => (
        <ValueText value={row.duration_s} unit="seconds" data-testid="alerts-duration" />
      ),
    },
    {
      id: 'deliveries',
      header: t('alerts:history.column.deliveries'),
      value: (row) => row.deliveries.length,
      // One delivery per line (growing rows): the channel names take the rest of the width.
      width: 112,
      grow: 1,
      render: (row) => (
        <span className="alerts-delivery-cell">
          {row.inhibited_by === null ? null : (
            <span
              className="alerts-inhibited"
              title={t('alerts:history.inhibitedTitle')}
              data-testid="alerts-inhibited-by"
              data-source-event-id={row.inhibited_by.event_id}
            >
              <span>{t('alerts:history.inhibitedBy')}</span>
              {row.inhibited_by.rule_name === null ? (
                <span className="alerts-muted">{t('alerts:history.inhibitedByUnknown')}</span>
              ) : (
                <SafeText value={row.inhibited_by.rule_name} />
              )}
            </span>
          )}
          {row.held_by_maintenance === null ? null : (
            <span
              className="alerts-inhibited"
              title={t('alerts:history.maintenanceTitle')}
              data-testid="alerts-held-by-maintenance"
              data-window-id={row.held_by_maintenance.id}
            >
              <span>{t('alerts:maintenance.heldBy')}</span>
              {row.held_by_maintenance.name === null ? null : (
                <SafeText value={row.held_by_maintenance.name} />
              )}
            </span>
          )}
          {row.deliveries.length === 0 ? (
            row.inhibited_by === null && row.held_by_maintenance === null ? (
              <span className="alerts-muted" data-testid="alerts-deliveries-none">
                {t('alerts:history.noDeliveries')}
              </span>
            ) : null
          ) : (
            <span className="alerts-deliveries">
              {row.deliveries.map((delivery) => {
                const name =
                  delivery.channel_id === null ? undefined : channelNames.get(delivery.channel_id);
                const team =
                  delivery.target_kind === 'team' && delivery.target_id !== null
                    ? teamNames.get(delivery.target_id)
                    : undefined;
                return (
                  <span
                    key={`${delivery.target_kind}:${delivery.target_id ?? ''}:${delivery.channel_id ?? ''}:${delivery.recipient_user_id ?? ''}`}
                    className={`alerts-delivery alerts-delivery--${delivery.status}`}
                    data-testid="alerts-delivery"
                    data-channel-id={delivery.channel_id ?? undefined}
                    data-target-kind={delivery.target_kind}
                    data-status={delivery.status}
                    data-attempts={delivery.attempts}
                    data-error={delivery.last_error_code ?? undefined}
                  >
                    {/* The status is the dot's colour and its (hidden) word; the channel name
                        gets the width (design round 5). Attempts show when it took more than one. */}
                    <span className="alerts-delivery__name">
                      <span className="alerts-delivery__dot" aria-hidden="true" />
                      <span className="visually-hidden">
                        {deliveryStatusLabel(t, delivery.status)}
                      </span>
                      {delivery.channel_id === null ? (
                        <span>
                          {delivery.target_kind === 'team'
                            ? t('alerts:history.delivery.teamMail')
                            : delivery.recipient_user_id !== null &&
                                delivery.recipient_user_id === ctx.selfUserId
                              ? t('alerts:history.delivery.mailToYou')
                              : t('alerts:history.delivery.userMail')}
                        </span>
                      ) : name === undefined ? (
                        <span className="alerts-mono">{shortId(delivery.channel_id)}</span>
                      ) : (
                        <SafeText value={name} />
                      )}
                      {delivery.target_kind === 'team' ? (
                        <span className="alerts-muted">
                          {t('alerts:history.delivery.team')}{' '}
                          {team === undefined ? (
                            <span className="alerts-mono">{shortId(delivery.target_id ?? '')}</span>
                          ) : (
                            <SafeText value={team} />
                          )}
                        </span>
                      ) : null}
                    </span>
                    {delivery.attempts > 1 || delivery.status !== 'sent' ? (
                      <span className="alerts-muted">
                        {t('alerts:history.attempts', { count: delivery.attempts })}
                      </span>
                    ) : null}
                    {delivery.last_error_code === null ? null : (
                      <span className="alerts-delivery__error">
                        {deliveryErrorLabel(t, delivery.last_error_code)}
                      </span>
                    )}
                  </span>
                );
              })}
            </span>
          )}
        </span>
      ),
    },
    {
      id: 'acked_by',
      header: t('alerts:history.column.ackedBy'),
      value: (row) => row.acked_by,
      width: 88,
      render: (row) =>
        row.acked_by === null ? (
          MISSING_DASH
        ) : (
          <span className="alerts-cell-pair alerts-acked">
            <SafeText value={row.acked_by} data-testid="alerts-acked-by" />
            {row.note === null ? null : (
              <span className="alerts-note">
                <SafeText value={row.note} data-testid="alerts-ack-note-text" />
              </span>
            )}
          </span>
        ),
    },
  ];
  const actions = ctx.actions;
  if (actions !== undefined) {
    columns.push({
      id: 'actions',
      header: t('alerts:history.column.actions'),
      value: () => null,
      // The "⋯" menu only (round 3: the time is the row's link to where the alert happened).
      width: 48,
      sortable: false,
      hideable: false,
      // A wide range still keeps the menu in reach at the right edge.
      pin: 'end',
      render: actions,
    });
  }
  return columns;
}
