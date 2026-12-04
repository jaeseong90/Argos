// SPDX-License-Identifier: Apache-2.0
//
// Alert status widget (docs/15 §9.14 "알림 상태(발생 중 알림 필터)"): the firing and acknowledged
// alerts of the alert engine (`GET /overview/alerts`, the environment variable as its filter),
// kept to the widget's applications when it names any, newest first. Every row is the shared
// AlertSummaryRow (one alert-row grammar with the overview and the dashboard, round 3): state and
// severity in words, the rule, the application and target, value / threshold with the rule's unit
// and the time since it fired. Rule and application names are entered or collected strings
// (SafeText). A row opens the alert in the alert history.
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router';

import { listActiveAlerts, ruleUnit, type AlertEventItem } from '../../../api/alerts';
import { AlertSummaryRow, type AlertSummary } from '../../../components/AlertSummaryRow';
import { AlertValue } from '../../../components/AlertValue';
import { EmptyState } from '../../../components/EmptyState';
import { KpiValue } from '../../../components/KpiValue';
import { NavIcon } from '../../../components/NavIcon';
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

/**
 * The shared row's view of an active alert: since it fired = its duration back from the time the
 * answer arrived (the item's `ts` is its last change, an acknowledgement for example).
 */
function summaryOf(alert: AlertEventItem, answeredAt: number): AlertSummary {
  const since = answeredAt - alert.duration_s * 1000;
  return {
    state: alert.state,
    severity: alert.severity,
    rule: alert.rule.name,
    app: alert.app?.name ?? null,
    target:
      alert.target.type === 'app' || alert.target.type === 'server' ? null : alert.target.name,
    since: Number.isFinite(since) ? since : null,
  };
}

export interface AlertsWidgetProps {
  readonly app: AppRef | null | undefined;
  readonly env: WidgetEnv;
}

export function AlertsWidget({ app, env }: AlertsWidgetProps) {
  const { t } = useTranslation(['common', 'dashboards']);
  const format = useFormat();
  const navigate = useNavigate();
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
        <EmptyState
          compact
          icon={<NavIcon name="bell" />}
          title={t('dashboards:widget.alerts.none')}
          description={t('dashboards:widget.alerts.noneDescription')}
          actions={[
            {
              label: t('dashboards:widget.alerts.openHistory'),
              onClick: () => {
                void navigate('/alerts');
              },
            },
          ]}
          data-testid="cdash-alerts-none"
        />
      </div>
    );
  }
  const firing = rows.filter((alert) => alert.state === 'FIRING');
  const critical = firing.filter((alert) => alert.severity === 'critical').length;
  const warn = firing.length - critical;
  const acked = rows.length - firing.length;
  return (
    <div className="cdash-alerts-widget" data-testid="cdash-widget-alerts">
      <div className="cdash-alerts__summary" data-testid="cdash-alerts-summary">
        <p className="cdash-alerts__total">
          <KpiValue text={format.number(firing.length)} data-testid="cdash-alerts-firing" />
          <span className="cdash-alerts__total-label">{t('dashboards:widget.alerts.firing')}</span>
        </p>
        {/* Only the severities that fire (round 4: no "0 critical" line). */}
        <ul className="cdash-alerts__counts">
          {critical > 0 ? (
            <li className="cdash-severity cdash-severity--critical">
              {t('dashboards:widget.alerts.countCritical', { count: critical })}
            </li>
          ) : null}
          {warn > 0 ? (
            <li className="cdash-severity cdash-severity--warn">
              {t('dashboards:widget.alerts.countWarn', { count: warn })}
            </li>
          ) : null}
          {acked > 0 ? (
            <li className="cdash-muted">
              {t('dashboards:widget.alerts.countAcked', { count: acked })}
            </li>
          ) : null}
        </ul>
      </div>
      <ul className="cdash-alerts">
        {rows.map((alert) => (
          <li key={alert.event_id} className="cdash-alerts__row" data-testid="cdash-alert-row">
            <AlertSummaryRow
              href={`/alerts?alert=${encodeURIComponent(alert.event_id)}`}
              alert={summaryOf(alert, query.dataUpdatedAt)}
              appFallback={
                alert.app === null
                  ? t('dashboards:widget.alerts.server')
                  : t('dashboards:widget.unknownApp', { id: alert.app.id })
              }
              value={
                <AlertValue
                  value={alert.value}
                  threshold={alert.threshold}
                  unit={ruleUnit(alert.rule)}
                />
              }
            />
          </li>
        ))}
      </ul>
    </div>
  );
}
