// SPDX-License-Identifier: Apache-2.0
//
// Alert status widget (docs/15 §9.14 "알림 상태(발생 중 알림 필터)"): the firing and acknowledged
// alerts of the alert engine (`GET /overview/alerts`, the environment variable as its filter),
// kept to the widget's applications when it names any, newest first. Severity is a dot and a word
// (never colour alone); rule and application names are entered or collected strings (SafeText). A
// row opens the alert in the alert history.
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router';

import { listActiveAlerts, type AlertEventItem } from '../../../api/alerts';
import { SafeText } from '../../../components/SafeText';
import { useFormat } from '../../../i18n/format';
import { resolveApps, type AppRef } from '../definition';

import type { WidgetEnv } from './data';
import { WidgetEmpty, WidgetError, WidgetLoading } from './states';

/** Rows the widget lists at most. */
export const ALERT_ROWS = 50;

/** The alerts of `apps` (all when `apps` is null), newest first, at most ALERT_ROWS. */
export function filterAlerts(
  alerts: readonly AlertEventItem[],
  apps: readonly number[] | null,
): AlertEventItem[] {
  const keep = apps === null ? null : new Set(apps);
  return alerts
    .filter((alert) => keep === null || (alert.app !== null && keep.has(alert.app.id)))
    .sort((a, b) => Date.parse(b.ts) - Date.parse(a.ts))
    .slice(0, ALERT_ROWS);
}

export interface AlertsWidgetProps {
  readonly app: AppRef | null | undefined;
  readonly env: WidgetEnv;
}

export function AlertsWidget({ app, env }: AlertsWidgetProps) {
  const { t } = useTranslation(['common', 'dashboards']);
  const format = useFormat();
  const envFilter = env.variables.env;
  const query = useQuery({
    queryKey: ['custom-dashboards', 'data', 'alerts', envFilter],
    queryFn: ({ signal }) => listActiveAlerts(envFilter, signal),
    refetchInterval: 15_000,
  });
  if (query.data === undefined) {
    return query.isError ? (
      <WidgetError
        error={query.error}
        onRetry={() => {
          void query.refetch();
        }}
      />
    ) : (
      <WidgetLoading variant="table" />
    );
  }
  const apps = app === null || app === undefined ? null : resolveApps(app, env.variables);
  if (apps !== null && apps.length === 0) {
    return <WidgetEmpty reason="noApp" />;
  }
  const rows = filterAlerts(query.data.data, apps);
  if (rows.length === 0) {
    return (
      <div className="cdash-alerts cdash-alerts--none" data-testid="cdash-widget-alerts">
        <p className="cdash-alerts__none">
          <span className="cdash-dot cdash-dot--ok" aria-hidden="true" />
          {t('dashboards:widget.alerts.none')}
        </p>
      </div>
    );
  }
  return (
    <ul className="cdash-alerts" data-testid="cdash-widget-alerts">
      {rows.map((alert) => (
        <li key={alert.event_id} className="cdash-alerts__row" data-testid="cdash-alert-row">
          <span className={`cdash-severity cdash-severity--${alert.severity}`}>
            <span className={`cdash-dot cdash-dot--${alert.severity}`} aria-hidden="true" />
            {t(`dashboards:widget.alerts.severity.${alert.severity}`)}
          </span>
          <Link
            to={`/alerts?alert=${encodeURIComponent(alert.event_id)}`}
            className="cdash-alerts__rule"
          >
            <SafeText value={alert.rule.name} />
          </Link>
          <span className="cdash-muted cdash-alerts__app">
            {alert.app === null ? (
              t('dashboards:widget.alerts.server')
            ) : alert.app.name === null ? (
              t('dashboards:widget.unknownApp', { id: alert.app.id })
            ) : (
              <SafeText value={alert.app.name} />
            )}
          </span>
          <span className="cdash-muted cdash-alerts__duration">
            {alert.state === 'ACKED' ? `${t('dashboards:widget.alerts.acked')} · ` : ''}
            {format.duration(alert.duration_s * 1000)}
          </span>
        </li>
      ))}
    </ul>
  );
}
