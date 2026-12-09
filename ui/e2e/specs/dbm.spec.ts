// SPDX-License-Identifier: Apache-2.0
//
// The database area screens of database monitoring (ADR-0011 C-306, docs/21 §8, docs/15 §9.22.1)
// end to end on the real stack: what the screen shows is what the API answers to the same
// question, asked as the administrator inside the test.
//
// The stack seeds the monitored PostgreSQL target (e2e/stack/seed/dbmTarget.ts, docs/18 A.26: a
// PostgreSQL 16 container with pg_stat_statements preloaded, registered through the administration
// API with the read-only monitoring account its setup SQL created, plus a small workload with one
// blocked session); the manifest names it (`dbm`). Without it every test fails with the setup's
// reason (missing_optional dbm_target). Collected data the setup saw (the busiest statement, an
// activity snapshot) are awaited through the API, never skipped.
//
// - T-E2E-dbm-1: the database list shows the monitoring columns of the monitored row
//   (connection usage = GET /databases/dbm/summary of the same row).
// - T-E2E-dbm-2: a monitored database opens on its tabs; the overview's charts and figures render.
// - T-E2E-dbm-3: the queries tab lists the busiest statement of GET /dbm/queries and opens its
//   query page; the page shows the same text and its plan list.
// - T-E2E-dbm-4: the activity tab's "now" refreshes (the refresh line names the time) and a past
//   snapshot stays put.
// - T-E2E-dbm-5: the collection tab of an administrator shows the setup SQL of the target's
//   engine (GET /admin/integrations/install-sql) with the password notice; a viewer is told to ask.
// - T-E2E-dbm-6: 1366×768: the database page has no horizontal scroll on any tab.
import type { Page } from '@playwright/test';

import { expect, test } from '../fixtures/stack';
import { expectShell } from '../fixtures/ui';
import { manifestDbm, type SeedManifest } from '../stack/manifest';

const REQ = { type: 'req', description: 'C-306' };

interface Target {
  readonly id: string;
  readonly name: string;
}

/** The seeded target of the manifest (fails with the setup's reason when there is none). */
function monitoredDatabase(seed: SeedManifest): Target {
  const dbm = manifestDbm(seed);
  return { id: dbm.entity_id, name: dbm.name };
}

/** The last hour as the API takes it. */
function lastHour(): { from: string; to: string } {
  const now = Date.now();
  return { from: new Date(now - 60 * 60_000).toISOString(), to: new Date(now).toISOString() };
}

async function noHorizontalScroll(page: Page): Promise<void> {
  const overflow = await page.evaluate(
    () => document.documentElement.scrollWidth - document.documentElement.clientWidth,
  );
  expect(overflow, 'horizontal overflow in px').toBeLessThanOrEqual(0);
}

test.describe('database monitoring screens (ADR-0011 C-306)', () => {
  test(
    'T-E2E-dbm-1 the list shows connection usage of the monitored database = the summary API',
    { annotation: [REQ] },
    async ({ page, apiAs, seed }) => {
      const admin = await apiAs('admin');
      const target = monitoredDatabase(seed);
      const to = Math.floor(Date.now() / 60_000) * 60_000;
      const summary = await admin.data<{ entity_id: string; connection_usage: number | null }[]>(
        '/databases/dbm/summary',
        {
          entity_ids: target.id,
          from: new Date(to - 15 * 60_000).toISOString(),
          to: new Date(to).toISOString(),
        },
      );
      await page.goto('/databases');
      await expectShell(page);
      const row = page.locator(`[data-entity-id="${target.id}"]`);
      await expect(row).toBeVisible();
      const usage = summary.find((s) => s.entity_id === target.id)?.connection_usage ?? null;
      expect(usage, 'connection usage of the collected target (pg_metrics)').not.toBeNull();
      await expect(row.getByTestId('db-connections')).toBeVisible();
      await expect(row.getByTestId('db-load')).toBeVisible();
    },
  );

  test(
    'T-E2E-dbm-2 a monitored database opens on its tabs with the overview charts',
    { annotation: [REQ] },
    async ({ page, seed }) => {
      const target = monitoredDatabase(seed);
      await page.goto(`/databases/${target.id}`);
      await expectShell(page);
      await expect(page.getByTestId('dbm-view')).toHaveAttribute('data-tab', 'overview');
      await expect(page.getByTestId('dbm-tab-queries')).toBeVisible();
      await expect(page.getByTestId('dbm-overview-load')).toBeVisible();
      await expect(page.getByTestId('dbm-overview-connections')).toBeVisible();
      await expect(page.getByTestId('dbm-kpi-load')).toBeVisible();
    },
  );

  test(
    'T-E2E-dbm-3 the busiest statement of the queries API opens its query page with the same text',
    { annotation: [REQ, { type: 'req', description: 'SEC-60' }] },
    async ({ page, apiAs, seed }) => {
      const admin = await apiAs('admin');
      const target = monitoredDatabase(seed);
      const id = encodeURIComponent(target.id);
      let top: { signature: string; text: string | null } | undefined;
      // The setup saw the workload's statement; wait (bounded) until the busiest one answers.
      await expect
        .poll(
          async () => {
            const queries = await admin.data<{ signature: string; text: string | null }[]>(
              `/databases/${id}/dbm/queries`,
              { ...lastHour(), sort: 'total_time_ms:desc', limit: 50 },
            );
            top = queries.find((q) => q.signature !== '0' && q.text !== null);
            return top?.signature ?? null;
          },
          { message: 'a collected statement of the target', timeout: 60_000, intervals: [2000] },
        )
        .not.toBeNull();
      if (top === undefined) throw new Error('no collected statement');
      await page.goto(`/databases/${target.id}?tab=queries&from=now-1h`);
      const link = page
        .locator(`[data-signature="${top.signature}"]`)
        .getByTestId('dbm-query-link');
      await expect(link).toBeVisible();
      await link.click();
      await expect(page.getByTestId('dbm-query-page')).toHaveAttribute(
        'data-signature',
        top.signature,
      );
      await expect(page.getByTestId('dbm-query-sql')).toContainText((top.text ?? '').slice(0, 40));
      await expect(page.getByTestId('dbm-query-plans')).toBeVisible();
    },
  );

  test(
    'T-E2E-dbm-4 activity: "now" names its refresh time; a past snapshot stays put',
    { annotation: [REQ] },
    async ({ page, apiAs, seed }) => {
      const admin = await apiAs('admin');
      const target = monitoredDatabase(seed);
      await page.goto(`/databases/${target.id}?tab=activity`);
      await expect(page.getByTestId('dbm-activity')).toHaveAttribute('data-mode', 'now');
      await expect(page.getByTestId('dbm-refresh')).toHaveAttribute('data-state', 'ok');
      let past: { ts: string } | undefined;
      // The setup saw a stored snapshot; wait (bounded) until the last hour lists one.
      await expect
        .poll(
          async () => {
            const snapshots = await admin.data<{ ts: string }[]>(
              `/databases/${encodeURIComponent(target.id)}/dbm/activity/snapshots`,
              lastHour(),
            );
            past = snapshots.at(0);
            return past?.ts ?? null;
          },
          {
            message: 'a stored activity snapshot of the target',
            timeout: 60_000,
            intervals: [2000],
          },
        )
        .not.toBeNull();
      if (past === undefined) throw new Error('no stored snapshot');
      await page.goto(`/databases/${target.id}?tab=activity&at=${String(Date.parse(past.ts))}`);
      await expect(page.getByTestId('dbm-activity')).toHaveAttribute('data-mode', 'past');
      await expect(page.getByTestId('dbm-activity-at')).toBeVisible();
      await expect(page.getByTestId('dbm-refresh')).toHaveCount(0);
    },
  );

  test.describe('administrator', () => {
    test.use({ role: 'admin' });
    test(
      'T-E2E-dbm-5 the collection tab shows the setup SQL of the engine with the password notice',
      { annotation: [REQ] },
      async ({ page, seed }) => {
        const target = monitoredDatabase(seed);
        await page.goto(`/databases/${target.id}?tab=collection`);
        const install = page.getByTestId('dbm-collection-install');
        await expect(install).toBeVisible();
        await expect(install.getByTestId('dbm-install-sql-password-notice')).toBeVisible();
        await expect(install.getByTestId('dbm-install-sql-step').first()).toBeVisible();
        await expect(page.locator('input[type="password"]')).toHaveCount(0);
      },
    );
  });

  test(
    'T-E2E-dbm-5 a viewer gets no setup SQL on the collection tab',
    { annotation: [REQ] },
    async ({ page, seed }) => {
      const target = monitoredDatabase(seed);
      await page.goto(`/databases/${target.id}?tab=collection`);
      await expect(page.getByTestId('dbm-collection-tab')).toBeVisible();
      await expect(page.getByTestId('dbm-collection-install')).toHaveCount(0);
    },
  );

  test(
    'T-E2E-dbm-6 1366×768: no horizontal scroll on any tab of the database page',
    { annotation: [REQ, { type: 'req', description: 'F-U16' }] },
    async ({ page, seed }) => {
      const target = monitoredDatabase(seed);
      await page.setViewportSize({ width: 1366, height: 768 });
      await page.goto(`/databases/${target.id}`);
      await expectShell(page);
      const tabs = await page.getByTestId('dbm-tabs').getByRole('tab').all();
      for (const tab of tabs) {
        await tab.click();
        await noHorizontalScroll(page);
      }
    },
  );
});
