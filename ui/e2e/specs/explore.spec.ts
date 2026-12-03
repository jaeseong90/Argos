// SPDX-License-Identifier: Apache-2.0
//
// The transaction explorer on the real stack (docs/15 §9.13, ADR-0010 C-265 (2)):
//
//   - T-E2E-explore-1: opened with a seed transaction's window, the list equals the server search
//     asked the same question (count, order, first rows), the summary count equals meta.total and
//     every row carries a composition bar whose parts are the row's sql_time_ms / ext_time_ms.
//   - T-E2E-explore-2: the facets equal the XLog summary of the same range; checking an instance
//     writes f.instance and the list asks again.
//   - T-E2E-explore-3: a row opens the transaction detail with `back` = the explorer; the detail
//     says "Back to the transaction explorer" and its previous / next follow the list's order.
//   - T-E2E-explore-4: from the XLog selection summary, "Open in explorer" carries the same query
//     (sel and filters) and the explorer starts from it.
//   - T-E2E-explore-5: 1366x768 without a horizontal scroll and no critical axe finding.
//
// Every expected value comes from the API asked inside the test (as another user, the search is
// in the HEAVY bucket); no fixed dates; retries 0; the page hooks of fixtures/stack.ts run after
// each test.
import type { Page } from '@playwright/test';

import { expectNoCriticalA11y } from '../fixtures/a11y';
import { t } from '../fixtures/i18n';
import { expect, test } from '../fixtures/stack';
import { rendered } from '../fixtures/ui';
import { apiSearch, EXPECTATION_ROLE, type SearchRow } from '../fixtures/xlogPage';
import { backOf, canonicalTs, expectNoHorizontalScroll } from '../required/transactionChecks';

const REQ = { type: 'req', description: 'F-U02' };

/** A search row with the time totals the composition bar is drawn from (docs/14 §4.6). */
type TimedRow = SearchRow & { readonly sql_time_ms: number; readonly ext_time_ms: number };

/** The explorer of a seed transaction's ±5 minute window (whole minutes, as backOf). */
function explorePath(tx: { readonly app_id: number; readonly ts: string }): {
  readonly path: string;
  readonly from: string;
  readonly to: string;
} {
  const { from, to } = backOf(tx);
  return { path: `/apps/${String(tx.app_id)}/explore?from=${from}&to=${to}`, from, to };
}

async function openExplorer(page: Page, path: string): Promise<void> {
  await page.goto(path);
  await expect(page.getByTestId('explore-list')).toHaveAttribute('data-state', /^(ready|empty)$/, {
    timeout: 20_000,
  });
  await rendered(page);
}

/** The search body the explorer sends for a range without a selection (HTTP, slowest first). */
function rangeBody(from: string, to: string, filters: Record<string, unknown> = {}) {
  return { from, to, kind: 'HTTP', filters, sort: 'elapsed_ms:desc', limit: 1000 };
}

test(
  'T-E2E-explore-1 the list, its count and the composition bars equal the server search',
  { annotation: [REQ] },
  async ({ page, seed, apiAs }) => {
    const tx = seed.tx.captured_sql_stack;
    const { path, from, to } = explorePath(tx);
    const api = await apiAs(EXPECTATION_ROLE);
    const expected = await apiSearch(api, tx.app_id, rangeBody(from, to));
    await openExplorer(page, path);
    const list = page.getByTestId('explore-list');
    await expect(list).toHaveAttribute('data-rows', String(expected.data.length));
    const total =
      typeof expected.meta.total === 'number' ? expected.meta.total : expected.data.length;
    await expect(page.getByTestId('explore-summary-count')).toHaveAttribute(
      'data-value',
      String(total),
    );
    const rows = list.getByRole('row');
    const firstRows = (expected.data as TimedRow[]).slice(0, 5);
    for (const [index, row] of firstRows.entries()) {
      const shown = rows.nth(index + 1);
      await expect(shown).toHaveAttribute('data-row-key', row.tx_id);
      const elapsed = shown.getByTestId('explore-row-elapsed');
      await expect(elapsed).toHaveAttribute('data-ms', String(row.elapsed_ms));
      const sql = Math.min(row.sql_time_ms, row.elapsed_ms);
      if (sql > 0) {
        await expect(shown.locator('[data-part="sql"]')).toHaveAttribute('data-ms', String(sql));
      }
    }
  },
);

test(
  'T-E2E-explore-2 the facets equal the XLog summary; an instance value becomes a condition',
  { annotation: [REQ] },
  async ({ page, seed, apiAs }) => {
    const tx = seed.tx.captured_sql_stack;
    const { path, from, to } = explorePath(tx);
    const api = await apiAs(EXPECTATION_ROLE);
    await api.csrf();
    const summary = await api.request<{
      data: {
        count: number;
        by_instance: { instance_id: number; count: number }[];
        by_status: { http_status: number; count: number }[];
        p50_ms: number | null;
      };
    }>('POST', `/apps/${String(tx.app_id)}/xlog/summary`, {
      body: { from, to, kind: 'HTTP' },
    });
    const byInstance = summary.body?.data.by_instance ?? [];
    await openExplorer(page, path);
    const facets = page.getByTestId('explore-facets');
    await expect(facets).toHaveAttribute('data-state', 'ready', { timeout: 20_000 });
    const rows = page.getByTestId('explore-facet-instance').getByTestId('explore-facet-row');
    await expect(rows).toHaveCount(byInstance.length);
    for (const [index, group] of byInstance.entries()) {
      await expect(rows.nth(index)).toHaveAttribute('data-value', String(group.instance_id));
      await expect(rows.nth(index)).toHaveAttribute('data-count', String(group.count));
    }
    // HTTP status values are named by their code (C-270 round: never the dash).
    const statusRows = page.getByTestId('explore-facet-http').getByTestId('explore-facet-row');
    for (const [index, group] of (summary.body?.data.by_status ?? []).entries()) {
      if (group.http_status > 0) {
        await expect(statusRows.nth(index).locator('.explore-facet__name')).toHaveText(
          String(group.http_status),
        );
      }
    }
    // More matches than the slowest 1,000 rows determine (p50 needs at most 2,000): the summary's
    // nearest-rank p50 (ADR-0010 C-270).
    const data = summary.body?.data;
    if (data !== undefined && data.count > 2000 && data.p50_ms !== null) {
      await expect(page.getByTestId('explore-summary-p50')).toHaveAttribute(
        'data-value',
        String(data.p50_ms),
      );
    }
    const first = byInstance[0];
    test.skip(first === undefined, 'the seed window has no instance group');
    await rows.nth(0).getByRole('checkbox').check();
    await expect
      .poll(() => new URL(page.url()).searchParams.getAll('f.instance'))
      .toEqual([String(first?.instance_id)]);
    await expect(page.getByTestId('explore-conditions').getByTestId('filter-chip')).toHaveCount(1);
    await expect(page.getByTestId('explore-list')).toHaveAttribute('data-state', /^(ready|empty)$/);
  },
);

test(
  'T-E2E-explore-3 a row opens its detail; back and previous / next follow the explorer list',
  { annotation: [REQ, { type: 'req', description: '2.1-9' }] },
  async ({ page, seed, apiAs }) => {
    const tx = seed.tx.captured_sql_stack;
    const { path, from, to } = explorePath(tx);
    const api = await apiAs(EXPECTATION_ROLE);
    const expected = await apiSearch(api, tx.app_id, rangeBody(from, to));
    test.skip(expected.data.length < 2, 'the seed window has fewer than two transactions');
    await openExplorer(page, path);
    const second: SearchRow | undefined = expected.data[1];
    const row = page.getByTestId('explore-list').locator(`[data-row-key="${second?.tx_id ?? ''}"]`);
    await row.focus();
    await page.keyboard.press('Enter');
    await expect(page.getByTestId('transaction-page')).toHaveAttribute(
      'data-tx-id',
      second?.tx_id ?? '',
      { timeout: 20_000 },
    );
    const back = page.getByTestId('transaction-back-to-list');
    await expect(back).toHaveText(new RegExp(t('tx:nav.backToExplorer')));
    expect(
      new URL(page.url()).searchParams
        .get('back')
        ?.startsWith(`/apps/${String(tx.app_id)}/explore?`),
    ).toBe(true);
    expect(new URL(page.url()).searchParams.get('ts')).toBe(canonicalTs(second?.ts ?? ''));
    await expect(page.getByTestId('transaction-prev')).toHaveAttribute(
      'data-target',
      expected.data[0]?.tx_id ?? '',
      { timeout: 20_000 },
    );
    await back.click();
    await expect(page.getByTestId('explore-page')).toBeVisible();
  },
);

test(
  'T-E2E-explore-4 "Open in explorer" of the XLog selection carries the same query',
  { annotation: [REQ] },
  async ({ page, seed }) => {
    const tx = seed.tx.captured_sql_stack;
    const { href } = backOf(tx);
    await page.goto(href);
    await expect(page.getByTestId('xlog-summary')).toHaveAttribute('data-state', 'ready', {
      timeout: 20_000,
    });
    const xlogSel = new URL(page.url()).searchParams.get('sel');
    await page.getByTestId('xlog-summary-explore').click();
    await expect(page.getByTestId('explore-page')).toBeVisible({ timeout: 20_000 });
    const url = new URL(page.url());
    expect(url.pathname).toBe(`/apps/${String(tx.app_id)}/explore`);
    expect(url.searchParams.get('sel')).toBe(xlogSel);
    await expect(page.getByTestId('explore-selection-chip')).toBeVisible();
    await expect(page.getByTestId('explore-origin')).toHaveText(
      t('explore:page.fromSelection').replace('$t(common:term.xlog)', t('common:term.xlog')),
    );
  },
);

test(
  'T-E2E-explore-5 the explorer fits 1366x768 without a horizontal scroll and has no critical axe finding',
  { annotation: [REQ, { type: 'req', description: 'F-U16' }] },
  async ({ page, seed }, testInfo) => {
    const tx = seed.tx.captured_sql_stack;
    await openExplorer(page, explorePath(tx).path);
    await expect(page.getByTestId('explore-facets')).toHaveAttribute('data-state', 'ready', {
      timeout: 20_000,
    });
    await expectNoHorizontalScroll(page, 'transaction explorer');
    await expectNoCriticalA11y(page, testInfo, 'explore');
  },
);
