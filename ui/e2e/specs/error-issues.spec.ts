// SPDX-License-Identifier: Apache-2.0
//
// Error issue status on the real stack (C-266, docs/15 §9.7, docs/14 §4.8):
//
//   - T-E2E-errors-issue-1: an operator resolves a seeded error group from the list with a version
//     and a note: PUT .../status, the group leaves the default list (open) and shows under
//     "Resolved" with its pill = GET errors/groups?status=resolved; the detail shows the panel and
//     the history with the note as text; reopening puts it back (the seed is left as it was).
//   - T-E2E-errors-issue-2: viewers see the status and no actions; the server refuses their PUT (403).
//   - T-E2E-errors-issue-3: 1366x768 without a horizontal page scroll and axe Critical 0 with the
//     status column, filter and dialog.
//
// Every expected value comes from the API asked inside the test; the page hooks of
// fixtures/stack.ts (XSS, console, CSP, origins) run after every test.
import type { Page } from '@playwright/test';

import { expectNoCriticalA11y } from '../fixtures/a11y';
import { t } from '../fixtures/i18n';
import { expect, test } from '../fixtures/stack';
import { expectShell, horizontalOverflow } from '../fixtures/ui';
import type { SeedManifest } from '../stack/manifest';

const ISSUES = { type: 'req', description: 'F-U07' };

interface GroupRow {
  readonly group_id: string;
  readonly status: string;
  readonly regressed: boolean;
}

function question(seed: SeedManifest): { appId: number; from: string; to: string } {
  return {
    appId: seed.primary_app_id,
    from: seed.generator.range.start,
    to: seed.generator.range.end,
  };
}

function listPath(q: ReturnType<typeof question>, status?: string): string {
  const params = new URLSearchParams({ from: q.from, to: q.to });
  if (status !== undefined) {
    params.set('status', status);
  }
  return `/apps/${String(q.appId)}/stats/errors?${params.toString()}`;
}

async function openList(page: Page, path: string): Promise<void> {
  await page.goto(path);
  await expectShell(page);
  await expect(page.getByTestId('stats-errors')).toHaveAttribute('data-state', /^(ready|empty)$/, {
    timeout: 60_000,
  });
}

function row(page: Page, groupId: string) {
  return page.locator(`[data-table-id="stats-errors"] [data-row-key="${groupId}"]`);
}

test.describe('as an operator', () => {
  test.use({ role: 'operator' });

  test(
    'T-E2E-errors-issue-1 resolve with a version and note from the list, filter, detail history, then reopen',
    { annotation: ISSUES },
    async ({ page, seed, apiAs }) => {
      const q = question(seed);
      const api = await apiAs('viewer');
      const base = `/apps/${String(q.appId)}/errors/groups`;
      const open = await api.data<GroupRow[]>(base, {
        from: q.from,
        to: q.to,
        status: 'open',
        limit: '500',
      });
      const target = open.find((g) => !g.regressed);
      expect(target, 'an open seeded error group').toBeDefined();
      const groupId = target?.group_id ?? '';
      await openList(page, listPath(q));
      // The row's status chip opens the actions of its status (IssueStatusMenu).
      await row(page, groupId).getByTestId('issue-status-menu').click();
      await page.getByTestId('issue-status-menu-list').getByTestId('issue-action-resolve').click();
      const dialog = page.getByTestId('issue-dialog');
      await expect(dialog).toBeVisible();
      await page.getByTestId('issue-dialog-version').fill('9.9.9-e2e');
      await page.getByTestId('issue-dialog-note').fill('Resolved by the e2e run <b>not bold</b>');
      await page.getByTestId('issue-dialog-submit').click();
      await expect(dialog).toBeHidden();
      await expect(row(page, groupId)).toHaveCount(0, { timeout: 30_000 });

      const resolved = await api.data<GroupRow[]>(base, {
        from: q.from,
        to: q.to,
        status: 'resolved',
        limit: '500',
      });
      expect(resolved.map((g) => g.group_id)).toContain(groupId);
      await page.getByTestId('stats-errors-status-resolved').click();
      await expect(row(page, groupId).getByTestId('issue-status')).toHaveAttribute(
        'data-status',
        'resolved',
      );

      await page.goto(
        `/apps/${String(q.appId)}/stats/errors/${groupId}?${new URLSearchParams({ from: q.from, to: q.to }).toString()}`,
      );
      await expect(page.getByTestId('stats-error-detail')).toHaveAttribute('data-state', 'ready', {
        timeout: 60_000,
      });
      await expect(page.getByTestId('issue-panel')).toHaveAttribute('data-status', 'resolved');
      await expect(page.getByTestId('issue-status-title')).toHaveAttribute(
        'data-status',
        'resolved',
      );
      // Who resolved it, in which version and why: the newest change of the history (the
      // separate status card is gone, round 4 review P2).
      const history = page.getByTestId('issue-history-item').first();
      await expect(history).toHaveAttribute('data-status', 'resolved');
      await expect(history).toContainText('9.9.9-e2e');
      await expect(history).toContainText('Resolved by the e2e run <b>not bold</b>');
      expect(await history.locator('b').count(), 'the note is text').toBe(0);

      await page.getByTestId('issue-panel').getByTestId('issue-action-reopen').click();
      await page.getByTestId('issue-dialog-submit').click();
      await expect(page.getByTestId('issue-panel')).toHaveAttribute('data-status', 'open', {
        timeout: 30_000,
      });
      await expect(page.getByTestId('issue-history-item')).toHaveCount(2);
    },
  );

  test(
    'T-E2E-errors-issue-3 1366x768 without horizontal scroll and axe critical 0 with the status filter, column and dialog',
    { annotation: ISSUES },
    async ({ page, seed }, testInfo) => {
      const q = question(seed);
      expect(page.viewportSize()).toEqual({ width: 1366, height: 768 });
      await openList(page, listPath(q, 'all'));
      const overflow = await horizontalOverflow(page);
      expect(overflow.scrollWidth, 'errors: scrollWidth <= clientWidth').toBeLessThanOrEqual(
        overflow.clientWidth,
      );
      await expectNoCriticalA11y(page, testInfo, 'error-issues');
      // "Ignore" is in the menu of the row's status chip (IssueStatusMenu).
      await page.getByTestId('issue-actions').first().getByTestId('issue-status-menu').click();
      await expectNoCriticalA11y(page, testInfo, 'error-issues-menu');
      await page.getByTestId('issue-status-menu-list').getByTestId('issue-action-ignore').click();
      await expect(page.getByTestId('issue-dialog')).toBeVisible();
      await expectNoCriticalA11y(page, testInfo, 'error-issues-dialog');
      await page.getByTestId('issue-dialog-cancel').click();
      await expect(page.getByTestId('issue-dialog')).toBeHidden();
    },
  );
});

test(
  'T-E2E-errors-issue-2 viewers see the status and no actions; the server refuses their status change',
  { annotation: ISSUES },
  async ({ page, seed, apiAs }) => {
    const q = question(seed);
    await openList(page, listPath(q));
    await expect(page.getByTestId('stats-errors-status')).toHaveAttribute('data-value', 'open');
    await expect(page.getByTestId('issue-actions')).toHaveCount(0);
    await expect(
      page.getByRole('radio', { name: t('stats:errors.issue.filter.open') }),
    ).toHaveAttribute('aria-checked', 'true');
    const viewer = await apiAs('viewer');
    const groups = await viewer.data<GroupRow[]>(`/apps/${String(q.appId)}/errors/groups`, {
      from: q.from,
      to: q.to,
    });
    const groupId = groups[0]?.group_id ?? '1';
    await viewer.csrf();
    const refused = await viewer.request(
      'PUT',
      `/apps/${String(q.appId)}/errors/groups/${groupId}/status`,
      { body: { status: 'ignored' }, expect: [403] },
    );
    expect(refused.status).toBe(403);
  },
);
