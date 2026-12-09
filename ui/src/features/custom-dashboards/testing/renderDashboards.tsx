// SPDX-License-Identifier: Apache-2.0
//
// Test harness of the custom dashboard screens: the list and a dashboard under a memory data router
// with their URL schema and route handles (as screens.ts declares them), the real query client,
// i18n and the generated client over the API stub (test/apiStub.ts), plus response fixtures.
// Test-only module: nothing in the application imports it.
import { QueryClientProvider } from '@tanstack/react-query';
import { I18nextProvider } from 'react-i18next';
import { createMemoryRouter, RouterProvider } from 'react-router';

import { createQueryClient } from '../../../api/queryClient';
import { installDomStubs } from '../../../components/testing/dom';
import { createI18n, type SupportedLanguage } from '../../../i18n';
import { CommonQ } from '../../../state/urlState';
import { CustomDashboardQ, TvQ } from '../../../state/viewsUrlState';
import { CustomDashboardPage } from '../CustomDashboardPage';
import { CustomDashboardsPage } from '../CustomDashboardsPage';
import { TvRotationPage } from '../TvBoard';

/** The dashboard screens at `path`; the test renders `element`. */
export function dashboardsApp(
  path: string,
  options: { language?: SupportedLanguage; state?: unknown } = {},
) {
  installDomStubs();
  const router = createMemoryRouter(
    [
      {
        path: '/dashboards',
        element: <CustomDashboardsPage />,
        handle: { urlSchema: CommonQ, screen: { live: false } },
      },
      {
        path: '/dashboards/tv',
        element: <TvRotationPage />,
        handle: { urlSchema: TvQ, screen: { live: false } },
      },
      {
        path: '/dashboards/:dashboardId',
        element: <CustomDashboardPage />,
        handle: { urlSchema: CustomDashboardQ, screen: { live: true } },
      },
      { path: '/alerts', element: <p data-testid="alerts-stub" /> },
      { path: '/apps/:appId/*', element: <p data-testid="app-screen-stub" /> },
    ],
    {
      initialEntries: [
        {
          pathname: path.split('?')[0] ?? path,
          search: path.includes('?') ? `?${path.split('?')[1] ?? ''}` : '',
          state: options.state,
        },
      ],
    },
  );
  const element = (
    <I18nextProvider i18n={createI18n(options.language ?? 'en')}>
      <QueryClientProvider client={createQueryClient()}>
        <RouterProvider router={router} />
      </QueryClientProvider>
    </I18nextProvider>
  );
  return {
    element,
    router,
    url: () => `${router.state.location.pathname}${router.state.location.search}`,
  };
}

export const ME = '6f1f0c3e-0000-4000-8000-0000000000aa';
export const OTHER = '6f1f0c3e-0000-4000-8000-0000000000bb';
export const DASHBOARD_ID = '9c4d0000-0000-4000-8000-000000000001';

/** A definition with a number, a note and a top list widget on $apps. */
export function definitionBody(): Record<string, unknown> {
  return {
    version: 1,
    variables: { apps: [3], env: null, instance: null },
    widgets: [
      {
        id: 'w1',
        type: 'number',
        title: 'Error rate',
        x: 0,
        y: 0,
        w: 4,
        h: 1,
        options: {
          app: '$apps',
          metric: 'error_rate',
          warn: 0.05,
          critical: 0.1,
          direction: 'above',
        },
      },
      {
        id: 'w2',
        type: 'note',
        title: '<b>runbook</b>',
        x: 4,
        y: 0,
        w: 4,
        h: 1,
        options: { text: '<img src=x onerror="window.__xss=1">\nCall the DBA' },
      },
      {
        id: 'w3',
        type: 'toplist',
        title: 'Slow services',
        x: 0,
        y: 1,
        w: 6,
        h: 2,
        options: { app: '$apps', stats: 'services', sort: 'p95_ms', limit: 5 },
      },
    ],
  };
}

/** `GET /dashboards/{id}` data. */
export function dashboardBody(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    dashboard_id: DASHBOARD_ID,
    title: 'Payments',
    description: null,
    visibility: 'shared',
    owner_id: ME,
    owner_name: 'alice',
    can_edit: true,
    revision: 3,
    definition_version: 1,
    widget_count: 3,
    created_at: '2026-12-01T00:00:00.000Z',
    updated_at: '2026-12-02T00:00:00.000Z',
    updated_by_name: 'alice',
    team_ids: [],
    definition: definitionBody(),
    ...overrides,
  };
}

/** A list row. */
export function summaryBody(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    dashboard_id: DASHBOARD_ID,
    title: 'Payments',
    description: null,
    visibility: 'private',
    owner_id: ME,
    owner_name: 'alice',
    can_edit: true,
    revision: 1,
    widget_count: 3,
    created_at: '2026-12-01T00:00:00.000Z',
    updated_at: '2026-12-02T00:00:00.000Z',
    updated_by_name: 'alice',
    team_ids: [],
    ...overrides,
  };
}

/** `GET /apps` data: one application. */
export function appsBody(): Record<string, unknown>[] {
  return [
    {
      app_id: 3,
      name: 'order-api',
      env: 'prod',
      group: null,
      apdex_t_ms: 500,
      slow_threshold_ms: 1000,
      instances_up: 1,
      instances_total: 1,
      kinds: ['HTTP'],
      last_seen_at: '2026-12-02T00:00:00.000Z',
      created_at: '2026-12-01T00:00:00.000Z',
      app_packages: [],
      registered_from_app_id: null,
      registration_policy: 'auto',
      registration_policy_inherited: true,
      recommended_rules_applied: false,
      tokens_active: 1,
    },
  ];
}

/** `GET /apps/{appId}/dashboard` data with the tiles the number widget reads. */
export function appDashboardBody(errorRate: number | null): Record<string, unknown> {
  return {
    tiles: {
      tps: 12.5,
      avg_ms: 120,
      p95_ms: 480,
      p99_ms: 900,
      error_rate: errorRate,
      active: 2,
      count: 750,
      delta: {
        basis: 'prev',
        tps: null,
        avg_ms: null,
        p95_ms: null,
        p99_ms: null,
        error_rate: null,
        active: null,
      },
    },
    series: {
      ts: [],
      count: [],
      tps: [],
      avg_ms: [],
      p95_ms: [],
      p99_ms: [],
      error_rate: [],
      active: [],
      heap_used: [],
      heap_max: [],
      gc_pause_ms: [],
      cpu: [],
      system_cpu: [],
      tomcat_busy_ratio: [],
      pool_usage_ratio: {},
      ext_time_ms: [],
      ext_errors: null,
    },
    instances: [],
    firing: [],
    collection: {
      agent_drops: 0,
      server_drops: 0,
      server_drops_quota: 0,
      ingest_lag_s: null,
      clock_skew_instances: 0,
      excluded: 0,
      late: 0,
      batch_running: 0,
    },
    events: [],
    outages: [],
  };
}

/** `GET /apps/{appId}/services/stats` data. */
export function serviceStatsBody(): Record<string, unknown>[] {
  return [
    {
      service_id: '11',
      service: '<script>alert(1)</script>/checkout',
      count: 100,
      errors: 2,
      error_rate: 0.02,
      avg_ms: 300,
      p50_ms: 200,
      p95_ms: 2_900,
      p99_ms: 3_500,
      max_ms: 4_000,
      apdex: 0.8,
      sum_ms: 30_000,
      sql_time_ratio: 0.4,
      ext_time_ratio: 0.1,
    },
    {
      service_id: '12',
      service: 'GET /api/orders',
      count: 300,
      errors: 0,
      error_rate: 0,
      avg_ms: 80,
      p50_ms: 60,
      p95_ms: 310,
      p99_ms: 500,
      max_ms: 900,
      apdex: 0.99,
      sum_ms: 24_000,
      sql_time_ratio: 0.2,
      ext_time_ratio: 0,
    },
  ];
}
