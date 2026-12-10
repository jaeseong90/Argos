// SPDX-License-Identifier: Apache-2.0
//
// Test harness of the report screens: the list (with its schedules tab) and one report under a
// memory data router with their URL schemas and route handles (as screens.ts declares them), the
// real query client, i18n and the generated client over the API stub (test/apiStub.ts), plus
// response fixtures. Test-only module: nothing in the application imports it.
import { QueryClientProvider } from '@tanstack/react-query';
import { I18nextProvider } from 'react-i18next';
import { createMemoryRouter, RouterProvider } from 'react-router';

import { createQueryClient } from '../../../api/queryClient';
import { installDomStubs } from '../../../components/testing/dom';
import { createI18n, type SupportedLanguage } from '../../../i18n';
import { CommonQ, ReportsQ } from '../../../state/urlState';
import { ReportPage } from '../ReportPage';
import { ReportsPage } from '../ReportsPage';

/** The report screens at `path`; the test renders `element`. */
export function reportsApp(path: string, options: { language?: SupportedLanguage } = {}) {
  installDomStubs();
  const router = createMemoryRouter(
    [
      {
        path: '/reports',
        element: <ReportsPage />,
        handle: { urlSchema: ReportsQ, screen: { live: false } },
      },
      {
        path: '/reports/:reportId',
        element: <ReportPage />,
        handle: { urlSchema: CommonQ, screen: { live: false } },
      },
      { path: '/apps/:appId/*', element: <p data-testid="app-screen-stub" /> },
    ],
    {
      initialEntries: [
        {
          pathname: path.split('?')[0] ?? path,
          search: path.includes('?') ? `?${path.split('?')[1] ?? ''}` : '',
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

export const REPORT_ID = '5b0a0000-0000-4000-8000-000000000001';
export const SCHEDULE_ID = '5c0a0000-0000-4000-8000-000000000001';
export const CHANNEL_ID = '5d0a0000-0000-4000-8000-000000000001';

/** 24 hourly buckets of 2026-12-03 in Asia/Seoul (15:00 UTC the day before). */
function hourly(): Record<string, unknown>[] {
  const start = Date.parse('2026-12-02T15:00:00Z');
  const out: Record<string, unknown>[] = [];
  for (let i = 0; i < 24; i += 1) {
    const requests = i === 12 ? 400 : i === 0 ? 10 : 0;
    out.push({
      from: new Date(start + i * 3_600_000).toISOString(),
      to: new Date(start + (i + 1) * 3_600_000).toISOString(),
      requests,
      errors: i === 0 ? 1 : 0,
      error_rate: requests === 0 ? null : i === 0 ? 0.1 : 0,
      avg_ms: requests === 0 ? null : 120,
    });
  }
  return out;
}

/** A daily report snapshot of one application; `patch` replaces top-level fields. */
export function bodyOf(patch: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    schema_version: 1,
    kind: 'daily',
    scope: { app_id: 3, app_name: 'shop', env: 'prod' },
    period: {
      from: '2026-12-02T15:00:00Z',
      to: '2026-12-03T15:00:00Z',
      timezone: 'Asia/Seoul',
      first_day: '2026-12-03',
      last_day: '2026-12-03',
    },
    previous: {
      from: '2026-12-01T15:00:00Z',
      to: '2026-12-02T15:00:00Z',
      timezone: 'Asia/Seoul',
      first_day: '2026-12-02',
      last_day: '2026-12-02',
    },
    transaction_kind: 'HTTP',
    kpis: {
      requests: { current: 2_400, previous: 200 },
      errors: { current: 48, previous: 2 },
      error_rate: { current: 0.02, previous: 0.0186 },
      p95_ms: { current: 812, previous: 700 },
      apdex: { current: 0.94, previous: 0.95 },
      outage_minutes: { current: 30, previous: 0 },
    },
    trend: { bucket: '1h', buckets: hourly() },
    apps: [],
    top_services: [
      {
        service_id: '18446744073709551615',
        service: '<img src=x onerror="window.__xss=1">',
        requests: 400,
        errors: 4,
        error_rate: 0.01,
        sum_ms: 480_000,
        avg_ms: 1_200,
        p95_ms: 2_100,
        apdex: 0.8,
      },
    ],
    top_sql: [
      {
        sql_id: '42',
        sql_normalized: '\'"><script>window.__xss=1</script>',
        sql_truncated: false,
        db_name: 'orders',
        count: 9_000,
        errors: 0,
        sum_ms: 90_000,
        avg_ms: 10,
        p95_ms: 40,
      },
    ],
    top_errors: [
      {
        group_id: '7',
        error_class: 'com.example.OrderMissing',
        message_pattern: 'Order <id> not found',
        count: 33,
        is_new: true,
        regressed: false,
        first_seen: '2026-12-03T01:00:00Z',
        last_seen: '2026-12-03T09:00:00Z',
      },
      {
        group_id: '8',
        error_class: 'java.net.SocketTimeoutException',
        message_pattern: null,
        count: 5,
        is_new: false,
        regressed: true,
        first_seen: '2026-11-01T01:00:00Z',
        last_seen: '2026-12-03T08:00:00Z',
      },
    ],
    top_hosts: [
      {
        host_id: '9',
        host: 'https://pay.example:443',
        count: 400,
        errors: 12,
        timeouts: 3,
        connect_failures: 1,
        sum_ms: 80_000,
        avg_ms: 200,
        p95_ms: 450,
      },
    ],
    alerts: {
      critical: 1,
      warn: 2,
      previous_total: 1,
      top_rules: [
        { rule_id: '6f9d6c1e-1d4c-4c87-9f43-3f2c3a7d1e11', name: 'p95 > 1s', firings: 2 },
      ],
      avg_time_to_ack_s: 300,
      avg_time_to_resolve_s: 1_800,
      open: 1,
    },
    deploys: [
      {
        ts: '2026-12-03T02:00:00Z',
        app_id: 3,
        app_name: 'shop',
        version: '1.4.2',
        title: 'release',
      },
    ],
    notes: {
      retention_exceeded: false,
      apps_truncated: false,
      services_truncated: false,
      trend_unavailable: false,
    },
    // An application report has no network section (docs/26 3.1.7).
    network: null,
    ...patch,
  };
}

/** A list row. */
export function summaryBody(patch: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    report_id: REPORT_ID,
    kind: 'daily',
    app_id: 3,
    app_name: 'shop',
    env: 'prod',
    period_from: '2026-12-02T15:00:00Z',
    period_to: '2026-12-03T15:00:00Z',
    timezone: 'Asia/Seoul',
    first_day: '2026-12-03',
    last_day: '2026-12-03',
    created_at: '2026-12-04T00:00:00Z',
    created_by_name: 'alice',
    schedule_id: null,
    schedule_name: null,
    ...patch,
  };
}

/** One report as GET /reports/{id} answers. */
export function reportBody(
  body: Record<string, unknown> = bodyOf(),
  deliveries: unknown[] = [],
): Record<string, unknown> {
  return { summary: summaryBody(), body, deliveries };
}

/** A schedule as the list answers it. */
export function scheduleBody(patch: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    schedule_id: SCHEDULE_ID,
    name: 'Daily shop',
    app_id: 3,
    app_name: 'shop',
    app_deleted: false,
    env: null,
    kind: 'daily',
    send_time: '08:00',
    weekday: 1,
    timezone: 'Asia/Seoul',
    channels: [{ channel_id: CHANNEL_ID, name: 'ops mail', type: 'email', available: true }],
    enabled: true,
    next_send_at: '2026-12-04T23:00:00Z',
    last_run_at: '2026-12-03T23:00:00Z',
    last_status: 'ok',
    last_report_id: REPORT_ID,
    last_delivery: { sent: 1 },
    updated_at: '2026-12-01T00:00:00Z',
    updated_by_name: 'olivia',
    ...patch,
  };
}

/** The applications list. */
export function appsBody(): Record<string, unknown>[] {
  return [
    {
      app_id: 3,
      name: 'shop',
      env: 'prod',
      group: null,
      apdex_t_ms: 500,
      instances_total: 2,
      instances_up: 2,
      kinds: null,
      created_at: '2026-01-01T00:00:00Z',
      last_seen_at: null,
      app_packages: [],
      recommended_rules_applied: true,
    },
  ];
}

/** The channels list. */
export function channelsBody(): Record<string, unknown>[] {
  return [
    {
      channel_id: CHANNEL_ID,
      name: 'ops mail',
      type: 'email',
      enabled: true,
      target_masked: 'o**@example.test',
      status: 'ok',
      allow_http: false,
      signing_keys: 0,
      created_at: '2026-01-01T00:00:00Z',
      updated_at: '2026-01-01T00:00:00Z',
      last_success_at: null,
      last_failure_at: null,
      consecutive_failures: 0,
    },
  ];
}
