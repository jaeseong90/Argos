// SPDX-License-Identifier: Apache-2.0
//
// The starting points of a new dashboard (docs/15 §9.14 "빈 대시보드는 템플릿 3종"): application
// monitoring, database connections and external calls, whose widgets target the application
// variable ($apps) so one template serves any application chosen in the variables bar, and network
// operations (docs/25 §4.1, ADR-0011 C-322) for a wall display: the device status board, the
// topology map of every device, the open alerts and the busiest interfaces. Titles are
// written in the current language when the dashboard is created (they are ordinary user text from
// then on).
import {
  ALL_DEVICES_MAP,
  APPS_VARIABLE,
  DEFINITION_VERSION,
  type Definition,
  type Widget,
} from './definition';

export const TEMPLATE_KINDS = ['app', 'db', 'external', 'network'] as const;
export type TemplateKind = (typeof TEMPLATE_KINDS)[number];

/** Keys of dashboards:templates.widgets.* (widget titles of the templates). */
export type TemplateTitle =
  | 'tps'
  | 'p95'
  | 'errorRate'
  | 'active'
  | 'throughput'
  | 'responseTime'
  | 'xlog'
  | 'slowServices'
  | 'alerts'
  | 'poolUsage'
  | 'activeRequests'
  | 'sqlTime'
  | 'slowSql'
  | 'extTime'
  | 'slowHosts'
  | 'hostErrors'
  | 'deviceStatus'
  | 'networkMap'
  | 'openAlerts'
  | 'interfaceUtil';

/** Every template widget title key. */
export const TEMPLATE_TITLES: readonly TemplateTitle[] = [
  'tps',
  'p95',
  'errorRate',
  'active',
  'throughput',
  'responseTime',
  'xlog',
  'slowServices',
  'alerts',
  'poolUsage',
  'activeRequests',
  'sqlTime',
  'slowSql',
  'extTime',
  'slowHosts',
  'hostErrors',
  'deviceStatus',
  'networkMap',
  'openAlerts',
  'interfaceUtil',
];

/** Languages whose template titles are recognised (en and ko catalogs). */
const TITLE_LANGUAGES = ['en', 'ko'] as const;

/**
 * The template title key of a widget title that is still a template's default in a language the
 * UI knows (ADR-0010 C-271 round 3): a dashboard made from a template in English shows "처리량"
 * in the Korean UI and the other way round. A title the user changed is shown as written (null).
 * `resource` reads a loaded catalog text (i18n.getResource); a catalog not loaded matches nothing.
 */
export function templateTitleKey(
  title: string,
  resource: (language: string, key: string) => unknown,
): TemplateTitle | null {
  for (const key of TEMPLATE_TITLES) {
    for (const language of TITLE_LANGUAGES) {
      if (resource(language, `templates.widgets.${key}`) === title) {
        return key;
      }
    }
  }
  return null;
}

/** The definition of a template; `apps` become the variables' default applications. */
export function templateDefinition(
  kind: TemplateKind,
  title: (key: TemplateTitle) => string,
  apps: readonly number[],
): Definition {
  const app = APPS_VARIABLE;
  const widgets: Widget[] = (() => {
    switch (kind) {
      case 'app':
        return [
          {
            id: 'w1',
            type: 'number',
            title: title('tps'),
            x: 0,
            y: 0,
            w: 3,
            h: 1,
            options: { app, metric: 'tps' },
          },
          {
            id: 'w2',
            type: 'number',
            title: title('p95'),
            x: 3,
            y: 0,
            w: 3,
            h: 1,
            options: { app, metric: 'p95_ms', warn: 1_000, critical: 3_000, direction: 'above' },
          },
          {
            id: 'w3',
            type: 'number',
            title: title('errorRate'),
            x: 6,
            y: 0,
            w: 3,
            h: 1,
            options: { app, metric: 'error_rate', warn: 0.02, critical: 0.05, direction: 'above' },
          },
          {
            id: 'w4',
            type: 'number',
            title: title('active'),
            x: 9,
            y: 0,
            w: 3,
            h: 1,
            options: { app, metric: 'active' },
          },
          {
            id: 'w5',
            type: 'timeseries',
            title: title('throughput'),
            x: 0,
            y: 1,
            w: 6,
            h: 2,
            options: { source: 'app', app, series: ['tps'] },
          },
          {
            id: 'w6',
            type: 'timeseries',
            title: title('responseTime'),
            x: 6,
            y: 1,
            w: 6,
            h: 2,
            options: { source: 'app', app, series: ['avg_ms', 'p95_ms', 'p99_ms'] },
          },
          {
            id: 'w7',
            type: 'xlog',
            title: title('xlog'),
            x: 0,
            y: 3,
            w: 6,
            h: 3,
            options: { app },
          },
          {
            id: 'w8',
            type: 'toplist',
            title: title('slowServices'),
            x: 6,
            y: 3,
            w: 6,
            h: 3,
            options: { app, stats: 'services', sort: 'p95_ms', limit: 8 },
          },
          {
            id: 'w9',
            type: 'alerts',
            title: title('alerts'),
            x: 0,
            y: 6,
            w: 12,
            // One row (round 4): two rows were mostly empty for the usual few alerts; the list
            // scrolls inside the widget when there are more.
            h: 1,
            options: { app },
          },
        ];
      case 'db':
        return [
          {
            id: 'w1',
            type: 'timeseries',
            title: title('poolUsage'),
            x: 0,
            y: 0,
            w: 8,
            h: 2,
            options: { source: 'app', app, series: ['pool_usage_ratio'] },
          },
          {
            id: 'w2',
            type: 'active',
            title: title('activeRequests'),
            x: 8,
            y: 0,
            w: 4,
            h: 2,
            options: { app },
          },
          {
            id: 'w3',
            type: 'toplist',
            title: title('sqlTime'),
            x: 0,
            y: 2,
            w: 5,
            h: 3,
            options: { app, stats: 'sql', sort: 'sum_ms', limit: 8 },
          },
          {
            id: 'w4',
            type: 'table',
            title: title('slowSql'),
            x: 5,
            y: 2,
            w: 7,
            h: 3,
            options: { app, stats: 'sql', sort: 'p95_ms', limit: 20 },
          },
        ];
      case 'external':
        return [
          {
            id: 'w1',
            type: 'timeseries',
            title: title('extTime'),
            x: 0,
            y: 0,
            w: 8,
            h: 2,
            options: { source: 'app', app, series: ['ext_time_ms', 'ext_errors'] },
          },
          {
            id: 'w2',
            type: 'toplist',
            title: title('slowHosts'),
            x: 8,
            y: 0,
            w: 4,
            h: 2,
            options: { app, stats: 'external', sort: 'p95_ms', limit: 6 },
          },
          {
            id: 'w3',
            type: 'table',
            title: title('hostErrors'),
            x: 0,
            y: 2,
            w: 12,
            h: 3,
            options: { app, stats: 'external', sort: 'errors', limit: 20 },
          },
        ];
      case 'network':
        return [
          {
            id: 'w1',
            type: 'status_grid',
            title: title('deviceStatus'),
            x: 0,
            y: 0,
            w: 12,
            h: 2,
            options: { kind: 'network_device', sort: 'problems_first' },
          },
          {
            id: 'w2',
            type: 'network_topology',
            title: title('networkMap'),
            x: 0,
            y: 2,
            w: 8,
            h: 5,
            options: { map: ALL_DEVICES_MAP, labels: 'auto' },
          },
          {
            id: 'w3',
            type: 'alerts',
            title: title('openAlerts'),
            x: 8,
            y: 2,
            w: 4,
            h: 2,
            options: { app: null },
          },
          {
            id: 'w4',
            type: 'metric_query',
            title: title('interfaceUtil'),
            x: 8,
            y: 4,
            w: 4,
            h: 3,
            options: {
              queries: [
                {
                  name: 'snmp_if_utilization_percent',
                  time_aggregation: 'max',
                  space_aggregation: 'max',
                  group_by: ['interface'],
                },
              ],
              display: 'line',
            },
          },
        ];
    }
  })();
  return {
    version: DEFINITION_VERSION,
    variables: { apps: [...apps], env: null, instance: null },
    widgets,
  };
}
