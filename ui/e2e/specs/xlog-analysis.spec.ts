// SPDX-License-Identifier: Apache-2.0
//
// XLog analysis on the seeded stack (ADR-0011 C-331, docs/15 §9.3 C-331 table, docs/18 A.42): the
// y perspective (only the chosen column is asked for, points without a value are counted, not
// drawn, the list asks for the dragged rectangle in that column), the group tabs of a drag (the
// table equals GET /xlog/groups asked the same question, a row filters the list) and the time
// zoom drag with Back.
import type { Page } from '@playwright/test';

import { expect, test } from '../fixtures/stack';
import { absolute, expectUrl, state } from '../fixtures/ui';
import {
  apiPoints,
  apiSearch,
  dragColumns,
  dragSelect,
  EXPECTATION_ROLE,
  expectReady,
  openXLog,
  unsampledWindow,
  xlogPath,
} from '../fixtures/xlogPage';
import type { ApiSession } from '../stack/api';
import type { SeedManifest } from '../stack/manifest';

const MINUTE = 60_000;

function req(...ids: string[]): { type: string; description: string }[] {
  return [
    { type: 'req', description: 'F-U02' },
    ...ids.map((description) => ({ type: 'req', description })),
  ];
}

async function seededWindow(
  api: ApiSession,
  seed: SeedManifest,
): Promise<{ appId: number; from: string; to: string; total: number }> {
  const end = Math.floor(Date.parse(seed.generator.range.end) / MINUTE) * MINUTE - 2 * MINUTE;
  return { appId: seed.primary_app_id, ...(await unsampledWindow(api, seed.primary_app_id, end)) };
}

async function choosePerspective(page: Page, field: string): Promise<void> {
  await page.getByTestId('xlog-perspective').click();
  await page.getByTestId(`xlog-perspective-${field}`).click();
}

interface Group {
  readonly key: string;
  readonly label: string | null;
  readonly count: number;
  readonly errors: number;
}

test(
  'T-E2E-xlog-30 the SQL time perspective asks for that column only and counts the points without one',
  { annotation: req('C-331') },
  async ({ page, seed, apiAs }) => {
    const api = await apiAs(EXPECTATION_ROLE);
    const w = await seededWindow(api, seed);
    await openXLog(page, xlogPath(w.appId, w.from, w.to));
    const pointsRequest = page.waitForRequest(
      (r) => r.url().includes(`/apps/${String(w.appId)}/xlog?`) && r.url().includes('fields='),
    );
    await choosePerspective(page, 'sql_time_ms');
    await expectUrl(page, (s) => s.params.get('y') === 'sql_time_ms', 'y=sql_time_ms');
    const url = new URL((await pointsRequest).url());
    expect(url.searchParams.getAll('fields')).toEqual(['sql_time_ms']);
    await expectReady(page);
    await expect(page.getByTestId('xlog-canvas')).toHaveAttribute('data-y-field', 'sql_time_ms');

    // The same question to the API: the points without a SQL time are the note's count.
    const { data } = await apiPoints(api, w.appId, {
      from: w.from,
      to: w.to,
      kind: 'HTTP',
      limit: 100_000,
      fields: ['sql_time_ms'],
    });
    const sql = (data as { sql_time_ms?: readonly (number | null)[] }).sql_time_ms ?? [];
    const missing = sql.filter((v) => v === null || v < 0).length;
    if (missing === 0) {
      await expect(page.getByTestId('xlog-not-measured')).toHaveCount(0);
    } else {
      await expect(page.getByTestId('xlog-not-measured')).toHaveAttribute(
        'data-count',
        String(missing),
      );
    }
    await expect(page.getByTestId('xlog-page')).toHaveAttribute(
      'data-point-count',
      String(w.total),
    );
    // A drag in this perspective asks the list for the same SQL time rectangle (C-331 (6)).
    const searchRequest = page.waitForRequest(
      (r) => r.method() === 'POST' && r.url().includes('/transactions/search'),
    );
    const sel = await dragSelect(page);
    const body = (await searchRequest).postDataJSON() as {
      filters: Record<string, unknown>;
    } & Record<string, unknown>;
    expect(body.filters).toMatchObject({ y: 'sql_time_ms', y_min: sel.msMin, y_max: sel.msMax });
    expect(body.filters).not.toHaveProperty('min_ms');
    const answer = await apiSearch(api, w.appId, body);
    await expect(page.getByTestId('xlog-list')).toHaveAttribute(
      'data-rows',
      String(answer.data.length),
    );

    // Back to the response time: the key leaves the URL.
    await choosePerspective(page, 'elapsed');
    await expectUrl(page, (s) => !s.params.has('y'), 'y removed for the default');
  },
);

test(
  'T-E2E-xlog-31 the service tab of a drag equals GET /xlog/groups and a row filters the list',
  { annotation: req('C-331', 'SEC-138') },
  async ({ page, seed, apiAs }) => {
    const api = await apiAs(EXPECTATION_ROLE);
    const w = await seededWindow(api, seed);
    await openXLog(page, xlogPath(w.appId, w.from, w.to));
    const sel = await dragSelect(page);
    await page.getByTestId('xlog-analysis-tab-service').click();
    await expectUrl(page, (s) => s.params.get('group') === 'service', 'group=service');
    const panel = page.getByTestId('xlog-groups');
    await expect(panel).toHaveAttribute('data-state', /^(ready|empty)$/, { timeout: 30_000 });

    const query: Record<string, string | number> = {
      from: new Date(sel.tsFrom).toISOString(),
      to: new Date(sel.tsTo + 1).toISOString(),
      kind: 'HTTP',
      group_by: 'service',
      limit: 50,
    };
    if (sel.msMin > 0) {
      query['min_ms'] = sel.msMin;
    }
    if (sel.msMax < 2_147_483_647) {
      query['max_ms'] = sel.msMax;
    }
    const answer = await api.query<{ groups: Group[] }>(
      `/apps/${String(w.appId)}/xlog/groups`,
      query,
    );
    const rows = panel.getByTestId('xlog-groups-row');
    await expect(rows).toHaveCount(answer.data.groups.length);
    const shown = await rows.evaluateAll((list) =>
      list.map((r) => [r.getAttribute('data-key'), r.getAttribute('data-count')]),
    );
    expect(shown).toEqual(answer.data.groups.map((g) => [g.key, String(g.count)]));
    const first = answer.data.groups[0];
    test.skip(first === undefined, 'no service in the dragged window');
    await rows.first().getByRole('button').click();
    const filtered = await expectUrl(
      page,
      (s) => s.params.get('f.service') === first?.key && !s.params.has('group'),
      'the row filters the list by its service and returns to the transactions tab',
    );
    expect(filtered.params.get('sel')).not.toBeNull();
    await expect(page.getByTestId('xlog-list')).toBeVisible();
  },
);

test(
  'T-E2E-xlog-32 the zoom drag narrows the range, Back restores it, and the stack is not URL state',
  { annotation: req('C-331') },
  async ({ page, seed, apiAs }) => {
    const api = await apiAs(EXPECTATION_ROLE);
    const w = await seededWindow(api, seed);
    await openXLog(page, xlogPath(w.appId, w.from, w.to));
    const before = absolute(state(page));
    // The m shortcut switches the drag mode (C-331 (4)); the focus is on the page, not a field.
    await page.evaluate(() => {
      (document.activeElement as HTMLElement | null)?.blur();
    });
    await page.keyboard.press('m');
    await expect(page.getByTestId('xlog-canvas')).toHaveAttribute('data-drag-mode', 'zoom');

    await dragColumns(page, 0.25, 0.75);
    const zoomed = await expectUrl(
      page,
      (s) => s.time.kind === 'absolute' && s.time.fromMs > before.fromMs,
      'the zoom drag narrows the time range',
    );
    const narrowed = absolute(zoomed);
    expect(narrowed.toMs).toBeLessThan(before.toMs);
    expect(zoomed.params.has('sel')).toBe(false);
    await expect(page.getByTestId('xlog-zoom-reset')).toBeVisible();
    await expectReady(page);

    await page.getByTestId('xlog-zoom-back').click();
    await expectUrl(
      page,
      (s) => {
        const r = s.time.kind === 'absolute' ? absolute(s) : null;
        return r !== null && r.fromMs === before.fromMs && r.toMs === before.toMs;
      },
      'Back restores the range before the zoom',
    );
    await expect(page.getByTestId('xlog-zoom-controls')).toHaveCount(0);
    // Switch back: a drag selects again.
    await page.getByTestId('xlog-drag-select').click();
    await dragSelect(page);
  },
);
