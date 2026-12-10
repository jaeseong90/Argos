// SPDX-License-Identifier: Apache-2.0
//
// Checks of the Database area's analysis screens (docs/26 §2.1.4 to §2.1.6, §2.2, §2.3, ADR-0011
// C-326): the named checks of required/dbm-area.yaml owned by DB-ANALYSIS and of specs/
// dbm-analysis.spec.ts (T-E2E-dbanalysis-1 ..). The data is the stack's monitored PostgreSQL
// target (e2e/stack/seed/dbmTarget.ts, manifest `dbm`): a pgbench workload and one session that
// holds a row lock in a transaction that never ends, blocking another.
//
// Every value on a screen is compared with what the real server said in the same test: the answer
// the page itself received (armed before the navigation) and, for what does not move between two
// reads (which databases, how many were evaluated), the API asked the same question again as the
// page's role. Events, stored recommendations and plan changes may be empty on a fresh stack: the
// checks then require the screen to say so instead of rows.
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
} from './ndmChecks';

/** The check context of checks.ts (structurally; this file does not import it). */
export interface DbmAnalysisCheckContext {
  readonly page: Page;
  readonly seed: SeedManifest;
  readonly apiAs: (role: Role) => Promise<ApiSession>;
  readonly role: Role | null;
}

type DbmAnalysisCheck = (ctx: DbmAnalysisCheckContext) => Promise<void>;

const API = '/api/v1';
const FLEET = `${API}/databases/dbm/fleet`;
const WAIT = 60_000;
const DAY = 86_400_000;
const WAIT_GROUPS = ['cpu', 'io', 'lock', 'commit_log', 'network', 'other'] as const;

function record(value: unknown): Record<string, unknown> {
  return typeof value === 'object' && value !== null ? (value as Record<string, unknown>) : {};
}

function list(value: unknown): Record<string, unknown>[] {
  return Array.isArray(value) ? value.map(record) : [];
}

function str(value: unknown): string {
  return typeof value === 'string' ? value : typeof value === 'number' ? String(value) : '';
}

function msOf(value: unknown): string {
  return typeof value === 'string' ? String(Date.parse(value)) : str(value);
}

function roleOf(ctx: DbmAnalysisCheckContext): Role {
  return ctx.role ?? 'viewer';
}

async function attributes(page: Page, testId: string, ...names: string[]): Promise<string[]> {
  return page
    .getByTestId(testId)
    .evaluateAll(
      (els, attrs) => els.map((el) => attrs.map((a) => el.getAttribute(a) ?? '').join('|')),
      names,
    );
}

// ---------------------------------------------------------------------------------------------
// Changes /databases/events (docs/26 §2.1.4)
// ---------------------------------------------------------------------------------------------

/**
 * 2.1.4-1: the rows are the page's events answer in its order (type, database, time) and the
 * density band is its buckets; a type in the URL asks the server for that type only; the API asked
 * again agrees on how many databases are in scope.
 */
export const dbAnalysisEvents: DbmAnalysisCheck = async (ctx) => {
  const { page } = ctx;
  const answer = answerOf(page, `${FLEET}/events`, (q) => !q.has('type'));
  await page.goto('/databases/events?from=now-24h');
  const response = await answer;
  const events = record(await dataOf(response));
  const items = list(events.items);
  await expect(page.getByTestId('db-events-page')).toBeVisible();
  if (items.length === 0) {
    await expect(page.getByTestId('db-events-none')).toBeVisible({ timeout: WAIT });
  } else {
    await expect
      .poll(() => attributes(page, 'db-event-row', 'data-type', 'data-entity', 'data-ts'), {
        message: 'the rows = the events answer',
        timeout: WAIT,
      })
      .toEqual(items.map((e) => `${str(e.type)}|${str(e.entity_id)}|${msOf(e.ts)}`));
    await expect
      .poll(() => attributes(page, 'db-events-bucket', 'data-ts', 'data-total'), {
        message: 'the density band = the answer buckets',
        timeout: WAIT,
      })
      .toEqual(list(events.density).map((b) => `${msOf(b.ts)}|${str(b.total)}`));
  }
  const typed = answerOf(page, `${FLEET}/events`, (q) => q.get('type') === 'deadlock');
  await page.goto('/databases/events?from=now-24h&type=deadlock');
  for (const row of list(record(await dataOf(await typed)).items)) {
    expect(str(row.type), 'a row of the asked type').toBe('deadlock');
  }
  const again = record(await sameQuestion(await ctx.apiAs(roleOf(ctx)), response));
  expect(again.databases, 'databases in scope (the same question)').toBe(events.databases);
  await expectNoInjection(page, 'changes');
};

// ---------------------------------------------------------------------------------------------
// Recommendations /databases/recommendations (docs/26 §2.1.6, §2.6)
// ---------------------------------------------------------------------------------------------

/**
 * 2.1.6-1: the rows are the page's stored recommendations answer in its order; the open counts by
 * kind are the answer's; the API asked again agrees on how many databases were evaluated.
 */
export const dbAnalysisRecommendations: DbmAnalysisCheck = async (ctx) => {
  const { page } = ctx;
  const answer = answerOf(page, `${FLEET}/recommendations`, (q) => q.get('state') === 'all');
  await page.goto('/databases/recommendations?rstate=all');
  const response = await answer;
  const recs = record(await dataOf(response));
  const items = list(recs.items);
  await expect(page.getByTestId('db-recs-page')).toBeVisible();
  if (items.length === 0) {
    await expect(page.getByTestId('db-recs-none')).toBeVisible({ timeout: WAIT });
  } else {
    await expect
      .poll(() => attributes(page, 'db-rec-row', 'data-entity', 'data-kind', 'data-state'), {
        message: 'the rows = the recommendations answer',
        timeout: WAIT,
      })
      .toEqual(items.map((r) => `${str(r.entity_id)}|${str(r.kind)}|${str(r.state)}`));
  }
  const open = Object.entries(record(recs.open_by_kind)).filter(([, n]) => Number(n) > 0);
  for (const [kind, n] of open) {
    await expect(
      page.locator(`[data-testid="db-recs-open-kind"][data-kind="${kind}"]`),
      `open ${kind}`,
    ).toHaveAttribute('data-count', str(n));
  }
  await expect(page.getByTestId('db-recs-coverage')).toContainText(
    `${str(recs.evaluated)} of ${str(recs.databases)}`,
  );
  const again = record(await sameQuestion(await ctx.apiAs(roleOf(ctx)), response));
  expect(
    Number(again.evaluated) + Number(again.unevaluated),
    'evaluated and not evaluated = databases in scope (the same question)',
  ).toBe(Number(recs.databases));
  await expectNoInjection(page, 'recommendations');
};

// ---------------------------------------------------------------------------------------------
// Analysis /databases/analysis (docs/26 §2.1.5)
// ---------------------------------------------------------------------------------------------

/**
 * 2.1.5-1: the day view's rows are the page's day answer (the busy target among them), each hour
 * the sum of its wait groups, the peak marked; the hour detail's top queries are the queries
 * answer for that hour and database.
 */
export const dbAnalysisDay: DbmAnalysisCheck = async (ctx) => {
  const { page, seed } = ctx;
  const { id } = target(seed);
  const answer = answerOf(page, `${FLEET}/analysis/day`);
  const top = answerOf(page, `${FLEET}/queries`, (q) => q.get('limit') === '10');
  // Only read when the day has a peak (the hour detail opens at it).
  top.catch(() => undefined);
  await page.goto('/databases/analysis?view=day');
  const day = record(await dataOf(await answer));
  const series = list(day.series);
  await expect
    .poll(() => attributes(page, 'db-day-row', 'data-entity'), {
      message: 'the rows = the day answer',
      timeout: WAIT,
    })
    .toEqual(series.map((s) => str(s.entity_id)));
  expect(
    list(day.databases).map((d) => str(d.entity_id)),
    'the busy target is among the databases of the day',
  ).toContain(id);
  const busy = series.find((s) => str(s.entity_id) === id);
  const hours = (day.hours as unknown[]).map(msOf);
  const expected = hours.map((h, i) => {
    let any = false;
    let total = 0;
    for (const g of WAIT_GROUPS) {
      const v = (record(busy?.load)[g] as (number | null)[] | undefined)?.[i];
      if (typeof v === 'number') {
        any = true;
        total += v;
      }
    }
    return `${h}|${any ? total.toFixed(6) : ''}`;
  });
  const shown = await page
    .locator(`[data-testid="db-day-row"][data-entity="${id}"]`)
    .getByTestId('db-day-hour')
    .evaluateAll((els) =>
      els.map((el) => {
        const total = el.getAttribute('data-total') ?? '';
        return `${el.getAttribute('data-hour') ?? ''}|${total === '' ? '' : Number(total).toFixed(6)}`;
      }),
    );
  expect(shown, 'each hour = the sum of its wait groups').toEqual(expected);
  const peak = day.peak === null ? null : record(day.peak);
  if (peak !== null) {
    await expect(
      page.locator(
        `[data-testid="db-day-row"][data-entity="${str(peak.entity_id)}"] [data-peak="true"]`,
      ),
    ).toHaveAttribute('data-hour', msOf(peak.ts));
    const rows = list(record(await dataOf(await top)).rows).filter((r) => r.other !== true);
    if (rows.length > 0) {
      await expect
        .poll(() => attributes(page, 'db-hour-top-row', 'data-sig'), {
          message: 'the hour top = the queries answer of the peak hour',
          timeout: WAIT,
        })
        .toEqual(rows.map((r) => str(r.signature)));
    }
    await expect(page.getByTestId('db-hour-blocked')).toBeVisible();
  }
  await expectNoInjection(page, 'day summary');
};

/**
 * 2.1.5-2: compare asks for the same length a week earlier; its database and query rows are the
 * compare answer in its order with the answer's change kind.
 */
export const dbAnalysisCompare: DbmAnalysisCheck = async ({ page }) => {
  const answer = answerOf(page, `${FLEET}/analysis/compare`);
  await page.goto('/databases/analysis?view=compare&from=now-1h');
  const response = await answer;
  const url = new URL(response.url());
  const from = Date.parse(url.searchParams.get('from') ?? '');
  const baseFrom = Date.parse(url.searchParams.get('base_from') ?? '');
  expect(from - baseFrom, 'the base is a week earlier').toBe(7 * DAY);
  const compare = record(await dataOf(response));
  const load = list(compare.load);
  await expect
    .poll(() => attributes(page, 'db-compare-load-row', 'data-entity'), {
      message: 'the database rows = the compare answer',
      timeout: WAIT,
    })
    .toEqual(load.map((l) => str(l.entity_id)));
  const queries = list(compare.queries);
  await expect
    .poll(
      () => attributes(page, 'db-compare-query-row', 'data-entity', 'data-sig', 'data-change'),
      {
        message: 'the query rows = the compare answer',
        timeout: WAIT,
      },
    )
    .toEqual(queries.map((q) => `${str(q.entity_id)}|${str(q.signature)}|${str(q.change)}`));
  await expectNoInjection(page, 'compare');
};

/** 2.1.5-3: the plan changes are the page's plan-changes answer, or the screen says none. */
export const dbAnalysisPlans: DbmAnalysisCheck = async ({ page }) => {
  const answer = answerOf(page, `${FLEET}/analysis/plan-changes`);
  await page.goto('/databases/analysis?view=plans');
  const items = list(record(await dataOf(await answer)).items);
  if (items.length === 0) {
    await expect(page.getByTestId('db-plans-none')).toBeVisible({ timeout: WAIT });
  } else {
    await expect
      .poll(() => attributes(page, 'db-plan-row', 'data-entity', 'data-sig'), {
        message: 'the rows = the plan-changes answer',
        timeout: WAIT,
      })
      .toEqual(items.map((c) => `${str(c.entity_id)}|${str(c.signature)}`));
  }
  await expectNoInjection(page, 'plan changes');
};

// ---------------------------------------------------------------------------------------------
// One database (docs/26 §2.2, §2.3)
// ---------------------------------------------------------------------------------------------

/**
 * 2.2-2: the sessions history lists the minutes the blocking answer counts blocked sessions in
 * (the seed's lock wait among them), most first; one opens its most blocked snapshot (the
 * most-blocked answer for that minute) and the sessions view at that snapshot.
 */
export const dbAnalysisBlockedMinutes: DbmAnalysisCheck = async ({ page, seed }) => {
  const { id } = target(seed);
  const answer = answerOf(page, `${API}/databases/${id}/dbm/blocking`);
  await page.goto(`/databases/${id}?tab=sessions&view=history&from=now-1h`);
  const blocking = record(await dataOf(await answer));
  const buckets = (blocking.buckets as unknown[]).map((b) => Number(msOf(b)));
  const blocked = blocking.blocked_sessions as (number | null)[];
  const expected = buckets
    .map((ts, i) => ({ ts, n: blocked[i] ?? 0 }))
    .filter((m) => m.n > 0)
    .sort((a, b) => b.n - a.n || b.ts - a.ts)
    .slice(0, 12)
    .map((m) => String(m.ts));
  expect(expected.length, 'the seed blocks a session in the last hour').toBeGreaterThan(0);
  const block = page.getByTestId('dbm-blocked-minutes');
  await expect
    .poll(() => attributes(page, 'dbm-blocked-minute', 'data-ts'), {
      message: 'the minutes = the blocking answer, most blocked first',
      timeout: WAIT,
    })
    .toEqual(expected);
  const most = answerOf(page, `${API}/databases/${id}/dbm/activity/most-blocked`);
  await block.getByTestId('dbm-blocked-minute').first().click();
  const snapshot = record(record(await dataOf(await most)).snapshot);
  expect(Number(snapshot.blocked), 'the most blocked snapshot of that minute').toBeGreaterThan(0);
  await expect(block.getByTestId('dbm-blocked-minute-snapshot')).toHaveAttribute(
    'data-ts',
    msOf(snapshot.ts),
  );
  await block.getByTestId('dbm-blocked-minute-open').click();
  await expect
    .poll(
      () => {
        const q = new URL(page.url()).searchParams;
        return q.get('view') !== 'history' && q.get('at') !== null;
      },
      { message: 'the sessions view at the snapshot (view and at in the URL)', timeout: WAIT },
    )
    .toBe(true);
};

/**
 * 2.2-3: the stored recommendations of the target are the page's recommendations answer (open
 * ones, then all of them on request).
 */
export const dbAnalysisDbRecommendations: DbmAnalysisCheck = async ({ page, seed }) => {
  const { id } = target(seed);
  const path = `${API}/databases/${id}/dbm/recommendations`;
  const answer = answerOf(page, path, (q) => (q.get('state') ?? 'open') === 'open');
  await page.goto(`/databases/${id}?tab=recommendations`);
  const open = list(await dataOf(await answer));
  await expect(page.getByTestId('dbm-recommendations-state')).toBeVisible({ timeout: WAIT });
  await expect(page.getByTestId('dbm-recommendation')).toHaveCount(open.length, { timeout: WAIT });
  const all = answerOf(page, path, (q) => q.get('state') === 'all');
  await page.getByTestId('dbm-recommendations-state').getByRole('radio', { name: 'All' }).click();
  const every = list(await dataOf(await all));
  await expect(page.getByTestId('dbm-recommendation')).toHaveCount(every.length, { timeout: WAIT });
  expect(every.length, 'all includes the open ones').toBeGreaterThanOrEqual(open.length);
  await expectNoInjection(page, 'database recommendations');
};

/**
 * 2.3-2: the busy statement's blocking history is the page's blocking answer: both sides' counts,
 * the statements on the other side of its locks, or that it took part in none.
 */
export const dbAnalysisQueryBlocking: DbmAnalysisCheck = async ({ page, seed }) => {
  const { id, signature } = target(seed);
  const answer = answerOf(page, `${API}/databases/${id}/dbm/queries/${signature}/blocking`);
  await page.goto(`/databases/${id}/queries/${signature}?from=now-1h`);
  const blocking = record(await dataOf(await answer));
  const card = page.getByTestId('dbm-query-blocking');
  await expect(card).toBeVisible({ timeout: WAIT });
  const samples =
    Number(record(blocking.blocked).samples) + Number(record(blocking.blocking).samples);
  if (samples === 0) {
    await expect(card.getByTestId('dbm-query-blocking-none')).toBeVisible();
  } else {
    await expect
      .poll(() => attributes(page, 'dbm-query-counterpart', 'data-role'), { timeout: WAIT })
      .toEqual(list(blocking.counterparts).map((c) => str(c.role)));
  }
  await expectNoInjection(page, 'query blocking');
};

/** 1366×768: the changes, analysis and recommendations screens have no horizontal scroll. */
export const dbAnalysisNoScroll: DbmAnalysisCheck = async ({ page }) => {
  await page.setViewportSize({ width: 1366, height: 768 });
  const screens = [
    ['/databases/events?from=now-24h', 'db-events-card'],
    ['/databases/analysis?view=day', 'db-day-card'],
    ['/databases/analysis?view=compare&from=now-1h', 'db-compare-read'],
    ['/databases/recommendations', 'db-recs-card'],
  ] as const;
  for (const [path, ready] of screens) {
    await page.goto(path);
    await expect(page.getByTestId(ready).first()).toBeVisible({ timeout: WAIT });
    await expectNoHorizontalScroll(page, path);
  }
};

export const DBM_ANALYSIS_CHECKS: Readonly<Record<string, DbmAnalysisCheck>> = {
  dbAnalysisEvents,
  dbAnalysisRecommendations,
  dbAnalysisDay,
  dbAnalysisCompare,
  dbAnalysisPlans,
  dbAnalysisBlockedMinutes,
  dbAnalysisDbRecommendations,
  dbAnalysisQueryBlocking,
  dbAnalysisNoScroll,
};
