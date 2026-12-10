// SPDX-License-Identifier: Apache-2.0
//
// Parts of the database analysis screens (docs/26 §2.1.4 to §2.1.6, ADR-0011 C-326): a severity in
// words with a dot (never colour alone, docs/15 §6.4), the place an event line opens (the query
// detail of a plan cost change, the history view of the sessions tab for a deadlock, the events
// tab of the database otherwise) and the words of an event line. Collected strings (names,
// settings, values, messages, versions) render through SafeText only (SEC-131).
import { useTranslation } from 'react-i18next';

import type { DbmFleetEvent } from '../../../api/dbmAnalysis';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { databasePath, databaseQueryPath, withParam } from '../dbm/paths';

import { direction, percentChange } from './analysisModel';

import '../../../components/badges.css';

const SEVERITY_TONE = { critical: 'down', warning: 'warn', info: 'unknown' } as const;

/** The alert states a database alert row can name (dbm.json analysis.events.alertState). */
const ALERT_STATES = ['firing', 'resolved', 'acknowledged', 'pending'] as const;
type AlertState = (typeof ALERT_STATES)[number];

function isAlertState(value: string): value is AlertState {
  return (ALERT_STATES as readonly string[]).includes(value);
}

/** A severity: Critical, Warning or Info, with a dot. */
export function SeverityTag({
  severity,
  'data-testid': testId,
}: {
  readonly severity: string;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const known = severity === 'critical' || severity === 'warning' || severity === 'info';
  return (
    <span
      className={`status-badge status-badge--${known ? SEVERITY_TONE[severity] : 'unknown'}`}
      data-severity={severity}
      data-testid={testId}
    >
      <span className="status-badge__dot" aria-hidden="true" />
      {known ? t(`dbm:recommendations.severity.${severity}`) : severity}
    </span>
  );
}

/**
 * The page an event line opens (without the carried state): the query detail of a plan cost
 * change, the deadlocks of the sessions history, the role changes and the other events in the
 * database's events tab.
 */
export function eventTarget(e: DbmFleetEvent): string {
  if (e.type === 'plan_cost_change' && e.signature !== null) {
    return databaseQueryPath(e.entity_id, e.signature);
  }
  const db = databasePath(e.entity_id);
  if (e.type === 'deadlock') {
    return withParam(
      withParam(withParam(db, 'tab', 'sessions'), 'view', 'history'),
      'focus',
      'deadlocks',
    );
  }
  if (e.type === 'collection_status') {
    return withParam(db, 'tab', 'collection');
  }
  if (e.type === 'alert') {
    return withParam(db, 'tab', 'overview');
  }
  const tabType: Record<string, string> = {
    role_change: 'role_change',
    aws_event: 'aws_event',
    setting_change: 'setting_change',
    deploy: 'deploy',
  };
  const etype = tabType[e.type];
  const events = withParam(db, 'tab', 'events');
  return etype === undefined ? events : withParam(events, 'etype', etype);
}

/** What happened, in words: the type's own fields (collected text through SafeText). */
export function EventWhat({ event: e }: { readonly event: DbmFleetEvent }) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const text = (value: string | null | undefined) =>
    value === null || value === undefined || value === '' ? null : value;
  switch (e.type) {
    case 'role_change':
    case 'collection_status': {
      const from = text(e.from_state);
      const to = text(e.to_state);
      return (
        <span data-testid="db-event-what">
          {t(`dbm:analysis.events.what.${e.type}`)}{' '}
          {from === null ? '—' : <SafeText value={from} />}
          {' → '}
          {to === null ? '—' : <SafeText value={to} />}
        </span>
      );
    }
    case 'plan_cost_change':
      return (
        <span data-testid="db-event-what">
          {t('dbm:analysis.events.what.plan_cost_change', {
            factor:
              e.cost_ratio === null
                ? '—'
                : `×${format.number(e.cost_ratio, e.cost_ratio >= 10 ? 0 : 2)}`,
          })}
        </span>
      );
    case 'setting_change': {
      const setting = text(e.setting);
      const oldValue = text(e.old_value);
      const newValue = text(e.new_value);
      return (
        <span data-testid="db-event-what">
          {setting === null ? '—' : <SafeText value={setting} mono />}{' '}
          {oldValue === null ? '—' : <SafeText value={oldValue} mono maxLines={1} />}
          {' → '}
          {newValue === null ? '—' : <SafeText value={newValue} mono maxLines={1} />}
        </span>
      );
    }
    case 'deadlock':
      return <span data-testid="db-event-what">{t('dbm:analysis.events.what.deadlock')}</span>;
    case 'aws_event': {
      const category = text(e.category);
      const message = text(e.text);
      return (
        <span data-testid="db-event-what">
          {category === null ? null : (
            <>
              <SafeText value={category} />
              {': '}
            </>
          )}
          {message === null ? '—' : <SafeText value={message} maxLines={1} />}
        </span>
      );
    }
    case 'deploy': {
      const app = text(e.app_name);
      const version = text(e.version);
      return (
        <span data-testid="db-event-what">
          {t('dbm:analysis.events.what.deploy')}{' '}
          {app === null ? String(e.app_id ?? '—') : <SafeText value={app} />}
          {version === null ? null : (
            <>
              {' '}
              <SafeText value={version} mono />
            </>
          )}
        </span>
      );
    }
    case 'alert': {
      const rule = text(e.rule_name);
      const state = text(e.to_state);
      return (
        <span data-testid="db-event-what">
          {rule === null ? (e.rule_id ?? '—') : <SafeText value={rule} />}{' '}
          {state === null ? null : (
            <span className="pill" data-state={state.toLowerCase()}>
              {isAlertState(state.toLowerCase())
                ? t(`dbm:analysis.events.alertState.${state.toLowerCase() as AlertState}`)
                : state.toLowerCase()}
            </span>
          )}
        </span>
      );
    }
    default:
      return <span data-testid="db-event-what">—</span>;
  }
}

/** A ratio as `+35%` with its direction in words for assistive technology. */
export function Change({
  ratio,
  worseWhenUp = true,
  'data-testid': testId,
}: {
  readonly ratio: number | null | undefined;
  readonly worseWhenUp?: boolean;
  readonly 'data-testid'?: string;
}) {
  const { t } = useTranslation(['common', 'dbm']);
  const format = useFormat();
  const pct = percentChange(ratio);
  const dir = direction(ratio);
  if (pct === null || dir === null) {
    return <span className="dbm-muted">—</span>;
  }
  const worse = dir === 'flat' ? null : (dir === 'up') === worseWhenUp;
  const text = `${pct > 0 ? '+' : ''}${format.number(pct, Math.abs(pct) >= 100 ? 0 : 1)}%`;
  return (
    <span
      className={`db-change${worse === null ? '' : worse ? ' db-change--worse' : ' db-change--better'}`}
      data-testid={testId}
      data-dir={dir}
    >
      {text}
      {worse !== null && (
        <span className="visually-hidden">
          {' '}
          {worse ? t('dbm:analysis.worse') : t('dbm:analysis.better')}
        </span>
      )}
    </span>
  );
}
