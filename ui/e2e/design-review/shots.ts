// SPDX-License-Identifier: Apache-2.0
//
// What the design review captures (ADR-0010 C-283 (2)): every route of e2e/specs/routes.ts with the
// example world's ids, the main tabs and drawers, and empty and error variants of a few screens.
// `lane` names the design round lane that owns the screen (docs/design/readability-audit.md).
import type { Page } from '@playwright/test';

import { TRACE_ID, TX_ID } from './mock/apm';
import type { Scenario } from './mock/router';
import { bigId, ERRORS, HOSTS, iso, NOW, PRIMARY, SERVICES, SQLS } from './mock/world';

export type Lane = 'ANALYSIS' | 'STATS' | 'OPS';

export interface Shot {
  /** File name stem and filter key (DR_SHOTS). */
  readonly id: string;
  /** The route pattern of e2e/specs/routes.ts this shot shows. */
  readonly route: string;
  readonly path: string;
  readonly lane: Lane;
  readonly scenario?: Scenario;
  /** Steps after the page settled (open a tab, a drawer, a menu). */
  readonly act?: (page: Page) => Promise<void>;
}

const APP = String(PRIMARY.id);
const INSTANCE = String(PRIMARY.instances[2]?.id ?? 103);
const TX_TS = encodeURIComponent(iso(NOW - 7 * 60_000));

async function click(page: Page, selector: string): Promise<void> {
  const target = page.locator(selector).first();
  await target.waitFor({ state: 'visible', timeout: 5_000 });
  await target.click();
}

export const SHOTS: readonly Shot[] = [
  // Shell, sign-in and setup (OPS)
  { id: 'login', route: '/login', path: '/login', lane: 'OPS', scenario: { signedIn: false } },
  {
    id: 'setup-closed',
    route: '/setup',
    path: '/setup',
    lane: 'OPS',
    scenario: { signedIn: false },
  },
  {
    id: 'setup-wizard',
    route: '/setup',
    path: '/setup',
    lane: 'OPS',
    scenario: { signedIn: false, needsSetup: true },
  },
  { id: 'account', route: '/account', path: '/account', lane: 'OPS' },

  // Analysis
  { id: 'overview', route: '/overview', path: '/overview', lane: 'ANALYSIS' },
  {
    id: 'overview-table-30',
    route: '/overview',
    path: '/overview',
    lane: 'ANALYSIS',
    scenario: { overviewApps: 30 },
  },
  {
    id: 'overview-empty',
    route: '/overview',
    path: '/overview',
    lane: 'ANALYSIS',
    scenario: { empty: [/^GET \/api\/v1\/overview$/] },
  },
  { id: 'dashboards', route: '/dashboards', path: '/dashboards', lane: 'ANALYSIS' },
  {
    id: 'custom-dashboard',
    route: '/dashboards/:dashboardId',
    path: '/dashboards/d4a50000-0000-4000-8000-000000000001',
    lane: 'ANALYSIS',
  },
  { id: 'global-map', route: '/map', path: '/map', lane: 'ANALYSIS' },
  {
    id: 'app-dashboard',
    route: '/apps/:appId/dashboard',
    path: `/apps/${APP}/dashboard`,
    lane: 'ANALYSIS',
  },
  {
    id: 'app-dashboard-error',
    route: '/apps/:appId/dashboard',
    path: `/apps/${APP}/dashboard`,
    lane: 'ANALYSIS',
    scenario: { error: [/\/dashboard$/] },
  },
  { id: 'xlog', route: '/apps/:appId/xlog', path: `/apps/${APP}/xlog`, lane: 'ANALYSIS' },
  {
    id: 'transaction',
    route: '/apps/:appId/transactions/:txId',
    path: `/apps/${APP}/transactions/${TX_ID}?ts=${TX_TS}`,
    lane: 'ANALYSIS',
  },
  {
    id: 'transaction-tree',
    route: '/apps/:appId/transactions/:txId',
    path: `/apps/${APP}/transactions/${TX_ID}?ts=${TX_TS}&tab=tree`,
    lane: 'ANALYSIS',
  },
  {
    id: 'transaction-sql',
    route: '/apps/:appId/transactions/:txId',
    path: `/apps/${APP}/transactions/${TX_ID}?ts=${TX_TS}&tab=sql`,
    lane: 'ANALYSIS',
  },
  {
    id: 'transaction-error',
    route: '/apps/:appId/transactions/:txId',
    path: `/apps/${APP}/transactions/${TX_ID}?ts=${TX_TS}&tab=error`,
    lane: 'ANALYSIS',
  },
  {
    id: 'transaction-headers',
    route: '/apps/:appId/transactions/:txId',
    path: `/apps/${APP}/transactions/${TX_ID}?ts=${TX_TS}&tab=headers`,
    lane: 'ANALYSIS',
  },
  {
    id: 'transaction-logs',
    route: '/apps/:appId/transactions/:txId',
    path: `/apps/${APP}/transactions/${TX_ID}?ts=${TX_TS}&tab=logs`,
    lane: 'ANALYSIS',
  },
  {
    id: 'trace',
    route: '/traces/:traceId',
    path: `/traces/${TRACE_ID}?ts=${TX_TS}`,
    lane: 'ANALYSIS',
  },
  { id: 'active', route: '/apps/:appId/active', path: `/apps/${APP}/active`, lane: 'ANALYSIS' },
  { id: 'app-map', route: '/apps/:appId/map', path: `/apps/${APP}/map`, lane: 'ANALYSIS' },
  { id: 'explore', route: '/apps/:appId/explore', path: `/apps/${APP}/explore`, lane: 'ANALYSIS' },
  { id: 'compare', route: '/apps/:appId/compare', path: `/apps/${APP}/compare`, lane: 'ANALYSIS' },

  // Statistics, logs, alerts, reports, search
  {
    id: 'stats-services',
    route: '/apps/:appId/stats/services',
    path: `/apps/${APP}/stats/services`,
    lane: 'STATS',
  },
  {
    id: 'stats-service-hub',
    route: '/apps/:appId/stats/services/:serviceId',
    path: `/apps/${APP}/stats/services/${SERVICES[1]?.id ?? '1'}`,
    lane: 'STATS',
  },
  {
    id: 'stats-sql',
    route: '/apps/:appId/stats/sql',
    path: `/apps/${APP}/stats/sql`,
    lane: 'STATS',
  },
  {
    id: 'stats-sql-empty',
    route: '/apps/:appId/stats/sql',
    path: `/apps/${APP}/stats/sql`,
    lane: 'STATS',
    scenario: { empty: [/\/sql\/stats$/] },
  },
  {
    id: 'stats-sql-detail',
    route: '/apps/:appId/stats/sql/:sqlId',
    path: `/apps/${APP}/stats/sql/${SQLS[0]?.id ?? '1'}`,
    lane: 'STATS',
  },
  {
    id: 'stats-external',
    route: '/apps/:appId/stats/external',
    path: `/apps/${APP}/stats/external`,
    lane: 'STATS',
  },
  {
    id: 'stats-external-detail',
    route: '/apps/:appId/stats/external/:hostId',
    path: `/apps/${APP}/stats/external/${HOSTS[0]?.id ?? '1'}`,
    lane: 'STATS',
  },
  {
    id: 'stats-errors',
    route: '/apps/:appId/stats/errors',
    path: `/apps/${APP}/stats/errors`,
    lane: 'STATS',
  },
  {
    id: 'stats-errors-error',
    route: '/apps/:appId/stats/errors',
    path: `/apps/${APP}/stats/errors`,
    lane: 'STATS',
    scenario: { error: [/\/errors\/groups$/] },
  },
  {
    id: 'stats-error-detail',
    route: '/apps/:appId/stats/errors/:groupId',
    path: `/apps/${APP}/stats/errors/${ERRORS[1]?.id ?? bigId(302)}`,
    lane: 'STATS',
  },
  { id: 'logs', route: '/apps/:appId/logs', path: `/apps/${APP}/logs`, lane: 'STATS' },
  {
    id: 'logs-empty',
    route: '/apps/:appId/logs',
    path: `/apps/${APP}/logs`,
    lane: 'STATS',
    scenario: { empty: [/\/logs\/(search|loggers)$/] },
  },
  { id: 'alerts', route: '/alerts', path: '/alerts', lane: 'STATS' },
  { id: 'alerts-stats', route: '/alerts', path: '/alerts?tab=stats', lane: 'STATS' },
  { id: 'alert-rules', route: '/alerts/rules', path: '/alerts/rules', lane: 'STATS' },
  { id: 'alert-rule-new', route: '/alerts/rules/new', path: '/alerts/rules/new', lane: 'STATS' },
  {
    id: 'alert-rule-edit',
    route: '/alerts/rules/:ruleId',
    path: '/alerts/rules/9c4d0000-0000-4000-8000-000000000002',
    lane: 'STATS',
  },
  { id: 'alert-routing', route: '/alerts/routing', path: '/alerts/routing', lane: 'STATS' },
  { id: 'alert-channels', route: '/alerts/channels', path: '/alerts/channels', lane: 'STATS' },
  { id: 'reports', route: '/reports', path: '/reports', lane: 'STATS' },
  { id: 'reports-schedules', route: '/reports', path: '/reports?tab=schedules', lane: 'STATS' },
  {
    id: 'report',
    route: '/reports/:reportId',
    path: '/reports/5b0a0001-0000-4000-8000-000000000000',
    lane: 'STATS',
  },
  { id: 'search', route: '/search', path: '/search?q=orders', lane: 'STATS' },
  {
    id: 'search-empty',
    route: '/search',
    path: '/search?q=nothing-matches-this',
    lane: 'STATS',
    scenario: { empty: [/\/search$/] },
  },

  // Instances and administration
  { id: 'instances', route: '/apps/:appId/instances', path: `/apps/${APP}/instances`, lane: 'OPS' },
  {
    id: 'instance-metrics',
    route: '/apps/:appId/instances/:instanceId',
    path: `/apps/${APP}/instances/${INSTANCE}`,
    lane: 'OPS',
  },
  {
    id: 'instance-env',
    route: '/apps/:appId/instances/:instanceId',
    path: `/apps/${APP}/instances/${INSTANCE}?tab=env`,
    lane: 'OPS',
  },
  {
    id: 'instance-commands',
    route: '/apps/:appId/instances/:instanceId',
    path: `/apps/${APP}/instances/${INSTANCE}?tab=commands`,
    lane: 'OPS',
  },
  {
    id: 'instance-dumps',
    route: '/apps/:appId/instances/:instanceId',
    path: `/apps/${APP}/instances/${INSTANCE}?tab=dumps`,
    lane: 'OPS',
  },
  {
    id: 'instance-profiling',
    route: '/apps/:appId/instances/:instanceId',
    path: `/apps/${APP}/instances/${INSTANCE}?tab=profiling`,
    lane: 'OPS',
  },
  {
    id: 'instance-crashes',
    route: '/apps/:appId/instances/:instanceId',
    path: `/apps/${APP}/instances/${INSTANCE}?tab=crashes`,
    lane: 'OPS',
  },
  { id: 'admin-apps', route: '/admin/apps', path: '/admin/apps', lane: 'OPS' },
  { id: 'admin-pending', route: '/admin/pending', path: '/admin/pending', lane: 'OPS' },
  { id: 'admin-instances', route: '/admin/instances', path: '/admin/instances', lane: 'OPS' },
  {
    id: 'admin-instances-collection',
    route: '/admin/instances',
    path: `/admin/instances?tab=collection&app=${APP}`,
    lane: 'OPS',
  },
  { id: 'admin-tokens', route: '/admin/tokens', path: '/admin/tokens', lane: 'OPS' },
  { id: 'admin-config', route: '/admin/config', path: '/admin/config', lane: 'OPS' },
  { id: 'admin-users', route: '/admin/users', path: '/admin/users', lane: 'OPS' },
  { id: 'admin-audit', route: '/admin/audit', path: '/admin/audit', lane: 'OPS' },
  { id: 'admin-privacy', route: '/admin/privacy', path: '/admin/privacy', lane: 'OPS' },
  { id: 'admin-licenses', route: '/admin/licenses', path: '/admin/licenses', lane: 'OPS' },
  { id: 'admin-about', route: '/admin/about', path: '/admin/about', lane: 'OPS' },
];

/** Shots that open something after loading (drawers, menus), kept apart for clarity. */
export const INTERACTIVE_SHOTS: readonly Shot[] = [
  {
    id: 'instance-dump-viewer',
    route: '/apps/:appId/instances/:instanceId',
    path: `/apps/${APP}/instances/${INSTANCE}?tab=dumps`,
    lane: 'OPS',
    act: (page) => click(page, '[data-testid^="dumps-item-"][data-readable="true"]'),
  },
  {
    id: 'instance-crash-detail',
    route: '/apps/:appId/instances/:instanceId',
    path: `/apps/${APP}/instances/${INSTANCE}?tab=crashes`,
    lane: 'OPS',
    act: (page) => click(page, '[data-testid^="crash-row-"]'),
  },
  {
    id: 'shell-user-menu',
    route: '/overview',
    path: '/overview',
    lane: 'OPS',
    act: (page) => click(page, '.account-menu__trigger'),
  },
];

/** The full value of a clipped SQL statement (truncation peek, C-283 (3)). */
export const PEEK_SHOTS: readonly Shot[] = [
  {
    id: 'peek-sql',
    route: '/apps/:appId/stats/sql',
    path: `/apps/${APP}/stats/sql`,
    lane: 'STATS',
    act: async (page) => {
      const clipped = page.locator('.data-table__body .safe-text').first();
      await clipped.scrollIntoViewIfNeeded();
      await clipped.hover();
      await page.waitForTimeout(700);
    },
  },
];

export const ALL_SHOTS: readonly Shot[] = [...SHOTS, ...INTERACTIVE_SHOTS, ...PEEK_SHOTS];
