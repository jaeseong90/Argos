// SPDX-License-Identifier: Apache-2.0
//
// The Database Monitoring area (ADR-0011 C-326, docs/26 chapter 2) end to end on the real stack:
// what the screen shows is what the API answers to the same question. The data is the stack's
// monitored PostgreSQL target (e2e/stack/seed/dbmTarget.ts, manifest `dbm`): a pgbench workload
// and one session holding a row lock in a transaction that never ends, blocking another.
//
// - T-E2E-dbarea-1: the area overview's status band and change band = GET /databases/dbm/fleet/
//   status of the page; the overview's databases line = the same answer, linking the worst status.
// - T-E2E-dbarea-2: live sessions: the seed's lock holder is a root blocker of the live answer, on
//   the screen in the same order with its blocked count, and opens its lock chain.
// - T-E2E-dbarea-3: the old tab links of one database (activity, blocking, plans) open the tabs that
//   replaced them; queries of every database = the queries answer with the busiest statement.
// - T-E2E-dbarea-4: 1366×768: the overview, live sessions and queries screens do not scroll
//   sideways; the side menu of the area lists them first and opens each.
// The data-driven items of the same screens are required/dbm-area.yaml (T-E2E-dbm-area-1 ..).
import { expect, test } from '../fixtures/stack';
import { expectShell } from '../fixtures/ui';
import { menuTo } from '../required/checks';
import {
  dbAreaLiveBlocker,
  dbAreaNoScroll,
  dbAreaOverviewLine,
  dbAreaQueries,
  dbAreaStatusBand,
  dbAreaTabLinks,
} from '../required/dbmAreaChecks';

const REQ = { type: 'req', description: 'C-326' };

test.describe('database monitoring area (ADR-0011 C-326)', () => {
  test(
    'T-E2E-dbarea-1 the status and change bands and the overview line are the fleet status answer',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      await dbAreaStatusBand({ page, seed, apiAs, role: 'viewer' });
      await dbAreaOverviewLine({ page, seed, apiAs, role: 'viewer' });
    },
  );

  test(
    'T-E2E-dbarea-2 live sessions show the seed lock holder as a root blocker of the live answer',
    { annotation: [REQ, { type: 'req', description: 'SEC-60' }] },
    async ({ page, seed, apiAs }) => {
      await dbAreaLiveBlocker({ page, seed, apiAs, role: 'viewer' });
    },
  );

  test(
    'T-E2E-dbarea-3 old tab links open their new tabs; queries of every database = the queries answer',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      await dbAreaTabLinks({ page, seed, apiAs, role: 'viewer' });
      await dbAreaQueries({ page, seed, apiAs, role: 'viewer' });
    },
  );

  test(
    'T-E2E-dbarea-4 1366×768 without sideways scroll; the area menu opens overview, live and queries',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      await dbAreaNoScroll({ page, seed, apiAs, role: 'viewer' });
      await page.goto('/databases');
      await expectShell(page);
      await menuTo(page, 'databases-live', '/databases/live');
      await expect(page.getByTestId('db-live-page')).toBeVisible();
      await menuTo(page, 'databases-queries', '/databases/queries');
      await expect(page.getByTestId('db-queries-page')).toBeVisible();
      await menuTo(page, 'databases', '/databases');
      await expect(page.getByTestId('databases-page')).toBeVisible();
    },
  );
});
