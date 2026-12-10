// SPDX-License-Identifier: Apache-2.0
//
// The Database area's analysis screens (ADR-0011 C-326, docs/26 §2.1.4 to §2.1.6, §2.2, §2.3) end
// to end on the real stack: what the screen shows is what the API answers to the same question.
// The data is the stack's monitored PostgreSQL target (e2e/stack/seed/dbmTarget.ts, manifest
// `dbm`): a pgbench workload and one session holding a row lock in a transaction that never ends,
// blocking another.
//
// - T-E2E-dbanalysis-1: changes = GET /databases/dbm/fleet/events of the page (rows and density),
//   a type asks the server for that type only; recommendations = the stored recommendations answer.
// - T-E2E-dbanalysis-2: the day summary = the day answer (hour sums, peak, the peak hour's top
//   queries); compare = the compare answer against a week earlier; plan changes = their answer.
// - T-E2E-dbanalysis-3: one database: the seed's blocked minutes from the blocking answer open their
//   most blocked snapshot; recommendations open and all; the busy statement's blocking history.
// - T-E2E-dbanalysis-4: 1366×768: the three screens do not scroll sideways; the area menu opens
//   them.
// The data-driven items of the same screens are rows of required/dbm-area.yaml (2.1-7 ..).
import { expect, test } from '../fixtures/stack';
import { expectShell } from '../fixtures/ui';
import { menuTo } from '../required/checks';
import {
  dbAnalysisBlockedMinutes,
  dbAnalysisCompare,
  dbAnalysisDay,
  dbAnalysisDbRecommendations,
  dbAnalysisEvents,
  dbAnalysisNoScroll,
  dbAnalysisPlans,
  dbAnalysisQueryBlocking,
  dbAnalysisRecommendations,
} from '../required/dbmAnalysisChecks';

const REQ = { type: 'req', description: 'C-326' };

test.describe('database area analysis (ADR-0011 C-326)', () => {
  test(
    'T-E2E-dbanalysis-1 changes and recommendations are the events and stored recommendations answers',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      await dbAnalysisEvents({ page, seed, apiAs, role: 'viewer' });
      await dbAnalysisRecommendations({ page, seed, apiAs, role: 'viewer' });
    },
  );

  test(
    'T-E2E-dbanalysis-2 day summary, period compare and plan changes are their answers',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      await dbAnalysisDay({ page, seed, apiAs, role: 'viewer' });
      await dbAnalysisCompare({ page, seed, apiAs, role: 'viewer' });
      await dbAnalysisPlans({ page, seed, apiAs, role: 'viewer' });
    },
  );

  test(
    'T-E2E-dbanalysis-3 one database: blocked minutes, stored recommendations, a query blocking history',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      await dbAnalysisBlockedMinutes({ page, seed, apiAs, role: 'viewer' });
      await dbAnalysisDbRecommendations({ page, seed, apiAs, role: 'viewer' });
      await dbAnalysisQueryBlocking({ page, seed, apiAs, role: 'viewer' });
    },
  );

  test(
    'T-E2E-dbanalysis-4 1366×768 without sideways scroll; the area menu opens changes, analysis, recommendations',
    { annotation: [REQ] },
    async ({ page, seed, apiAs }) => {
      await dbAnalysisNoScroll({ page, seed, apiAs, role: 'viewer' });
      await page.goto('/databases');
      await expectShell(page);
      await menuTo(page, 'databases-events', '/databases/events');
      await expect(page.getByTestId('db-events-page')).toBeVisible();
      await menuTo(page, 'databases-analysis', '/databases/analysis');
      await expect(page.getByTestId('db-analysis-page')).toBeVisible();
      await menuTo(page, 'databases-recommendations', '/databases/recommendations');
      await expect(page.getByTestId('db-recs-page')).toBeVisible();
    },
  );
});
