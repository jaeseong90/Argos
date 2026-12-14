// SPDX-License-Identifier: Apache-2.0
//
// Menu exposure by role (WO-39, docs/16 §7.10 permission matrix, docs/15 §3.1 and §11, SEC-49): for
// each seeded role the side menu holds exactly the screens of the expectation table below, written
// here from docs/16 §7.10 and docs/15 §3.3 and not read from src/routes/screens.ts (an independent
// oracle: a wrong permission in the registry fails here). Since ADR-0011 C-293 the menu is grouped
// by area (overview, APM, databases, infrastructure, logs, alerts, dashboards, administration);
// the table lists the screens of every area, and the areas themselves are checked in order. A
// hidden screen opened by its URL shows
// route-forbidden, and the server refuses a representative write of a higher role with 403 (the
// server enforces, the UI only hides). The write buttons of the administration screens follow the
// role too.
import { readFileSync } from 'node:fs';

import type { Page } from '@playwright/test';

import { expect, test } from '../fixtures/stack';
import { expectShell } from '../fixtures/ui';
import { ApiSession } from '../stack/api';
import type { Role, SeedManifest } from '../stack/manifest';
import { credentialFile } from '../stack/paths';

/**
 * Menu items every signed-in user sees (an application selected). About and the open-source
 * licences are in the account menu since UI review round 3 (checked below), not in the side menu.
 */
const VIEWER_MENU = [
  // The live console (ADR-0011 C-329 (1)): first item of the overview area, every role.
  'live',
  'overview',
  'dashboards',
  'explore',
  'compare',
  'alerts',
  'dashboard',
  'xlog',
  'active',
  'instances',
  'map',
  'services',
  'sql',
  'external',
  'errors',
  // docs/16 §7.10 read rows of every role: reports (ADR-0010 C-275), the logs screen (C-280 (10),
  // a query API), alert routing (C-274, read by viewers), maintenance windows (C-285 (2)),
  // incidents (C-285 (8)) and SLOs (C-285 (9)).
  'reports',
  'logs',
  'alert-routing',
  'alert-maintenance',
  'incidents',
  'slos',
  // ADR-0011 C-295 (5): the database list (entity visibility C-289 decides what it lists) and the
  // metrics explorer (C-295 (2)), query screens of every role.
  'databases',
  'metrics',
  // ADR-0011 C-326: the database area's screens over several databases (SEC-134: database
  // visibility decides what they list).
  'databases-live',
  'databases-queries',
  'databases-events',
  'databases-analysis',
  'databases-recommendations',
  // ADR-0011 C-307, C-327: the network area (device visibility decides what the screens list,
  // SEC-135): overview, devices, interfaces, topology, events, server rooms and performance.
  'network',
  'network-devices',
  'network-interfaces',
  'network-topology',
  'network-events',
  'network-facility',
  'network-performance',
  // docs/27 §4, ADR-0011 C-336, C-335: hosts (host agent, EC2) and Kafka/MSK clusters.
  'hosts',
  'kafka',
] as const;

/** Menu areas in order (ADR-0011 C-293; infrastructure opened with the network screens, C-307). */
const VIEWER_AREAS = [
  'overview',
  'apm',
  'databases',
  'infrastructure',
  'logs',
  'alerts',
  'dashboards',
] as const;
const STAFF_AREAS = [...VIEWER_AREAS, 'admin'] as const;

/** docs/16 §7.10: alert rules and channel choice, instance archive, read-only administration. */
const OPERATOR_MENU = [
  ...VIEWER_MENU,
  'alert-rules',
  'alert-channels',
  'admin-apps',
  'admin-instances',
] as const;

/** docs/16 §7.10: approval, tokens, configuration and kill switch, users, teams, audit, privacy. */
const ADMIN_MENU = [
  ...OPERATOR_MENU,
  'admin-pending',
  // Integrations: database monitoring targets (ADR-0011 C-295 (4)), AWS accounts, Kafka clusters
  // and host agents (C-333~C-336): administrators only.
  'admin-integrations',
  // Network devices, credentials, discovery and trap settings (ADR-0011 C-307): administrators only.
  'admin-network',
  'admin-tokens',
  'admin-config',
  'admin-users',
  // docs/16 §7.10: creating and changing teams, members and their services (ADR-0010 C-284 (1)).
  'admin-teams',
  'admin-audit',
  'admin-privacy',
] as const;

/** The URL of each screen a role may lack (global screens). */
const SCREEN_PATHS: Readonly<Record<string, string>> = {
  'alert-rules': '/alerts/rules',
  'alert-channels': '/alerts/channels',
  'admin-apps': '/admin/apps',
  'admin-pending': '/admin/pending',
  'admin-instances': '/admin/instances',
  'admin-integrations': '/admin/integrations',
  'admin-network': '/admin/network',
  'admin-tokens': '/admin/tokens',
  'admin-config': '/admin/config',
  'admin-users': '/admin/users',
  'admin-teams': '/admin/teams',
  'admin-audit': '/admin/audit',
  'admin-privacy': '/admin/privacy',
};

const EXPECTED: Readonly<Record<Role, readonly string[]>> = {
  viewer: VIEWER_MENU,
  operator: OPERATOR_MENU,
  admin: ADMIN_MENU,
};

const EXPECTED_AREAS: Readonly<Record<Role, readonly string[]>> = {
  viewer: VIEWER_AREAS,
  operator: STAFF_AREAS,
  admin: STAFF_AREAS,
};

/** A representative write per minimum role (docs/16 §7.10 rows) and its request. */
interface Write {
  readonly minimum: Role;
  readonly what: string;
  readonly method: string;
  readonly path: (seed: SeedManifest) => string;
  readonly body?: unknown;
}

const WRITES: readonly Write[] = [
  {
    minimum: 'operator',
    what: 'instance archive',
    method: 'POST',
    path: (seed) =>
      `/instances/${String(seed.apps.find((a) => a.app_id === seed.primary_app_id)?.instances[0]?.instance_id ?? 1)}/archive`,
  },
  {
    minimum: 'admin',
    what: 'application create',
    method: 'POST',
    path: () => '/apps',
    body: { name: 'wo39-roles-forbidden', env: 'e2e' },
  },
  {
    minimum: 'admin',
    what: 'agent token issue',
    method: 'POST',
    path: (seed) => `/admin/apps/${String(seed.traffic.app_id)}/tokens`,
    body: { expires_in_days: 1 },
  },
  {
    minimum: 'admin',
    what: 'kill switch',
    method: 'POST',
    path: (seed) => `/admin/apps/${String(seed.traffic.app_id)}/kill-switch`,
    body: { enabled: false, instance_ids: [], reason: 'WO-39 roles: must be refused' },
  },
  {
    minimum: 'admin',
    what: 'user create',
    method: 'POST',
    path: () => '/admin/users',
    body: { username: 'wo39-roles-forbidden', roles: ['viewer'], must_change_password: true },
  },
];

const RANK: Readonly<Record<Role, number>> = { viewer: 0, operator: 1, admin: 2 };

async function menuIds(page: Page): Promise<string[]> {
  const ids = await page
    .getByTestId('side-menu')
    .locator('a[data-testid^="side-menu-"]')
    .evaluateAll((links) =>
      links.map((l) => (l.getAttribute('data-testid') ?? '').slice('side-menu-'.length)),
    );
  return ids.sort();
}

async function menuAreas(page: Page): Promise<string[]> {
  return page
    .getByTestId('side-menu')
    .locator('.side-menu__group')
    .evaluateAll((groups) => groups.map((g) => g.getAttribute('data-area') ?? ''));
}

const CASES: readonly [number, Role][] = [
  [1, 'viewer'],
  [2, 'operator'],
  [3, 'admin'],
];

for (const [n, role] of CASES) {
  test.describe(`role ${role}`, () => {
    test.use({ role });

    test(
      `T-E2E-roles-${String(n)} ${role}: the side menu = the docs/16 §7.10 table, hidden screens refuse their URL, higher writes answer 403, write buttons follow the role`,
      {
        tag: '@security',
        annotation: [
          { type: 'req', description: 'SEC-49' },
          { type: 'req', description: 'F-S05' },
          { type: 'req', description: 'F-U10' },
        ],
      },
      async ({ page, seed }) => {
        test.setTimeout(120_000);
        await page.goto(`/apps/${String(seed.primary_app_id)}/dashboard`);
        await expectShell(page);
        expect(await menuIds(page), `menu of ${role}`).toEqual([...EXPECTED[role]].sort());
        expect(await menuAreas(page), `menu areas of ${role}`).toEqual([...EXPECTED_AREAS[role]]);
        // About and the licences: in the account menu for every role.
        await page.getByTestId('account-menu').click();
        await expect(page.getByTestId('account-menu-about')).toBeVisible();
        await expect(page.getByTestId('account-menu-licenses')).toBeVisible();
        await page.keyboard.press('Escape');
        // Every screen of a higher role refuses its URL (the menu hid it).
        for (const [id, path] of Object.entries(SCREEN_PATHS)) {
          if (EXPECTED[role].includes(id)) {
            continue;
          }
          await page.goto(path);
          await expect(page.getByTestId('route-forbidden'), path).toBeVisible();
        }
        // The server refuses the writes of a higher role (403), whatever the UI shows.
        const api = new ApiSession(seed.stack_url);
        await api.login(seed.users[role], readFileSync(credentialFile(seed.run_id, role), 'utf8'));
        for (const write of WRITES) {
          if (RANK[role] >= RANK[write.minimum]) {
            continue;
          }
          const response = await api.request(write.method, write.path(seed), {
            body: write.body,
            expect: [403],
          });
          expect(response.status, write.what).toBe(403);
        }
        await api.logout();
        // Write buttons of the administration screens.
        if (role === 'viewer') {
          return;
        }
        await page.goto('/admin/apps');
        await expect(page.getByTestId('admin-apps')).toHaveAttribute(
          'data-state',
          /^(ready|empty)$/,
          {
            timeout: 30_000,
          },
        );
        await expect(page.getByTestId('admin-app-new')).toHaveCount(role === 'admin' ? 1 : 0);
        await expect(page.getByTestId('admin-apps-read-only')).toHaveCount(
          role === 'admin' ? 0 : 1,
        );
        // Edit and delete are in the row's "⋯" menu (with the install guide for everyone),
        // offered to administrators only.
        await page.getByTestId('admin-apps').getByTestId('row-actions-more').first().click();
        const appMenu = page.getByTestId('row-actions-menu');
        await expect(appMenu.getByTestId('admin-app-install')).toBeVisible();
        await expect(appMenu.getByTestId('admin-app-edit')).toHaveCount(role === 'admin' ? 1 : 0);
        await expect(appMenu.getByTestId('admin-app-delete')).toHaveCount(role === 'admin' ? 1 : 0);
        await page.keyboard.press('Escape');
        await expect(appMenu).toHaveCount(0);
        await page.goto(`/admin/instances?app=${String(seed.primary_app_id)}`);
        await expect(page.getByTestId('admin-instances')).toHaveAttribute(
          'data-state',
          /^(ready|empty)$/,
          {
            timeout: 30_000,
          },
        );
        // Seed instances have no session: archivable by operators and administrators (the
        // first row's "⋯" menu).
        await page.getByTestId('admin-instances').getByTestId('row-actions-more').first().click();
        const archive = page.getByTestId('row-actions-menu').getByTestId('admin-instance-archive');
        await expect(archive).toBeVisible();
        await expect(archive).toBeEnabled();
        await page.keyboard.press('Escape');
        if (role === 'admin') {
          await page.goto(`/admin/tokens?app=${String(seed.traffic.app_id)}`);
          await expect(page.getByTestId('admin-token-issue')).toBeVisible();
          await page.goto(`/admin/config?app=${String(seed.traffic.app_id)}`);
          await expect(page.getByTestId('admin-config')).toHaveAttribute(
            'data-state',
            /^(ready|empty)$/,
            {
              timeout: 30_000,
            },
          );
        }
      },
    );
  });
}
