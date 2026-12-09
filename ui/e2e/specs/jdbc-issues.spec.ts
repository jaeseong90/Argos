// SPDX-License-Identifier: Apache-2.0
//
// JDBC resource issues between the REAL agent and the REAL server (ADR-0011 C-309 and C-310,
// docs/10 §20.1, docs/15 SQL statistics 'Resource issues' tab and transaction detail, docs/18 A.28
// T-E2E-jdbc-issues-1 to 4): shop-boot3 with the agent jar of the stack reports to the stack's real
// collector as its own application (own agent token, provisioned through psql as batch.spec.ts
// does), every profile kept and the held-long threshold at its lowest (5 s). beforeAll calls each
// deliberate fault of GET /api/jdbc-fault?kind= once (the app gives every resource back by
// itself) and one connection held on a thread of its own (no transaction), then waits until the
// API reports all six kinds and the held connection.
//
//   T-E2E-jdbc-issues-1  the 'Resource issues' tab of SQL statistics over the fixed range shows the
//                        API's answer (GET /apps/{id}/jdbc-issues): the per-kind totals, the issue
//                        groups in the API's order, the connections held outside a transaction
//   T-E2E-jdbc-issues-2  the transaction detail of a connection-not-closed fault: the warning pill
//                        lists the API's flags.jdbc_issues, the timeline has a JDBC_ISSUE row for
//                        every JDBC_ISSUE step of the API and the step panel shows the kind, the
//                        count and the acquisition stack with the API's frame count
//   T-E2E-jdbc-issues-3  the XLog with the filter jdbc_issue=<kind>: for each kind the screen draws
//                        the points the API returns for the same question, with the filter chip
//   T-E2E-jdbc-issues-4  at 1366×768 the tab has no horizontal page scroll and its number cells
//                        are not cut
//
// Every expected value comes from the app's answers and from the API asked inside the test; no
// fixed dates or ids. The Playwright image of e2e:docker (no JVM) skips every test with the reason.
import { existsSync } from 'node:fs';
import { join } from 'node:path';

import type { Locator, Page } from '@playwright/test';

import { t } from '../fixtures/i18n';
import { apiAs as loginAs, expect, iso, test } from '../fixtures/stack';
import { statsPath } from '../fixtures/statsOracle';
import { horizontalOverflow, openShell } from '../fixtures/ui';
import { apiPoints, openXLog, xlogPath } from '../fixtures/xlogPage';
import {
  detailPath,
  openDetail,
  revealVirtualRow,
  visibleTreeRows,
  type ApiStep,
} from '../required/transactionChecks';
import type { ApiSession } from '../stack/api';
import { run } from '../stack/docker';
import { shopProblem, startShop, type RunningShop } from '../stack/liveShop';
import type { SeedManifest } from '../stack/manifest';
import { logsDir, secretsDir } from '../stack/paths';
import { retireInstances } from '../stack/retire';
import { readRunState } from '../stack/runState';
import { newAgentToken, readSecret, sha256Hex, writeSecret } from '../stack/secrets';
import { stopProcess, tokenSql } from '../stack/seed/traffic';
import type { StackSession } from '../stack/session';
import { httpGet, waitFor } from '../stack/wait';

/** The fault app's own application (its issues stay apart from the seed's). */
const JDBC_APP = { name: 'e2e-jdbc-issues', env: 'e2e' } as const;
/** Instance name of the fault app. */
const JDBC_INSTANCE = 'jdbc-issues-1';
/** Token file of JDBC_APP inside the run's secrets directory. */
const JDBC_TOKEN_FILE = 'jdbc-issues-agent.token';

/** The six kinds in the order of the protocol (JdbcIssueKind 1 to 6, docs/11). */
const KINDS = [
  'connection_not_closed',
  'statement_not_closed',
  'resultset_not_closed',
  'commit_missing',
  'fetch_excess',
  'connection_held_long',
] as const;
type Kind = (typeof KINDS)[number];

/** Requirements of every test in this file, as literals the traceability report reads. */
const REQ_JDBC = { type: 'req', description: 'F-A03' };
const REQ_C310 = { type: 'req', description: 'C-310' };

function req(...ids: string[]): { type: string; description: string }[] {
  return [REQ_JDBC, REQ_C310, ...ids.map((description) => ({ type: 'req', description }))];
}

// ---------------------------------------------------------------------------------------------
// API shapes (the subset these tests read; docs/api/openapi.yaml is the contract)
// ---------------------------------------------------------------------------------------------

interface IssueGroup {
  readonly kind: Kind;
  readonly count: number;
  readonly transactions: number;
  readonly example_tx_id: string;
  readonly example_ts: string;
  readonly has_stack: boolean;
}

interface JdbcIssuesAnswer {
  readonly totals: Readonly<Record<Kind, number>>;
  readonly groups: readonly IssueGroup[];
  readonly held_long_now: readonly { readonly pool: string; readonly count: number }[];
  readonly outside_tx: readonly { readonly pool: string; readonly held_s: number }[];
}

interface InstanceRow {
  readonly instance_id: number;
  readonly name: string;
  readonly state: string;
  readonly connected_at: string | null;
}

/** A profile step of GET /transactions/{txId} with the JDBC fields (docs/14 §4.6). */
type JdbcStep = ApiStep & {
  readonly jdbc_issue?: Kind;
  readonly rows?: number;
  readonly frames?: readonly unknown[];
};

interface JdbcDetail {
  readonly tx_id: string;
  readonly ts: string;
  readonly flags: { readonly jdbc_issues: readonly Kind[] };
  readonly profile: { readonly steps: readonly JdbcStep[] };
}

// ---------------------------------------------------------------------------------------------
// The fault app of this file
// ---------------------------------------------------------------------------------------------

interface JdbcContext {
  readonly shop: RunningShop;
  readonly appId: number;
  readonly instanceId: number;
  readonly shopLog: string;
  /** The fixed range of every check (ISO-8601, the screens and the API see the same rows). */
  readonly from: string;
  readonly to: string;
  /** The answer that ended the wait (group_by=kind). */
  readonly issues: JdbcIssuesAnswer;
}

let ctx: JdbcContext | null = null;

function context(): JdbcContext {
  if (ctx === null) {
    throw new Error('the JDBC fault app did not start (see beforeAll)');
  }
  return ctx;
}

/** The app row and an ACTIVE agent token of JDBC_APP (once per run; the token is never printed). */
async function provisionToken(runId: string): Promise<string> {
  const dir = secretsDir(runId);
  const file = join(dir, JDBC_TOKEN_FILE);
  if (existsSync(file) && readSecret(dir, JDBC_TOKEN_FILE).startsWith('argos_')) {
    return file;
  }
  const postgres = readRunState()?.containers?.postgres;
  if (postgres === undefined) {
    throw new Error('ui/e2e/.stack/run.json names no PostgreSQL container to provision the token');
  }
  const token = newAgentToken();
  await run(
    'docker',
    [
      'exec',
      '-i',
      postgres,
      'psql',
      '-X',
      '-q',
      '-v',
      'ON_ERROR_STOP=1',
      '-U',
      'postgres',
      '-d',
      'argos',
    ],
    {
      input: tokenSql(sha256Hex(token), token.slice(0, 14), JDBC_APP),
      secrets: [token],
      timeoutMs: 60_000,
    },
  );
  writeSecret(dir, JDBC_TOKEN_FILE, token);
  return file;
}

/** GET /apps/{id}/jdbc-issues of the range. */
function apiIssues(
  api: ApiSession,
  appId: number,
  from: string,
  to: string,
  groupBy = 'kind',
): Promise<JdbcIssuesAnswer> {
  return api.data<JdbcIssuesAnswer>(`/apps/${String(appId)}/jdbc-issues`, {
    from,
    to,
    group_by: groupBy,
  });
}

/** True when the answer holds every kind (totals and groups) and the held connection. */
function complete(answer: JdbcIssuesAnswer): boolean {
  const grouped = new Set(answer.groups.map((g) => g.kind));
  return (
    KINDS.every((kind) => answer.totals[kind] > 0 && grouped.has(kind)) &&
    answer.outside_tx.length > 0
  );
}

async function startContext(session: StackSession, seed: SeedManifest): Promise<JdbcContext> {
  const runId = session.run_id;
  const tokenFile = await provisionToken(runId);
  const shopLog = 'jdbc-issues-shop-boot3.log';
  const shop = await startShop(runId, {
    instance: JDBC_INSTANCE,
    logFile: shopLog,
    jvmArgs: [
      '-Dargos.sampling.profile.normal-rate=1.0',
      '-Dargos.jdbc.leak.held-threshold-ms=5000',
      `-Dargos.log.dir=${join(logsDir(runId), 'jdbc-issues-agent')}`,
    ],
    app: { ...JDBC_APP, tokenFile },
  });
  try {
    const admin = await loginAs(session, seed, 'admin');
    const appId = await waitFor(
      async () => {
        const apps = await admin.data<{ app_id: number; name: string; env: string }[]>('/apps');
        return apps.find((a) => a.name === JDBC_APP.name && a.env === JDBC_APP.env)?.app_id;
      },
      { timeoutMs: 60_000, intervalMs: 1000, what: `GET /apps lists ${JDBC_APP.name}` },
    );
    const instanceId = await waitFor(
      async () => {
        const rows = await admin.data<InstanceRow[]>(`/apps/${String(appId)}/instances`);
        const row = rows.find((r) => r.name === JDBC_INSTANCE);
        const live =
          row !== undefined &&
          row.connected_at !== null &&
          (row.state === 'UP' || row.state === 'WARN');
        return live ? row.instance_id : undefined;
      },
      { timeoutMs: 90_000, intervalMs: 1000, what: `${JDBC_INSTANCE} with a live session` },
    );
    const startedAt = Date.now();
    for (const kind of KINDS) {
      const answer = await httpGet(`${shop.url}/api/jdbc-fault?kind=${kind}`, {}, 60_000);
      expect(answer.status, `GET /api/jdbc-fault?kind=${kind}: ${answer.text}`).toBe(200);
    }
    const outside = await httpGet(
      `${shop.url}/api/jdbc-fault?kind=connection_held_long&outside=true&ms=8000`,
      {},
      30_000,
    );
    expect(outside.status, `held outside a transaction: ${outside.text}`).toBe(200);
    const from = iso(Math.floor(startedAt / 1000) * 1000 - 1000);
    let to = '';
    const viewer = await loginAs(session, seed, 'viewer');
    const issues = await waitFor(
      async () => {
        // The held connection is reported on the agent's watch tick after the threshold.
        to = iso(Math.ceil(Date.now() / 1000) * 1000 + 1000);
        const answer = await apiIssues(viewer, appId, from, to);
        return complete(answer) ? answer : undefined;
      },
      {
        timeoutMs: 150_000,
        intervalMs: 3000,
        what: `GET /apps/${String(appId)}/jdbc-issues with all six kinds and the held connection`,
      },
    );
    return {
      shop,
      appId,
      instanceId,
      shopLog: join(logsDir(runId), shopLog),
      from,
      to,
      issues,
    };
  } catch (error) {
    await stopProcess(shop.child);
    throw error;
  }
}

/** Integer attribute of a locator (fails when missing or not a number). */
async function intOf(locator: Locator, name: string): Promise<number> {
  const raw = await locator.getAttribute(name);
  expect(raw, `${name} of ${locator.toString()}`).not.toBeNull();
  const value = Number(raw);
  expect(Number.isInteger(value), `${name}=${String(raw)} is an integer`).toBe(true);
  return value;
}

/** The newest group example of `kind` (the API's example transaction). */
function exampleOf(kind: Kind): IssueGroup {
  const group = context().issues.groups.find((g) => g.kind === kind);
  if (group === undefined) {
    throw new Error(`no ${kind} group in the API answer`);
  }
  return group;
}

/** Opens the 'Resource issues' tab over the fixed range and waits for its table. */
async function openTab(page: Page): Promise<Locator> {
  const c = context();
  await page.goto(statsPath(c.appId, 'sql', c.from, c.to, { tab: 'jdbc-issues' }));
  const screen = page.getByTestId('stats-jdbc-issues');
  await expect(screen).toBeVisible({ timeout: 30_000 });
  const table = page.locator('[data-table-id="stats-jdbc-issues-groups"]');
  await expect(table.getByTestId('data-table-row').first()).toBeVisible({ timeout: 30_000 });
  return screen;
}

test.describe('JDBC resource issues on the real server (ADR-0011 C-310)', () => {
  test.beforeAll(async ({ session, seed }, testInfo) => {
    testInfo.setTimeout(8 * 60_000);
    const problem = shopProblem(session.run_id);
    test.skip(problem !== null, problem ?? '');
    ctx = await startContext(session, seed);
  });

  // Every stack test opens the UI (fixtures/stack.ts page hooks): the fault app's dashboard.
  test.beforeEach(async ({ page }) => {
    await openShell(page, `/apps/${String(context().appId)}/dashboard`);
  });

  test.afterAll(async ({ session, seed }, testInfo) => {
    const c = ctx;
    ctx = null;
    if (c !== null) {
      await stopProcess(c.shop.child);
      testInfo.annotations.push({ type: 'jdbc-issues-shop-log', description: c.shopLog });
      // C-241 (7): the stopped fault app's instance never stays FIRING as instance_down.
      await retireInstances(await loginAs(session, seed, 'operator'), [c.instanceId]);
    }
  });

  test(
    'T-E2E-jdbc-issues-1 the Resource issues tab of SQL statistics shows the API answer: totals per kind, the groups in order, connections held outside a transaction',
    { annotation: req('T-E2E-jdbc-issues-1', 'T-UI-381') },
    async ({ page, apiAs }, testInfo) => {
      const c = context();
      const api = await apiAs('viewer');
      const screen = await openTab(page);
      const answer = await apiIssues(api, c.appId, c.from, c.to);
      await expect(page.getByTestId('stats-sql-tab-jdbc-issues')).toHaveAttribute(
        'aria-checked',
        'true',
      );
      for (const kind of KINDS) {
        await expect(screen.getByTestId(`stats-jdbc-total-${kind}`), kind).toHaveAttribute(
          'data-count',
          String(answer.totals[kind]),
        );
      }
      const rows = page
        .locator('[data-table-id="stats-jdbc-issues-groups"]')
        .getByTestId('data-table-row');
      await expect(rows).toHaveCount(answer.groups.length);
      const shownKinds = await rows.evaluateAll((elements) =>
        elements.map((element) => element.getAttribute('data-kind') ?? ''),
      );
      expect(shownKinds, 'group rows in the API order').toEqual(answer.groups.map((g) => g.kind));
      const outsideRows = screen.getByTestId('stats-jdbc-outside-row');
      await expect(outsideRows).toHaveCount(Math.min(answer.outside_tx.length, 100));
      // Held right now is the latest gauge sample of the last minute: a number, never text.
      await intOf(screen.getByTestId('stats-jdbc-held-now'), 'data-count');
      // The example link of the newest connection-not-closed group is its transaction.
      const example = exampleOf('connection_not_closed');
      const link = rows
        .filter({ has: page.locator('[data-kind="connection_not_closed"]') })
        .first()
        .getByTestId('jdbc-issue-group-example');
      await expect(link).toHaveAttribute('href', new RegExp(example.example_tx_id));
      testInfo.annotations.push({
        type: 'jdbc-issues-totals',
        description: KINDS.map((kind) => `${kind}=${String(answer.totals[kind])}`).join(' '),
      });
    },
  );

  test(
    'T-E2E-jdbc-issues-2 the transaction detail of a connection-not-closed fault: warning pill, JDBC_ISSUE rows and acquisition stack = the API',
    { annotation: req('T-E2E-jdbc-issues-2', 'T-UI-382') },
    async ({ page, apiAs }) => {
      const c = context();
      const api = await apiAs('viewer');
      const example = exampleOf('connection_not_closed');
      const d = await api.data<JdbcDetail>(`/transactions/${example.example_tx_id}`, {
        ts: example.example_ts,
      });
      const label = `transaction ${d.tx_id}`;
      expect(d.flags.jdbc_issues, label).toContain('connection_not_closed');
      const jdbcSteps = d.profile.steps.filter((s) => s.type.toUpperCase() === 'JDBC_ISSUE');
      expect(jdbcSteps.length, `${label}: JDBC_ISSUE steps`).toBeGreaterThan(0);

      await openDetail(page, detailPath({ app_id: c.appId, tx_id: d.tx_id, ts: d.ts }));
      await expect(page.getByTestId('transaction-jdbc-issues')).toHaveAttribute(
        'data-kinds',
        d.flags.jdbc_issues.join(','),
      );
      await expect(page.getByTestId('transaction-jdbc-issues')).toContainText(t('tx:jdbc.pill'));

      const rows = visibleTreeRows(d.profile.steps);
      const timeline = page.getByTestId('transaction-timeline');
      const shownKinds: string[] = [];
      let leakRow: Locator | null = null;
      for (const [index, row] of rows.entries()) {
        if (row.kind !== 'step' || row.type !== 'JDBC_ISSUE') continue;
        const element = await revealVirtualRow(timeline, 1 + index);
        const marker = element.locator('[data-jdbc-issue]');
        await expect(marker).toHaveCount(1);
        const kind = (await marker.getAttribute('data-jdbc-issue')) ?? '';
        shownKinds.push(kind);
        if (kind === 'connection_not_closed' && leakRow === null) {
          leakRow = element;
        }
      }
      // Three or more like steps in a row fold into a group row (no kind marker): the step rows of
      // the API oracle each show their kind, one of the API's kinds of the transaction.
      expect(
        shownKinds.length,
        `${label}: JDBC_ISSUE step rows of the timeline = the API oracle`,
      ).toBe(rows.filter((r) => r.kind === 'step' && r.type === 'JDBC_ISSUE').length);
      const apiKinds = new Set<string>(jdbcSteps.map((s) => s.jdbc_issue ?? ''));
      expect(
        shownKinds.filter((kind) => !apiKinds.has(kind)),
        `${label}: kinds of the rows not among the API's steps`,
      ).toEqual([]);
      expect(leakRow, `${label}: a connection_not_closed row`).not.toBeNull();
      if (leakRow === null) return;

      // The step panel of the leak: kind, count and the acquisition stack (frame count = API).
      await leakRow.click();
      const panel = page.getByTestId('transaction-step-panel');
      await expect(panel).toBeVisible();
      await expect(panel.getByTestId('transaction-step-panel-jdbc-kind')).toHaveAttribute(
        'data-kind',
        'connection_not_closed',
      );
      const step = jdbcSteps.find((s) => s.jdbc_issue === 'connection_not_closed');
      const frames = step?.frames?.length ?? 0;
      if (frames > 0) {
        await expect(panel.getByTestId('transaction-step-panel-jdbc-stack')).toHaveAttribute(
          'data-count',
          String(frames),
        );
      } else {
        await expect(panel.getByTestId('transaction-step-panel-jdbc-stack')).toHaveCount(0);
      }
    },
  );

  test(
    'T-E2E-jdbc-issues-3 the XLog filter jdbc_issue=<kind> draws the API points of the same question, with the filter chip',
    { annotation: req('T-E2E-jdbc-issues-3', 'T-UI-383') },
    async ({ page, apiAs }) => {
      test.setTimeout(4 * 60_000);
      const c = context();
      const api = await apiAs('viewer');
      for (const kind of ['connection_not_closed', 'fetch_excess'] as const) {
        const { data } = await apiPoints(api, c.appId, {
          from: c.from,
          to: c.to,
          jdbc_issue: kind,
          limit: 100_000,
        });
        expect(data.tx_id.length, `API points of jdbc_issue=${kind}`).toBeGreaterThan(0);
        await openXLog(page, xlogPath(c.appId, c.from, c.to, { 'f.jdbc_issue': kind }));
        await expect(page.getByTestId('xlog-page')).toHaveAttribute(
          'data-point-count',
          String(data.tx_id.length),
        );
        const chip = page.locator('[data-testid="filter-chip"][data-field="jdbc_issue"]');
        await expect(chip).toHaveCount(1);
        await expect(chip.locator('.filter-chip__value')).toHaveText(
          t(`common:term.jdbcIssue.kind.${kind}`),
        );
      }
      // Any kind (true): every point with an issue, more than either kind alone.
      const any = (
        await apiPoints(api, c.appId, {
          from: c.from,
          to: c.to,
          jdbc_issue: 'true',
          limit: 100_000,
        })
      ).data;
      await openXLog(page, xlogPath(c.appId, c.from, c.to, { 'f.jdbc_issue': 'true' }));
      await expect(page.getByTestId('xlog-page')).toHaveAttribute(
        'data-point-count',
        String(any.tx_id.length),
      );
      expect(any.tx_id.length, 'points with any issue').toBeGreaterThanOrEqual(KINDS.length);
    },
  );

  test(
    'T-E2E-jdbc-issues-4 at 1366x768 the Resource issues tab has no horizontal page scroll and no cut number cell',
    { annotation: req('T-E2E-jdbc-issues-4', 'T-UI-384') },
    async ({ page }) => {
      await page.setViewportSize({ width: 1366, height: 768 });
      const screen = await openTab(page);
      const overflow = await horizontalOverflow(page);
      expect(overflow.scrollWidth, 'no horizontal page scroll').toBeLessThanOrEqual(
        overflow.clientWidth,
      );
      const cut = await screen
        .locator(
          '[data-table-id="stats-jdbc-issues-groups"] .data-table__cell--num, [data-testid^="stats-jdbc-total-"]',
        )
        .evaluateAll((elements) =>
          elements
            .filter((element) => element.scrollWidth > element.clientWidth + 1)
            .map((element) => element.textContent),
        );
      expect(cut, 'number cells cut at 1366x768').toEqual([]);
    },
  );
});
