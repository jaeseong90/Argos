// SPDX-License-Identifier: Apache-2.0
//
// The monitoring state of a database (docs/15 §9.22, ADR-0011 C-295 (5)): a monitored database
// shows its last connection check (`argos_integration_status` of the last 15 minutes: OK, warning,
// critical, unknown; "No recent check" without a point) as a coloured dot and its word, or plain
// "Monitored" while the check is not read (or could not be read); the others "Not monitored" in
// the muted pill. The colour is never the only signal (WCAG 1.4.1): the word is shown and screen
// readers hear "Monitored: OK" with the tooltip's sentence. Fixed texts only.
import { useTranslation } from 'react-i18next';

import type { DatabaseEntity } from '../../api/databases';
import { Hint } from '../../components/Hint';

import '../../components/badges.css';

/** The state a badge shows. */
export type BadgeState =
  'ok' | 'warning' | 'critical' | 'unknown' | 'no_recent' | 'monitored' | 'unmonitored';

const STATE_CLASS: Readonly<Record<Exclude<BadgeState, 'unmonitored'>, string>> = {
  ok: 'status-badge--up',
  warning: 'status-badge--warn',
  critical: 'status-badge--down',
  unknown: 'status-badge--unknown',
  no_recent: 'status-badge--unknown',
  monitored: 'status-badge--unknown',
};

export function badgeState(database: Pick<DatabaseEntity, 'monitoring' | 'health'>): BadgeState {
  if (database.monitoring === 'unmonitored') {
    return 'unmonitored';
  }
  if (database.health === null) {
    return 'monitored';
  }
  return database.health === 'none' ? 'no_recent' : database.health.health;
}

/** Sort order of the states: problems first (critical, warning), not monitored last. */
export const BADGE_ORDER: Readonly<Record<BadgeState, number>> = {
  critical: 0,
  warning: 1,
  unknown: 2,
  no_recent: 3,
  monitored: 4,
  ok: 5,
  unmonitored: 6,
};

export function MonitoringBadge({
  database,
  'data-testid': testId,
}: {
  readonly database: Pick<DatabaseEntity, 'monitoring' | 'health'>;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'databases']);
  const state = badgeState(database);
  if (state === 'unmonitored') {
    const tooltip = t('databases:monitoring.tooltip.unmonitored');
    return (
      <Hint title={tooltip}>
        <span className="pill db-monitoring--off" data-state={state} data-testid={testId}>
          {t('databases:monitoring.unmonitored')}
          <span className="visually-hidden">{tooltip}</span>
        </span>
      </Hint>
    );
  }
  const label =
    state === 'monitored'
      ? t('databases:monitoring.monitored')
      : t(`databases:monitoring.health.${state}`);
  const tooltip = t(`databases:monitoring.tooltip.${state}`);
  return (
    <Hint title={tooltip}>
      <span
        className={`status-badge ${STATE_CLASS[state]}`}
        data-state={state}
        data-testid={testId}
      >
        <span className="status-badge__dot" aria-hidden="true" />
        {state !== 'monitored' && (
          <span className="visually-hidden">{t('databases:monitoring.monitored')}: </span>
        )}
        <span className="status-badge__label">{label}</span>
        <span className="visually-hidden">{tooltip}</span>
      </span>
    </Hint>
  );
}
