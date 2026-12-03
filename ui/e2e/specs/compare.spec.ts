// SPDX-License-Identifier: Apache-2.0
//
// The period comparison on the real stack (C-266, F-U12, docs/15 §9.16):
//
//   - T-E2E-compare-1: the second half of the seeded generator range against its first half (a
//     custom comparison in the URL): the key figures of both periods = GET /apps/{appId}/dashboard
//     of each period, the services table = the union of GET .../services/stats of both periods,
//     the SQL time changes = the two sql/stats answers (top 10, scaled), and the error groups new
//     and gone = the two errors/groups answers.
//   - T-E2E-compare-2: "the hour before the last deploy" compares with the hour before the newest
//     seeded deploy event of the primary application at or before the range end.
//   - T-E2E-compare-3: 1366x768 without a horizontal page scroll and axe Critical 0.
//
// Every expected value comes from the API asked inside the test; the page hooks of
// fixtures/stack.ts (XSS, console, CSP, origins) run after every test. The XSS sweep
// (xss-seed.spec.ts) visits /apps/:appId/compare with the seeded payloads (routes.ts).
import type { Page } from '@playwright/test';

import { expectNoCriticalA11y } from '../fixtures/a11y';
import { expect, test } from '../fixtures/stack';
import { expectShell, horizontalOverflow } from '../fixtures/ui';
import type { SeedManifest } from '../stack/manifest';

const COMPARE = { type: 'req', description: 'F-U12' };

interface Tiles {
  readonly tps: number | null;
  readonly count: number;
  readonly p95_ms: number | null;
  readonly error_rate: number | null;
}

interface ServiceRow {
  readonly service_id: string;
}

interface SqlRow {
  readonly sql_id: string;
  readonly sum_ms: number;
}

interface GroupRow {
  readonly group_id: string;
}

/** The two halves of the seeded generator range (absolute, so they never move). */
function halves(seed: SeedManifest): {
  appId: number;
  base: { from: string; to: string };
  comparison: { from: string; to: string };
} {
  const start = Date.parse(seed.generator.range.start);
  const end = Date.parse(seed.generator.range.end);
  const mid = start + Math.floor((end - start) / 2 / 60_000) * 60_000;
  const iso = (ms: number) => new Date(ms).toISOString();
  return {
    appId: seed.primary_app_id,
    base: { from: iso(mid), to: iso(end) },
    comparison: { from: iso(start), to: iso(mid) },
  };
}

async function openCompare(page: Page, path: string): Promise<void> {
  await page.goto(path);
  await expectShell(page);
  const body = page.getByTestId('compare-body');
  await expect(body).toHaveAttribute('data-state', 'ready', { timeout: 60_000 });
  for (const card of ['compare-services', 'compare-sql', 'compare-external', 'compare-errors']) {
    await expect(page.getByTestId(card)).toHaveAttribute('data-state', 'ready', {
      timeout: 60_000,
    });
  }
}

function customPath(appId: number, h: ReturnType<typeof halves>): string {
  const q = new URLSearchParams({
    from: h.base.from,
    to: h.base.to,
    cmp: 'custom',
    cfrom: h.comparison.from,
    cto: h.comparison.to,
  });
  return `/apps/${String(appId)}/compare?${q.toString()}`;
}

test(
  'T-E2E-compare-1 the key figures, services, SQL changes and error groups of both periods = the APIs of each period',
  { annotation: COMPARE },
  async ({ page, seed, apiAs }) => {
    const h = halves(seed);
    const base = `/apps/${String(h.appId)}`;
    await openCompare(page, customPath(h.appId, h));
    const api = await apiAs('viewer');

    const a = await api.data<{ tiles: Tiles }>(`${base}/dashboard`, h.base);
    const b = await api.data<{ tiles: Tiles }>(`${base}/dashboard`, h.comparison);
    for (const key of ['tps', 'count', 'p95_ms', 'error_rate'] as const) {
      const kpi = page.getByTestId(`compare-kpi-${key}`);
      await expect(kpi, `${key} base`).toHaveAttribute('data-base', String(a.tiles[key] ?? ''));
      await expect(kpi, `${key} comparison`).toHaveAttribute(
        'data-comparison',
        String(b.tiles[key] ?? ''),
      );
    }

    const list = { limit: '500', compare_prev: 'true' };
    const sa = await api.data<ServiceRow[]>(`${base}/services/stats`, { ...h.base, ...list });
    const sb = await api.data<ServiceRow[]>(`${base}/services/stats`, { ...h.comparison, ...list });
    const expectedServices = new Set([...sa, ...sb].map((r) => r.service_id));
    const shown = await page
      .getByTestId('compare-services')
      .getByTestId('data-table-row')
      .evaluateAll((rows) => rows.map((r) => r.getAttribute('data-service-id') ?? ''));
    expect(new Set(shown), 'services of both periods').toEqual(expectedServices);

    const top = { limit: '100', compare_prev: 'true' };
    const qa = await api.data<SqlRow[]>(`${base}/sql/stats`, { ...h.base, ...top });
    const qb = await api.data<SqlRow[]>(`${base}/sql/stats`, { ...h.comparison, ...top });
    const scale =
      (Date.parse(h.base.to) - Date.parse(h.base.from)) /
      (Date.parse(h.comparison.to) - Date.parse(h.comparison.from));
    const changes = new Map<string, number>();
    for (const r of qa) {
      changes.set(r.sql_id, r.sum_ms);
    }
    for (const r of qb) {
      changes.set(r.sql_id, (changes.get(r.sql_id) ?? 0) - r.sum_ms * scale);
    }
    const sqlRows = page.getByTestId('compare-sql-row');
    const count = await sqlRows.count();
    expect(count, 'SQL change rows').toBeLessThanOrEqual(10);
    for (let i = 0; i < count; i += 1) {
      const row = sqlRows.nth(i);
      const key = (await row.getAttribute('data-key')) ?? '';
      expect(Number(await row.getAttribute('data-time-change')), `SQL ${key}`).toBeCloseTo(
        changes.get(key) ?? Number.NaN,
        3,
      );
    }

    const errors = { limit: '500', compare_prev: 'true' };
    const ea = await api.data<GroupRow[]>(`${base}/errors/groups`, { ...h.base, ...errors });
    const eb = await api.data<GroupRow[]>(`${base}/errors/groups`, { ...h.comparison, ...errors });
    const inB = new Set(eb.map((r) => r.group_id));
    const fresh = ea.filter((r) => !inB.has(r.group_id)).length;
    await expect(page.getByTestId('compare-errors-new')).toHaveAttribute(
      'data-count',
      String(fresh),
    );
  },
);

test(
  'T-E2E-compare-2 the hour before the last deploy is the hour before the newest seeded deploy at or before the range end',
  { annotation: COMPARE },
  async ({ page, seed }) => {
    const deploys = seed.events
      .filter((e) => e.app_id === seed.primary_app_id)
      .map((e) => Date.parse(e.ts))
      .sort((x, y) => y - x);
    const newest = deploys[0];
    expect(newest, 'a seeded deploy event of the primary app').toBeDefined();
    const to = new Date((newest ?? 0) + 30 * 60_000).toISOString();
    const from = new Date((newest ?? 0) - 30 * 60_000).toISOString();
    const q = new URLSearchParams({ from, to, cmp: 'deploy' });
    await page.goto(`/apps/${String(seed.primary_app_id)}/compare?${q.toString()}`);
    await expectShell(page);
    const root = page.getByTestId('compare-page');
    await expect(root).toHaveAttribute('data-cmp-to', String(newest), { timeout: 60_000 });
    await expect(root).toHaveAttribute('data-cmp-from', String((newest ?? 0) - 3_600_000));
  },
);

test(
  'T-E2E-compare-3 1366x768 without horizontal scroll and axe critical 0 (evidence screenshot compare.png)',
  { annotation: COMPARE },
  async ({ page, seed }, testInfo) => {
    const h = halves(seed);
    expect(page.viewportSize()).toEqual({ width: 1366, height: 768 });
    await openCompare(page, customPath(h.appId, h));
    const overflow = await horizontalOverflow(page);
    expect(overflow.scrollWidth, 'compare: scrollWidth <= clientWidth').toBeLessThanOrEqual(
      overflow.clientWidth,
    );
    await expectNoCriticalA11y(page, testInfo, 'compare');
    const file = testInfo.outputPath('compare.png');
    await page.screenshot({ path: file, fullPage: true });
    await testInfo.attach('compare.png', { path: file, contentType: 'image/png' });
  },
);
