// SPDX-License-Identifier: Apache-2.0
//
// Checks of the Database Monitoring area screens (docs/26 chapter 2, ADR-0011 C-326): the named
// checks of required/dbm-area.yaml (T-E2E-dbm-area-1 ..) and of specs/dbm-area.spec.ts
// (T-E2E-dbarea-1 ..). The data is the stack's monitored PostgreSQL target (e2e/stack/seed/
// dbmTarget.ts, manifest `dbm`): pg_stat_statements, a pgbench workload, one session that holds a
// row lock inside a transaction that never ends and one session it blocks.
//
// Every value on a screen is compared with what the real server said in the same test: the answer
// the page itself received (armed before the navigation; the latest one for screens that refresh)
// and, for what does not move between two reads (which databases, which lock holder, which
// statement), the API asked the same question again as the page's role.
import { expect, type Page } from '@playwright/test';

import type { ApiSession } from '../stack/api';
import type { Role, SeedManifest } from '../stack/manifest';

import { target } from './dbmChecks';
import {
  answerOf,
  dataOf,
  expectNoHorizontalScroll,
  expectNoInjection,
  sameQuestion,
  trackAnswers,
} from './ndmChecks';

/** The check context of checks.ts (structurally; this file does not import it). */
export interface DbmAreaCheckContext {
  readonly page: Page;
  readonly seed: SeedManifest;
  readonly apiAs: (role: Role) => Promise<ApiSession>;
  readonly role: Role | null;
}

type DbmAreaCheck = (ctx: DbmAreaCheckContext) => Promise<void>;

const API = '/api/v1';
const FLEET = `${API}/databases/dbm/fleet`;
const WAIT = 60_000;

/** The status band's keys in its order (FleetOverview). */
export const STATUS_KEYS = ['critical', 'warning', 'collection_failed', 'ok'] as const;

/** The change band: [answer field, event type of the events screen] (ui/src/.../changes.ts). */
export const CHANGE_BAND = [
  ['role_changes', 'role_change'],
  ['plan_cost_changes', 'plan_cost_change'],
  ['setting_changes', 'setting_change'],
  ['deadlocks', 'deadlock'],
  ['cloud_events', 'aws_event'],
] as const;

function record(value: unknown): Record<string, unknown> {
  return typeof value === 'object' && value !== null ? (value as Record<string, unknown>) : {};
}

function list(value: unknown): Record<string, unknown>[] {
  return Array.isArray(value) ? value.map(record) : [];
}

function str(value: unknown): string {
  return typeof value === 'string' ? value : typeof value === 'number' ? String(value) : '';
}

function roleOf(ctx: DbmAreaCheckContext): Role {
  return ctx.role ?? 'viewer';
}

async function attributes(page: Page, testId: string, name: string): Promise<string[]> {
  return page
    .getByTestId(testId)
    .evaluateAll((els, attr) => els.map((el) => el.getAttribute(attr) ?? ''), name);
}

// ---------------------------------------------------------------------------------------------
// The area overview /databases (docs/26 §2.1.1)
// ---------------------------------------------------------------------------------------------

/**
 * 2.1.1-1: the status band's counts and the recent change band's counts are the page's fleet
 * status answer; each change opens the events screen filtered to its type; the seeded target is
 * monitored, so the band counts it, and the API asked again agrees on how many are monitored.
 */
export const dbAreaStatusBand: DbmAreaCheck = async (ctx) => {
  const { page } = ctx;
  const answer = answerOf(page, `${FLEET}/status`);
  await page.goto('/databases');
  const response = await answer;
  const status = record(await dataOf(response));
  expect(Number(status.monitored), 'the seeded target is monitored').toBeGreaterThan(0);
  const statuses = record(status.statuses);
  for (const key of STATUS_KEYS) {
    await expect(page.getByTestId(`db-status-${key}`), `status ${key}`).toHaveAttribute(
      'data-count',
      str(statuses[key]),
    );
  }
  const changes = record(status.changes);
  for (const [field, type] of CHANGE_BAND) {
    const link = page.getByTestId(`db-change-${type}`);
    await expect(link, `change ${type}`).toHaveAttribute('data-count', str(changes[field]));
    await expect(link).toHaveAttribute('href', new RegExp(`/databases/events\\?type=${type}`));
  }
  const again = record(await sameQuestion(await ctx.apiAs(roleOf(ctx)), response));
  expect(again.monitored, 'monitored databases (the same question)').toBe(status.monitored);
};

/**
 * 2.1.1-2: the most loaded databases are the page's load answer in its order (the pgbench target
 * among them); a status button filters the list to that status in the URL.
 */
export const dbAreaLoadAndFilter: DbmAreaCheck = async (ctx) => {
  const { page, seed } = ctx;
  const answer = answerOf(page, `${FLEET}/load`);
  await page.goto('/databases?from=now-1h');
  const load = record(await dataOf(await answer));
  const ranked = list(load.databases).map((d) => str(d.entity_id));
  await expect
    .poll(() => attributes(page, 'db-load-db', 'data-entity'), {
      message: 'the legend = the load answer',
      timeout: WAIT,
    })
    .toEqual(ranked);
  expect(ranked, 'the busy target is among the most loaded').toContain(target(seed).id);
  const ok = page.getByTestId('db-status-ok');
  await ok.click();
  await expect(ok).toHaveAttribute('aria-pressed', 'true');
  await expect.poll(() => new URL(page.url()).searchParams.get('status')).toBe('ok');
};

// ---------------------------------------------------------------------------------------------
// Live sessions /databases/live (docs/26 §2.1.2)
// ---------------------------------------------------------------------------------------------

/**
 * 2.1.2-1: the database rows are the page's latest live answer; the seeded lock holder is a root
 * blocker there and on the screen (same rows, same order, its blocked count); opening it draws its
 * lock chain from the snapshot; the API asked again names the same holder.
 */
export const dbAreaLiveBlocker: DbmAreaCheck = async (ctx) => {
  const { page, seed } = ctx;
  const { id } = target(seed);
  const answers = trackAnswers<unknown>(page, `${FLEET}/live`);
  try {
    await page.goto('/databases/live');
    await answers.first;
    await expect
      .poll(
        async () => {
          const live = record(answers.latest());
          const dbs = list(live.databases).map((d) => str(d.entity_id));
          return (
            JSON.stringify(dbs) ===
            JSON.stringify(await attributes(page, 'db-live-db', 'data-entity'))
          );
        },
        { message: 'the database rows = the latest live answer', timeout: WAIT },
      )
      .toBe(true);
    let holder = '';
    await expect
      .poll(
        async () => {
          const roots = list(record(answers.latest()).root_blockers).filter(
            (r) => str(r.entity_id) === id,
          );
          holder = str(roots[0]?.session_id);
          const shown = await page
            .getByTestId('db-live-blocker')
            .evaluateAll((els) =>
              els.map(
                (el) =>
                  `${el.getAttribute('data-entity') ?? ''}/${el.getAttribute('data-session') ?? ''}`,
              ),
            );
          const expected = list(record(answers.latest()).root_blockers).map(
            (r) => `${str(r.entity_id)}/${str(r.session_id)}`,
          );
          return holder !== '' && JSON.stringify(shown) === JSON.stringify(expected);
        },
        {
          message: 'the seed lock holder is a root blocker = the latest live answer',
          timeout: WAIT,
        },
      )
      .toBe(true);
    const row = page.locator(
      `[data-testid="db-live-blocker"][data-entity="${id}"][data-session="${holder}"]`,
    );
    const blocked = record(
      list(record(answers.latest()).root_blockers).find(
        (r) => str(r.entity_id) === id && str(r.session_id) === holder,
      ),
    ).blocked;
    expect(Number(blocked), 'the holder blocks a session').toBeGreaterThan(0);
    await expect(row.getByTestId('db-live-blocker-blocked')).toHaveText(str(blocked));
    await row.getByTestId('db-live-blocker-expand').click();
    await expect(page.getByTestId('db-live-chain-tree').first()).toBeVisible({ timeout: WAIT });
  } finally {
    answers.stop();
  }
  const api = await ctx.apiAs(roleOf(ctx));
  const again = record(await api.data(`/databases/dbm/fleet/live`, { db: id }));
  expect(
    list(again.root_blockers).some((r) => str(r.entity_id) === id),
    'the same holder (the API asked again)',
  ).toBe(true);
  await expectNoInjection(page, 'live sessions');
};

// ---------------------------------------------------------------------------------------------
// Queries /databases/queries (docs/26 §2.1.3)
// ---------------------------------------------------------------------------------------------

/**
 * 2.1.3-1: the rows are the page's queries answer in its order (the busiest statement of the seed
 * among them), each opening its database's query page; split by database keeps one row per
 * statement and database; the API asked again still has the busiest statement.
 */
export const dbAreaQueries: DbmAreaCheck = async (ctx) => {
  const { page, seed } = ctx;
  const { id, signature } = target(seed);
  const answer = answerOf(page, `${FLEET}/queries`, (q) => !q.has('split') && !q.has('group'));
  await page.goto('/databases/queries?from=now-1h');
  const response = await answer;
  const rows = list(record(await dataOf(response)).rows);
  await expect
    .poll(() => attributes(page, 'db-queries-row', 'data-signature'), {
      message: 'the rows = the queries answer',
      timeout: WAIT,
    })
    .toEqual(rows.map((r) => str(r.signature)));
  expect(
    rows.map((r) => str(r.signature)),
    'the busiest statement of the seed',
  ).toContain(signature);
  const link = page
    .locator(`[data-testid="db-queries-row"][data-signature="${signature}"]`)
    .getByTestId('db-queries-row-link');
  await expect(link).toHaveAttribute('href', new RegExp(`/databases/${id}/queries/${signature}`));
  const split = answerOf(page, `${FLEET}/queries`, (q) => q.get('split') === 'db');
  await page.getByTestId('db-queries-split').click();
  const byDb = list(record(await dataOf(await split)).rows);
  const keys = byDb
    .filter((r) => r.other !== true)
    .map((r) => `${str(r.signature)}@${str(r.entity_id)}`);
  expect(new Set(keys).size, 'one row per statement and database').toBe(keys.length);
  const again = record(await sameQuestion(await ctx.apiAs(roleOf(ctx)), response));
  expect(list(again.rows).map((r) => str(r.signature))).toContain(signature);
  await expectNoInjection(page, 'queries');
};

/**
 * 2.1.3-2: the samples view's totals and database facet are the page's samples answer; choosing
 * the seeded database in the facet asks again for that database only.
 */
export const dbAreaSamples: DbmAreaCheck = async (ctx) => {
  const { page, seed } = ctx;
  const { id } = target(seed);
  const answer = answerOf(page, `${FLEET}/samples`, (q) => !q.has('db'));
  await page.goto('/databases/queries?view=samples&from=now-15m');
  const samples = record(await dataOf(await answer));
  const summary = page.getByTestId('db-samples-summary');
  await expect(summary).toHaveAttribute('data-total', str(samples.total));
  await expect(summary).toHaveAttribute('data-databases', str(samples.databases));
  expect(Number(samples.total), 'the workload was sampled').toBeGreaterThan(0);
  const dbFacet = list(record(samples.facets).db);
  const facet = page.getByTestId('db-samples-facet-db').getByTestId('db-samples-facet-value');
  await expect
    .poll(async () =>
      facet.evaluateAll((els) => els.map((el) => el.getAttribute('data-entity') ?? '')),
    )
    .toEqual(dbFacet.map((v) => str(v.value)));
  const narrowed = answerOf(page, `${FLEET}/samples`, (q) => q.getAll('db').includes(id));
  await page
    .getByTestId('db-samples-facet-db')
    .locator(`[data-testid="db-samples-facet-value"][data-entity="${id}"]`)
    .click();
  const only = record(await dataOf(await narrowed));
  for (const row of list(only.samples)) {
    expect(str(row.entity_id), 'a sample of the chosen database').toBe(id);
  }
  await expectNoInjection(page, 'samples');
};

// ---------------------------------------------------------------------------------------------
// One database (docs/26 §2.2, §2.3)
// ---------------------------------------------------------------------------------------------

/**
 * 2.2-1: the old tab links open the tabs that replaced them (activity and blocking → sessions,
 * plans → plan changes) and the address is rewritten; the plan changes tab shows the page's
 * plan-changes answer (a row per statement, or that there is none).
 */
export const dbAreaTabLinks: DbmAreaCheck = async ({ page, seed }) => {
  const { id } = target(seed);
  await page.goto(`/databases/${id}?tab=activity`);
  await expect(page.getByTestId('dbm-view')).toHaveAttribute('data-tab', 'sessions');
  await expect.poll(() => new URL(page.url()).searchParams.get('tab')).toBe('sessions');
  await page.goto(`/databases/${id}?tab=blocking`);
  await expect(page.getByTestId('dbm-view')).toHaveAttribute('data-tab', 'sessions');
  await expect.poll(() => new URL(page.url()).searchParams.get('view')).toBe('history');
  const answer = answerOf(page, `${API}/databases/${id}/dbm/plan-changes`);
  await page.goto(`/databases/${id}?tab=plans`);
  await expect(page.getByTestId('dbm-view')).toHaveAttribute('data-tab', 'plan-changes');
  const changes = list(await dataOf(await answer));
  if (changes.length === 0) {
    await expect(page.getByTestId('dbm-plan-changes-none')).toBeVisible();
  } else {
    await expect
      .poll(() => attributes(page, 'dbm-plan-change', 'data-signature'))
      .toEqual(changes.map((c) => str(c.signature)));
  }
};

/**
 * 2.3-1: the previous-period comparison reads the same range a day earlier (two overview answers a
 * day apart) and draws it; the alert strip answers for the range (the stack seeds no database
 * alert: it says there is none).
 */
export const dbAreaCompare: DbmAreaCheck = async ({ page, seed }) => {
  const { id } = target(seed);
  const froms: number[] = [];
  const listener = (r: { url(): string; status(): number }): void => {
    const url = new URL(r.url());
    if (url.pathname === `${API}/databases/${id}/dbm/overview` && r.status() === 200) {
      froms.push(Date.parse(url.searchParams.get('from') ?? ''));
    }
  };
  page.on('response', listener);
  try {
    const bands = answerOf(page, `${API}/databases/${id}/dbm/alert-bands`);
    await page.goto(`/databases/${id}?from=now-1h&cmp=day`);
    await expect(page.getByTestId('dbm-overview-compare')).toBeVisible();
    await expect
      .poll(
        () => {
          const sorted = [...froms].sort((a, b) => a - b);
          return sorted.length >= 2 ? (sorted[sorted.length - 1] ?? 0) - (sorted[0] ?? 0) : 0;
        },
        { message: 'the overview read again a day earlier', timeout: WAIT },
      )
      .toBe(86_400_000);
    await expect(page.getByTestId('dbm-overview-load-compare')).toBeVisible();
    const answered = list(await dataOf(await bands));
    if (answered.length === 0) {
      await expect(page.getByTestId('dbm-overview-alert-strip-none')).toBeVisible();
    } else {
      await expect(
        page.getByTestId('dbm-overview-alert-strip').getByTestId('db-alert-band'),
      ).toHaveCount(answered.length);
    }
  } finally {
    page.off('response', listener);
  }
};

// ---------------------------------------------------------------------------------------------
// The overview (docs/26 §2.4)
// ---------------------------------------------------------------------------------------------

/**
 * 2.4-1: the databases line of the overview is the page's fleet status answer (critical, warning,
 * failed) and links the database overview filtered to its worst status.
 */
export const dbAreaOverviewLine: DbmAreaCheck = async ({ page }) => {
  const answer = answerOf(page, `${FLEET}/status`);
  await page.goto('/overview');
  const status = record(await dataOf(await answer));
  const statuses = record(status.statuses);
  const line = page.getByTestId('overview-database');
  await expect(line).toHaveAttribute('data-critical', str(statuses.critical));
  await expect(line).toHaveAttribute('data-warning', str(statuses.warning));
  await expect(line).toHaveAttribute('data-collection-failed', str(statuses.collection_failed));
  const worst =
    Number(statuses.critical) > 0
      ? 'critical'
      : Number(statuses.warning) > 0
        ? 'warning'
        : Number(statuses.collection_failed) > 0
          ? 'collection_failed'
          : null;
  await expect(page.getByTestId('overview-database-link')).toHaveAttribute(
    'href',
    worst === null ? /\/databases$/ : new RegExp(`/databases\\?status=${worst}$`),
  );
};

/** 1366×768: the three area screens of DB-FLEET have no horizontal scroll (docs/15 §13). */
export const dbAreaNoScroll: DbmAreaCheck = async ({ page }) => {
  await page.setViewportSize({ width: 1366, height: 768 });
  const screens = [
    ['/databases', 'db-load-db'],
    ['/databases/live', 'db-live-db'],
    ['/databases/queries?from=now-1h', 'db-queries-row'],
  ] as const;
  for (const [path, row] of screens) {
    await page.goto(path);
    // Wait for the screen's rows (the seeded target fills each), then measure.
    await expect(page.getByTestId(row).first()).toBeVisible({ timeout: WAIT });
    await expectNoHorizontalScroll(page, path);
  }
};

export const DBM_AREA_CHECKS: Readonly<Record<string, DbmAreaCheck>> = {
  dbAreaStatusBand,
  dbAreaLoadAndFilter,
  dbAreaLiveBlocker,
  dbAreaQueries,
  dbAreaSamples,
  dbAreaTabLinks,
  dbAreaCompare,
  dbAreaOverviewLine,
  dbAreaNoScroll,
};
