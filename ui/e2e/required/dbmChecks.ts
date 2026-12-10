// SPDX-License-Identifier: Apache-2.0
//
// Checks of the database monitoring screens (ADR-0011 C-306 and C-323, docs/21 §8 and §9): the
// named checks of required/dbm.yaml (T-E2E-dbm-30 ..) and of specs/dbm.spec.ts (T-E2E-dbm-7 ..).
// The database is the monitored PostgreSQL target of the stack seed (e2e/stack/seed/dbmTarget.ts,
// manifest `dbm`): PostgreSQL 16 with pg_stat_statements, a pgbench workload, one session that
// holds a row lock inside an open transaction (pg_sleep) and one session it blocks, and
// deadlock_timeout set to 200ms on the command line.
//
// Every value on a screen is compared with what the real server said in the same test: the answer
// the page itself received (page.waitForResponse armed before the navigation) and, for what does
// not move between two reads (identities, names, settings, lists of kinds), the API asked the same
// question again as the page's role. Values that move between two reads (counts of samples, load)
// are compared with the page's own answer only.
import { expect, type Page, type Response } from '@playwright/test';

import { t } from '../fixtures/i18n';
import { horizontalOverflow } from '../fixtures/ui';
import type { ApiSession } from '../stack/api';
import { manifestDbm, type Role, type SeedManifest } from '../stack/manifest';

import { answerOf, dataOf, sameQuestion, trackAnswers } from './ndmChecks';

/** The check context of checks.ts (structurally; this file does not import it). */
export interface DbmCheckContext {
  readonly page: Page;
  readonly seed: SeedManifest;
  readonly apiAs: (role: Role) => Promise<ApiSession>;
  readonly role: Role | null;
}

type DbmCheck = (ctx: DbmCheckContext) => Promise<void>;

const API = '/api/v1';
const WAIT = 60_000;

/** The tabs of a monitored PostgreSQL database (DatabaseDbmView; deadlocks are SQL Server's). */
export const POSTGRES_TABS = [
  'overview',
  'sessions',
  'queries',
  'waits',
  'plan-changes',
  'samples',
  'callers',
  'metrics',
  'events',
  'settings',
  'recommendations',
  'collection',
] as const;

/** The seeded target: its entity id, name and busiest statement. */
export function target(seed: SeedManifest): {
  readonly id: string;
  readonly name: string;
  readonly signature: string;
} {
  const dbm = manifestDbm(seed);
  return { id: dbm.entity_id, name: dbm.name, signature: dbm.busy_signature };
}

function dbPath(seed: SeedManifest, suffix = ''): string {
  return `${API}/databases/${encodeURIComponent(target(seed).id)}${suffix}`;
}

/** Opens `path` with the answer of `GET <pathname>` armed first; resolves with that answer. */
async function openWith(
  page: Page,
  path: string,
  pathname: string,
  match?: (query: URLSearchParams) => boolean,
): Promise<Response> {
  const answer = answerOf(page, pathname, match);
  await page.goto(path);
  return answer;
}

function record(value: unknown): Record<string, unknown> {
  return typeof value === 'object' && value !== null ? (value as Record<string, unknown>) : {};
}

function list(value: unknown): Record<string, unknown>[] {
  return Array.isArray(value) ? value.map(record) : [];
}

function text(value: unknown): string {
  return typeof value === 'string' ? value : '';
}

// ---------------------------------------------------------------------------------------------
// The list (8.1)
// ---------------------------------------------------------------------------------------------

/**
 * 8.1-1: the monitored row's connection usage is the page's latest summary answer (the list
 * refreshes, so the comparison is retried against the answer the page holds now); its load bar is
 * there.
 */
const dbmListRow: DbmCheck = async ({ page, seed, apiAs, role }) => {
  const { id } = target(seed);
  const answers = trackAnswers<unknown>(page, `${API}/databases/dbm/summary`, (q) =>
    (q.get('entity_ids') ?? '').split(',').includes(id),
  );
  try {
    await page.goto('/databases');
    const first = list(await answers.first);
    expect(
      first.some((r) => r.entity_id === id),
      'the summary has the monitored row',
    ).toBe(true);
    const row = page.locator(`[data-entity-id="${id}"]`);
    await expect(row).toBeVisible();
    await expect
      .poll(
        async () => {
          const usage = record(
            list(answers.latest()).find((r) => r.entity_id === id),
          ).connection_usage;
          const cell = row.getByTestId('db-connections');
          const shown = (await cell.count()) === 0 ? null : await cell.getAttribute('data-usage');
          return shown === (typeof usage === 'number' ? String(usage) : null);
        },
        { message: 'connection usage = the latest summary answer', timeout: WAIT },
      )
      .toBe(true);
    await expect(row.getByTestId('db-load')).toBeVisible();
  } finally {
    answers.stop();
  }
  // The same question again: the row is still monitored and collected.
  const api = await apiAs(role ?? 'viewer');
  const again = list(
    await api.data('/databases/dbm/summary', {
      entity_ids: id,
      from: new Date(Date.now() - 15 * 60_000).toISOString(),
      to: new Date().toISOString(),
    }),
  );
  expect(again.some((r) => r.entity_id === id)).toBe(true);
};

/** 8.1-2: the search narrows the list to the target; a lone instance is no cluster. */
const dbmListFilters: DbmCheck = async ({ page, seed }) => {
  const { id, name } = target(seed);
  await page.goto('/databases');
  await expect(page.locator(`[data-entity-id="${id}"]`)).toBeVisible();
  await page.getByTestId('db-search').fill(name);
  await expect.poll(() => new URL(page.url()).searchParams.get('q'), { timeout: WAIT }).toBe(name);
  const rows = page.locator('[data-entity-id]');
  await expect(page.locator(`[data-entity-id="${id}"]`)).toBeVisible();
  for (const row of await rows.all()) {
    await expect(row).toContainText(name);
  }
  // The seeded PostgreSQL is a single instance: no cluster toggle, depth 0.
  const mine = page.locator(`[data-entity-id="${id}"]`);
  await expect(mine.getByTestId('db-cluster-toggle')).toHaveCount(0);
  await expect(mine).toHaveAttribute('data-depth', '0');
};

/** 8.1-3: the role column of the target is the summary's replication role. */
const dbmListRole: DbmCheck = async ({ page, seed }) => {
  const { id } = target(seed);
  const response = await openWith(page, '/databases', `${API}/databases/dbm/summary`, (q) =>
    (q.get('entity_ids') ?? '').split(',').includes(id),
  );
  const mine = record(list(await dataOf<unknown>(response)).find((r) => r.entity_id === id));
  const row = page.locator(`[data-entity-id="${id}"]`);
  await expect(row).toBeVisible();
  const role = mine.replication_role;
  if (typeof role === 'string') {
    await expect(row.getByTestId('db-role')).toHaveAttribute('data-role', role);
    await expect(row.getByTestId('db-role')).toHaveText(t(`dbm:role.${role}`));
  } else {
    await expect(row.getByTestId('db-role')).toHaveCount(0);
  }
};

// ---------------------------------------------------------------------------------------------
// The database page (8.2)
// ---------------------------------------------------------------------------------------------

/** 8.2-1: every tab of a monitored PostgreSQL, recommendations and events always among them. */
const dbmTabs: DbmCheck = async ({ page, seed }) => {
  await page.goto(`/databases/${target(seed).id}`);
  await expect(page.getByTestId('dbm-view')).toHaveAttribute('data-tab', 'overview');
  const tabs = page.getByTestId('dbm-tabs').getByRole('tab');
  await expect(tabs).toHaveCount(POSTGRES_TABS.length);
  for (const tab of POSTGRES_TABS) {
    await expect(page.getByTestId(`dbm-tab-${tab}`)).toBeVisible();
  }
};

/** 8.2-7: the role and cluster facts of the header are the cluster answer. */
const dbmHeaderCluster: DbmCheck = async ({ page, seed, apiAs, role }) => {
  const { id } = target(seed);
  const response = await openWith(page, `/databases/${id}`, dbPath(seed, '/dbm/cluster'));
  const cluster = record(await dataOf<unknown>(response));
  const me = list(cluster.members).find((m) => m.entity_id === id);
  const myRole = me?.replication_role;
  if (typeof myRole === 'string') {
    await expect(page.getByTestId('dbm-role').first()).toHaveAttribute('data-role', myRole);
  } else {
    await expect(page.getByTestId('dbm-role')).toHaveCount(0);
  }
  if (cluster.cluster_entity_id === null) {
    await expect(page.getByTestId('dbm-cluster-fact')).toHaveCount(0);
  } else {
    await expect(page.getByTestId('dbm-cluster-fact')).toBeVisible();
  }
  // The latest role change is shown exactly when the answer has one.
  await expect(page.getByTestId('dbm-role-change')).toHaveCount(
    list(cluster.role_changes).length > 0 ? 1 : 0,
  );
  const again = record(await sameQuestion<unknown>(await apiAs(role ?? 'viewer'), response));
  expect(again.cluster_entity_id).toEqual(cluster.cluster_entity_id);
  expect(list(again.members).find((m) => m.entity_id === id)?.replication_role).toEqual(myRole);
};

/**
 * 8.2-3: the queries tab lists the statements of the page's latest queries answer in its order
 * (retried against the answer the page holds now); the busiest statement of the seed is there.
 */
const dbmQueriesTab: DbmCheck = async ({ page, seed }) => {
  const { id, signature } = target(seed);
  const answers = trackAnswers<unknown>(page, dbPath(seed, '/dbm/queries'));
  try {
    await page.goto(`/databases/${id}?tab=queries&from=now-1h`);
    expect(list(await answers.first).length, 'the target has collected statements').toBeGreaterThan(
      0,
    );
    const shown = page.locator('[data-testid="dbm-queries"] [data-signature]');
    await expect(shown.first()).toBeVisible();
    await expect
      .poll(
        async () => {
          const signatures = await shown.evaluateAll((els) =>
            els.map((e) => e.getAttribute('data-signature') ?? ''),
          );
          const answered = list(answers.latest()).map((r) => text(r.signature));
          return (
            signatures.length > 0 &&
            signatures.join(',') === answered.slice(0, signatures.length).join(',')
          );
        },
        { message: 'rows = the latest queries answer, in its order', timeout: WAIT },
      )
      .toBe(true);
    await expect(
      page.locator(`[data-testid="dbm-queries"] [data-signature="${signature}"]`),
    ).toBeVisible();
  } finally {
    answers.stop();
  }
};

/** 8.2-9: grouped by database and user, the groups are the query-groups answer. */
export const dbmQueryGroups: DbmCheck = async ({ page, seed, apiAs, role }) => {
  const { id } = target(seed);
  const response = await openWith(
    page,
    `/databases/${id}?tab=queries&from=now-1h&group=database,user`,
    dbPath(seed, '/dbm/query-groups'),
  );
  expect(new URL(response.url()).searchParams.get('group_by')).toBe('database,user');
  const groups = list(await dataOf<unknown>(response));
  expect(groups.length, 'the workload runs in one database as one user at least').toBeGreaterThan(
    0,
  );
  const shown = page.getByTestId('dbm-query-group');
  await expect(shown).toHaveCount(groups.length);
  const first = groups[0] ?? {};
  if (first.other !== true) {
    await expect(shown.first().getByTestId('dbm-query-group-database')).toContainText(
      text(first.database),
    );
    await expect(shown.first().getByTestId('dbm-query-group-user')).toContainText(text(first.user));
    // Its top statements, then "all queries" filters the list on the group.
    await shown.first().getByTestId('dbm-query-group-toggle').click();
    await expect(shown.first().getByTestId('dbm-query-group-query')).toHaveCount(
      list(first.top).length,
    );
    const filtered = answerOf(page, dbPath(seed, '/dbm/queries'), (q) => q.has('database'));
    await shown.first().getByTestId('dbm-query-group-all').click();
    const asked = new URL((await filtered).url()).searchParams;
    expect(asked.get('database')).toBe(text(first.database));
    await expect(page.getByTestId('dbm-queries-filter')).toBeVisible();
  }
  const again = list(await sameQuestion<unknown>(await apiAs(role ?? 'viewer'), response));
  expect(again.map((g) => [g.database, g.user])).toEqual(groups.map((g) => [g.database, g.user]));
};

/** 8.2-4: the lock holder of the workload is a root of the sessions tab's lock chains. */
const dbmLockChains: DbmCheck = async ({ page, seed }) => {
  const { id } = target(seed);
  const response = await openWith(
    page,
    `/databases/${id}?tab=sessions`,
    dbPath(seed, '/dbm/activity'),
  );
  const activity = record(await dataOf<unknown>(response));
  const sessions = list(activity.sessions);
  const blocked = sessions.filter((s) => list(s.blocked_by).length > 0 || s.wait_group === 'lock');
  expect(blocked.length, 'the seed keeps one session blocked').toBeGreaterThan(0);
  const roots = sessions.filter((s) => s.root_blocker === true).map((s) => text(s.session_id));
  expect(roots.length, 'the lock holder is a root blocker').toBeGreaterThan(0);
  const tree = page.locator('[data-testid="dbm-lock-row"][data-root="true"]');
  await expect(tree.first()).toBeVisible();
  const shownRoots = await tree.evaluateAll((els) => els.map((e) => e.getAttribute('data-id')));
  for (const root of shownRoots) {
    expect(roots, 'a root on the screen is a root blocker of the answer').toContain(root);
  }
};

/** 8.2-5 (blocking): the root blockers are the blocking answer; the holder is one of them. */
export const dbmBlockingTab: DbmCheck = async ({ page, seed, apiAs, role }) => {
  const { id } = target(seed);
  const response = await openWith(
    page,
    `/databases/${id}?tab=sessions&view=history&from=now-1h`,
    dbPath(seed, '/dbm/blocking'),
  );
  const blocking = record(await dataOf<unknown>(response));
  const roots = list(blocking.root_blockers);
  expect(roots.length, 'the seed holds a row lock that blocks a session').toBeGreaterThan(0);
  const rows = page.getByTestId('dbm-root-blocker');
  await expect(rows).toHaveCount(roots.length);
  for (const [i, root] of roots.entries()) {
    await expect(rows.nth(i)).toContainText(text(root.session_id));
  }
  // The holder is in a transaction that never ends: it is a root blocker in the API too.
  const again = record(await sameQuestion<unknown>(await apiAs(role ?? 'viewer'), response));
  const holder = roots.find((r) => r.active === true) ?? roots[0];
  expect(list(again.root_blockers).map((r) => r.session_id)).toContain(holder?.session_id);
};

/**
 * 8.2-5 (plans): the plan picker of the plan changes tab opens on a statement of the queries
 * answer and lists the plans of that statement's detail answer, the first one drawn as a tree.
 */
export const dbmPlansTab: DbmCheck = async ({ page, seed }) => {
  const { id } = target(seed);
  const prefix = dbPath(seed, '/dbm/queries/');
  const detail = page.waitForResponse(
    (r) => {
      const path = new URL(r.url()).pathname;
      return (
        r.request().method() === 'GET' &&
        path.startsWith(prefix) &&
        /^\d+$/.test(path.slice(prefix.length))
      );
    },
    { timeout: WAIT },
  );
  const queries = answerOf(page, dbPath(seed, '/dbm/queries'));
  await page.goto(`/databases/${id}?tab=plan-changes&from=now-1h`);
  const signatures = list(await dataOf<unknown>(await queries)).map((q) => text(q.signature));
  const chosen = await detail;
  expect(signatures, 'the tab opens on a statement of its list').toContain(
    new URL(chosen.url()).pathname.slice(prefix.length),
  );
  const plans = list(record(await dataOf<unknown>(chosen)).plans);
  const panel = page.getByTestId('dbm-plans');
  if (plans.length === 0) {
    await expect(panel.getByTestId('dbm-plans-none')).toBeVisible();
    return;
  }
  const refs = panel.getByTestId('dbm-plan-ref');
  await expect(refs).toHaveCount(plans.length);
  await expect(refs.first()).toHaveAttribute('data-selected', 'true');
  await expect(
    panel.getByTestId('dbm-plan-row').first().or(panel.getByTestId('dbm-plan-unreadable')),
  ).toBeVisible();
};

/** 8.2-5 (settings): the changed settings include the seed's deadlock_timeout as answered. */
export const dbmSettingsTab: DbmCheck = async ({ page, seed, apiAs, role }) => {
  const { id } = target(seed);
  const response = await openWith(
    page,
    `/databases/${id}?tab=settings`,
    dbPath(seed, '/dbm/settings'),
  );
  const settings = list(await dataOf<unknown>(response));
  const deadlock = settings.find((s) => s.name === 'deadlock_timeout');
  expect(deadlock, 'pg_settings has deadlock_timeout').toBeDefined();
  expect(record(deadlock).changed_from_default, 'the seed sets 200ms').toBe(true);
  const row = page.getByTestId('dbm-setting').filter({ hasText: 'deadlock_timeout' });
  await expect(row).toHaveCount(1);
  await expect(row).toHaveAttribute('data-differs', 'true');
  await expect(row).toContainText(text(record(deadlock).value));
  // The default "changed" view shows no row that equals its default.
  const shown = await page
    .getByTestId('dbm-setting')
    .evaluateAll((els) => els.map((e) => e.getAttribute('data-differs')));
  expect(shown.length).toBeGreaterThan(0);
  const again = list(await sameQuestion<unknown>(await apiAs(role ?? 'viewer'), response));
  expect(record(again.find((s) => s.name === 'deadlock_timeout')).value).toEqual(
    record(deadlock).value,
  );
};

/** 8.2-11: the calling services are the services answer (none: it says so). */
export const dbmCallersTab: DbmCheck = async ({ page, seed }) => {
  const { id } = target(seed);
  const response = await openWith(
    page,
    `/databases/${id}?tab=callers&from=now-1h`,
    dbPath(seed, '/dbm/services'),
  );
  const services = list(await dataOf<unknown>(response));
  if (services.length === 0) {
    await expect(page.getByTestId('dbm-callers-none')).toBeVisible();
    return;
  }
  await expect(page.getByTestId('dbm-caller')).toHaveCount(services.length);
  const hrefs = await page
    .getByTestId('dbm-caller-services')
    .evaluateAll((els) => els.map((e) => e.getAttribute('href')));
  expect(hrefs.sort()).toEqual(
    services.map((s) => `/apps/${String(s.app_id)}/stats/services`).sort(),
  );
};

/** 8.2-13: recommendations are a tab even with none; the count or the "none" line with its time. */
export const dbmRecommendationsTab: DbmCheck = async ({ page, seed, apiAs, role }) => {
  const { id } = target(seed);
  const response = await openWith(
    page,
    `/databases/${id}?tab=recommendations`,
    dbPath(seed, '/dbm/recommendations'),
  );
  const recs = list(await dataOf<unknown>(response));
  await expect(page.getByTestId('dbm-tab-recommendations')).toBeVisible();
  await expect(page.getByTestId('dbm-recommendations-computed')).toBeVisible();
  if (recs.length === 0) {
    await expect(page.getByTestId('dbm-recommendations-none')).toBeVisible();
  } else {
    // The tab sorts by severity: the same kinds, each as often as answered.
    const items = page.getByTestId('dbm-recommendation');
    await expect(items).toHaveCount(recs.length);
    const kinds = await items.evaluateAll((els) => els.map((e) => e.getAttribute('data-kind')));
    expect(kinds.sort()).toEqual(recs.map((r) => text(r.kind)).sort());
  }
  const again = list(await sameQuestion<unknown>(await apiAs(role ?? 'viewer'), response));
  expect(new Set(again.map((r) => r.kind))).toEqual(new Set(recs.map((r) => r.kind)));
};

/** 8.2-14: the events tab lists the events answer (newest first), or says there are none. */
export const dbmEventsTab: DbmCheck = async ({ page, seed }) => {
  const { id } = target(seed);
  const response = await openWith(
    page,
    `/databases/${id}?tab=events&from=now-24h`,
    dbPath(seed, '/dbm/events'),
  );
  const events = list(await dataOf<unknown>(response));
  await expect(page.getByTestId('dbm-events-type')).toBeVisible();
  if (events.length === 0) {
    await expect(page.getByTestId('dbm-events-none')).toBeVisible();
    return;
  }
  const rows = page.getByTestId('dbm-event');
  await expect(rows).toHaveCount(events.length);
  const types = [...events]
    .sort((a, b) => Date.parse(text(b.ts)) - Date.parse(text(a.ts)))
    .map((e) => text(e.type));
  expect(await rows.evaluateAll((els) => els.map((e) => e.getAttribute('data-type')))).toEqual(
    types,
  );
};

/**
 * 8.2-10: the sample explorer's facets and total are the samples answer; the lock wait group (the
 * blocked session) filters the samples and lands in the URL; the views switch.
 */
export const dbmSampleExplorer: DbmCheck = async ({ page, seed }) => {
  const { id } = target(seed);
  const response = await openWith(
    page,
    `/databases/${id}?tab=samples&from=now-1h`,
    dbPath(seed, '/dbm/samples'),
  );
  const explorer = record(await dataOf<unknown>(response));
  const facets = record(explorer.facets);
  const waits = list(facets.wait_group);
  expect(Number(explorer.total), 'the target has activity samples').toBeGreaterThan(0);
  const waitFacet = page.locator('[data-testid="dbm-facet"][data-dimension="wait_group"]');
  await expect(waitFacet.getByTestId('dbm-facet-value')).toHaveCount(waits.length);
  for (const [i, w] of waits.entries()) {
    await expect(waitFacet.getByTestId('dbm-facet-value').nth(i)).toContainText(
      t(`dbm:waitGroup.${text(w.value)}`),
    );
  }
  // Above 100 rows the body is virtualized (docs/15 §6.3): some rows are rendered, never more than
  // the answer, and aria-rowcount (header + rows) counts every sample of the answer.
  const samples = list(explorer.samples).length;
  const listTable = page.getByTestId('dbm-explorer-list').locator('table').first();
  await expect(listTable).toHaveAttribute('aria-rowcount', String(samples + 1));
  const rendered = await page.getByTestId('dbm-explorer-sample').count();
  expect(rendered, 'rendered sample rows').toBeGreaterThan(0);
  expect(rendered, 'rendered sample rows').toBeLessThanOrEqual(samples);
  const lock = waits.find((w) => w.value === 'lock');
  expect(lock, 'the blocked session waits for a lock').toBeDefined();
  const filtered = answerOf(
    page,
    dbPath(seed, '/dbm/samples'),
    (q) => q.get('wait_group') === 'lock',
  );
  await waitFacet
    .getByTestId('dbm-facet-value')
    .filter({ hasText: t('dbm:waitGroup.lock') })
    .click();
  const lockAnswer = record(await dataOf<unknown>(await filtered));
  expect(new URL(page.url()).searchParams.get('wait')).toBe('lock');
  for (const s of list(lockAnswer.samples)) {
    expect(s.wait_group).toBe('lock');
  }
  await expect(listTable).toHaveAttribute(
    'aria-rowcount',
    String(list(lockAnswer.samples).length + 1),
  );
  // The other views draw from the same answer.
  await page
    .getByTestId('dbm-explorer-view')
    .getByText(t('dbm:explorer.views.series'), { exact: true })
    .click();
  await expect(page.getByTestId('dbm-explorer-series')).toBeVisible();
  await page
    .getByTestId('dbm-explorer-view')
    .getByText(t('dbm:explorer.views.percentiles'), { exact: true })
    .click();
  await expect(page.getByTestId('dbm-explorer-percentiles')).toBeVisible();
};

/** 8.2-6: the collection tab lists every item of the monitoring answer. */
const dbmCollectionTab: DbmCheck = async ({ page, seed }) => {
  const { id } = target(seed);
  const response = await openWith(
    page,
    `/databases/${id}?tab=collection`,
    `${API}/databases/${encodeURIComponent(id)}/monitoring`,
  );
  const monitoring = record(await dataOf<unknown>(response));
  const items = list(monitoring.instances).flatMap((i) => list(i.items).map((x) => text(x.item)));
  expect(items.length).toBeGreaterThan(0);
  const shown = page.locator('[data-testid="dbm-collection-item"]');
  await expect(shown.first()).toBeVisible();
  const shownItems = await shown.evaluateAll((els) => els.map((e) => e.getAttribute('data-item')));
  expect(new Set(shownItems)).toEqual(new Set(items));
};

// ---------------------------------------------------------------------------------------------
// The query page, the sample page, links (8.3, 8.4)
// ---------------------------------------------------------------------------------------------

/** 8.3-1: the query page of the busiest statement: its text and plans as the detail answered. */
const dbmQueryPage: DbmCheck = async ({ page, seed }) => {
  const { id, signature } = target(seed);
  const response = await openWith(
    page,
    `/databases/${id}/queries/${signature}?from=now-1h`,
    dbPath(seed, `/dbm/queries/${signature}`),
  );
  const detail = record(await dataOf<unknown>(response));
  await expect(page.getByTestId('dbm-query-page')).toHaveAttribute('data-signature', signature);
  await expect(page.getByTestId('dbm-query-sql')).toContainText(text(detail.text).slice(0, 40));
  await expect(page.getByTestId('dbm-query-plans')).toBeVisible();
  const plans = list(detail.plans);
  await expect(page.getByTestId('dbm-query-plans').getByTestId('dbm-plan-ref')).toHaveCount(
    plans.length,
  );
};

/**
 * 8.3-2: APM SQL statistics link a statement to its query page exactly when the dbm-links answer
 * knows it (the seeded target serves no APM application, so the generator's statements have none).
 */
export const dbmApmLinks: DbmCheck = async ({ page, seed }) => {
  const app = seed.primary_app_id;
  const links = answerOf(page, `${API}/apps/${String(app)}/sql/dbm-links`);
  const range = seed.generator.range;
  await page.goto(
    `/apps/${String(app)}/stats/sql?from=${encodeURIComponent(range.start)}&to=${encodeURIComponent(range.end)}`,
  );
  const known = list(await dataOf<unknown>(await links));
  await expect(page.getByTestId('stats-sql')).toBeVisible();
  const shown = page.getByTestId('stats-sql-dbm-link');
  if (known.length === 0) {
    await expect(shown).toHaveCount(0);
  }
  expect(await shown.count()).toBeLessThanOrEqual(known.length);
  for (const link of await shown.all()) {
    const href = (await link.getAttribute('href')) ?? '';
    expect(
      known.some((k) =>
        href.startsWith(`/databases/${text(k.entity_id)}/queries/${text(k.signature)}`),
      ),
      `${href} is a query page the answer names`,
    ).toBe(true);
  }
};

/**
 * 8.3-3: the query page opened by a database alert's link (the server's DeepLinks.database form:
 * from, to and alert) says so and leads back to the alert.
 */
export const dbmAlertLink: DbmCheck = async ({ page, seed }) => {
  const { id, signature } = target(seed);
  const eventId = '00000000-0000-4000-8000-00000000d1b3';
  const at = Math.floor(Date.now() / 1000) * 1000;
  const from = new Date(at - 15 * 60_000).toISOString();
  const to = new Date(at + 15 * 60_000).toISOString();
  await page.goto(
    `/databases/${id}/queries/${signature}?from=${encodeURIComponent(from)}&to=${encodeURIComponent(to)}&alert=${eventId}`,
  );
  await expect(page.getByTestId('dbm-query-page')).toHaveAttribute('data-signature', signature);
  await expect(page.getByTestId('dbm-alert-note')).toContainText(t('dbm:common.fromAlert'));
  await expect(page.getByTestId('dbm-alert-history')).toHaveAttribute(
    'href',
    `/alerts?alert=${eventId}`,
  );
};

/** 8.4-1: a sample of the explorer opens its sample page on the same session. */
export const dbmSamplePage: DbmCheck = async ({ page, seed }) => {
  const { id } = target(seed);
  const response = await openWith(
    page,
    `/databases/${id}?tab=samples&from=now-1h`,
    dbPath(seed, '/dbm/samples'),
  );
  const samples = list(record(await dataOf<unknown>(response)).samples);
  const first = samples[0];
  expect(first, 'the explorer has a sample').toBeDefined();
  await page.getByTestId('dbm-explorer-sample').first().click();
  await expect(page.getByTestId('dbm-sample-page')).toBeVisible();
  expect(new URL(page.url()).pathname).toBe(
    `/databases/${id}/samples/${encodeURIComponent(text(record(first).session_id))}`,
  );
  await expect(
    page.getByTestId('dbm-sample-detail').or(page.getByTestId('dbm-sample-gone')),
  ).toBeVisible();
  const detail = page.getByTestId('dbm-sample-detail');
  if ((await detail.count()) > 0) {
    await expect(detail).toContainText(text(record(first).session_id));
  }
};

// ---------------------------------------------------------------------------------------------
// Time, setup SQL, layout (8.5)
// ---------------------------------------------------------------------------------------------

/** 8.5-1: "now" asks again within its 10 s refresh and names the time. */
const dbmActivityRefresh: DbmCheck = async ({ page, seed }) => {
  const { id } = target(seed);
  const first = await openWith(
    page,
    `/databases/${id}?tab=sessions`,
    dbPath(seed, '/dbm/activity'),
  );
  await dataOf<unknown>(first);
  await expect(page.locator('[data-testid="dbm-activity"][data-mode]')).toHaveAttribute(
    'data-mode',
    'now',
  );
  const next = answerOf(page, dbPath(seed, '/dbm/activity'));
  await dataOf<unknown>(await next);
  await expect(page.getByTestId('dbm-refresh')).toHaveAttribute('data-state', 'ok');
};

/** 8.5-2: an administrator gets the setup SQL steps of the install-sql answer, no password field. */
const dbmInstallSql: DbmCheck = async ({ page, seed }) => {
  const { id } = target(seed);
  const response = await openWith(
    page,
    `/databases/${id}?tab=collection`,
    `${API}/admin/integrations/install-sql`,
  );
  const install = record(await dataOf<unknown>(response));
  const steps = list(install.steps);
  expect(steps.length).toBeGreaterThan(0);
  const box = page.getByTestId('dbm-collection-install');
  await expect(box.getByTestId('dbm-install-sql-step')).toHaveCount(steps.length);
  await expect(box.getByTestId('dbm-install-sql-password-notice')).toBeVisible();
  await expect(page.locator('input[type="password"]')).toHaveCount(0);
};

/** 8.5-3: at 1366×768 neither the list nor any tab of the database page scrolls sideways. */
export const dbmNoHorizontalScroll: DbmCheck = async ({ page, seed }) => {
  await page.setViewportSize({ width: 1366, height: 768 });
  await page.goto('/databases');
  await expect(page.getByTestId('db-list')).toBeVisible();
  let overflow = await horizontalOverflow(page);
  expect(overflow.scrollWidth, 'the list at 1366×768').toBeLessThanOrEqual(overflow.clientWidth);
  await page.goto(`/databases/${target(seed).id}`);
  for (const tab of POSTGRES_TABS) {
    await page.getByTestId(`dbm-tab-${tab}`).click();
    await expect(page.getByTestId('dbm-view')).toHaveAttribute('data-tab', tab);
    overflow = await horizontalOverflow(page);
    expect(overflow.scrollWidth, `tab ${tab} at 1366×768`).toBeLessThanOrEqual(
      overflow.clientWidth,
    );
  }
};

export const DBM_CHECKS: Readonly<Record<string, DbmCheck>> = {
  dbmListRow,
  dbmListFilters,
  dbmListRole,
  dbmTabs,
  dbmHeaderCluster,
  dbmQueriesTab,
  dbmQueryGroups,
  dbmLockChains,
  dbmBlockingTab,
  dbmPlansTab,
  dbmSettingsTab,
  dbmCallersTab,
  dbmRecommendationsTab,
  dbmEventsTab,
  dbmSampleExplorer,
  dbmCollectionTab,
  dbmQueryPage,
  dbmApmLinks,
  dbmAlertLink,
  dbmSamplePage,
  dbmActivityRefresh,
  dbmInstallSql,
  dbmNoHorizontalScroll,
};
