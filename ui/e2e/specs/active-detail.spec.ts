// SPDX-License-Identifier: Apache-2.0
//
// Running SQL and the profile so far with a real agent (docs/15 §9.6, JENNIFER P0 (5), ADR-0011
// C-319): shop-boot3 with the stack's agent (host JVM, its own instance name) runs a 30-second
// query; the running SQL view shows its step time and database, the opened row the SQL, and an
// operator's "Profile so far" brings back the agent's approximate copy with the running SQL step.
// The real-agent tests skip inside e2e:docker (no JVM there).
import { t } from '../fixtures/i18n';
import { apiAs, expect, test } from '../fixtures/stack';
import { shopProblem, startShop } from '../stack/liveShop';
import { retireInstancesNamed } from '../stack/retire';
import { stopProcess } from '../stack/seed/traffic';
import { httpGet } from '../stack/wait';

const REQ = [
  { type: 'req', description: 'F-U04' },
  { type: 'req', description: 'C-319' },
];
const INSTANCE = 'e2e-shop-active-detail';
const SLOW_SQL = '/api/slow?ms=30000&sql=1';

test.describe('active detail with a real agent (C-319)', () => {
  test.use({ role: 'operator' });

  test(
    'T-E2E-active-detail-1 T-E2E-active-detail-2 T-E2E-active-detail-3 running SQL view, opened row and profile so far',
    { annotation: REQ },
    async ({ page, session, seed }, testInfo) => {
      testInfo.setTimeout(240_000);
      const problem = shopProblem(session.run_id);
      test.skip(problem !== null, problem ?? '');
      const shop = await startShop(session.run_id, {
        instance: INSTANCE,
        logFile: 'active-detail-shop-boot3.log',
      });
      const appId = seed.traffic.app_id;
      const slow = httpGet(`${shop.url}${SLOW_SQL}`, {}, 60_000).catch((error: unknown) => error);
      try {
        await page.goto(`/apps/${String(appId)}/active?kind=ALL&view=sql`);
        await expect(page.getByTestId('active-view-sql')).toHaveAttribute('aria-checked', 'true');
        // T-E2E-active-detail-1: the running SQL row with its step time and database.
        // The shop's sleeping query (other live instances of the app may run SQL too).
        const statement = page
          .locator('[data-testid^="active-cell-statement-"]')
          .filter({ hasText: 'ARGOS_SLEEP_MS' });
        await expect(statement.first()).toBeVisible({ timeout: 60_000 });
        const testId = (await statement.first().getAttribute('data-testid')) ?? '';
        const txId = testId.replace('active-cell-statement-', '');
        const stepCell = page.getByTestId(`active-cell-step-elapsed-${txId}`);
        await expect(stepCell).toHaveAttribute('data-value', /^[1-9][0-9]*$/, { timeout: 15_000 });
        await expect(page.getByTestId(`active-cell-target-${txId}`)).toContainText(/h2/i);
        await expect(page.getByTestId(`active-cell-stage-${txId}`)).toHaveText(
          t('active:running.stage.exec'),
        );
        // T-E2E-active-detail-2: the opened row shows the SQL; the default mode sends no value.
        await page.getByTestId(`active-row-${txId}`).click();
        const panel = page.getByTestId('active-detail');
        await expect(panel.getByTestId('active-detail-sql')).toContainText('ARGOS_SLEEP_MS');
        await expect(panel.getByTestId('active-detail-mode')).toHaveText(
          t('active:detail.mode.masked'),
        );
        // T-E2E-active-detail-3: the operator's profile so far comes back with a running SQL step.
        await panel.getByTestId('active-action-profile').click();
        const modal = page.getByTestId('active-profile-modal');
        await expect(modal.getByTestId('active-profile')).toBeVisible({ timeout: 30_000 });
        await expect(modal.getByTestId('active-profile-approximate')).toBeVisible();
        await expect(
          modal.locator(
            '[data-testid^="active-profile-step-"][data-running="true"][data-type="SQL"]',
          ),
        ).toHaveCount(1);
      } finally {
        await stopProcess(shop.child);
        await slow;
        // C-241 (7): the stopped shop's instance never stays FIRING as instance_down.
        await retireInstancesNamed(await apiAs(session, seed, 'operator'), appId, [INSTANCE]);
      }
    },
  );
});
