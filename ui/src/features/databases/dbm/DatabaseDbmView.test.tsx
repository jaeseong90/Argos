// SPDX-License-Identifier: Apache-2.0
//
// T-UI-dbm-14 to T-UI-dbm-19: the database monitoring screens through the whole app with the HTTP
// boundary stubbed (docs/21 §8 (2) to (5), docs/15 §9.22, ADR-0011 C-306): a monitored database
// opens on its tabs (facts line, overview figures and charts with the summary cards under them,
// the reduced-collection link to the collection tab), a read the server does not offer says so
// while a failed read offers retry, the queries tab leads to the query page and its samples, the
// activity tab's "now" and past snapshot with the lock chains, the collection tab's setup SQL for
// administrators (the reported version picks the script) and who to ask for the others, and
// collected strings rendered as text with no `title` attribute carrying them. T-UI-dbm-25 to
// T-UI-dbm-29 follow the final contract (generated types): recommendations of the eight kinds,
// SQL Server's module statistics and Oracle's `sid,serial` sessions, the server's plan nodes when
// the document does not read, the clamped ranges of blocking, waits and deadlocks, and the root
// blockers, wait events and calling services as the server answers them.
// Requirements (test/README.md §5): { type: 'req', description: 'C-306' }, { type: 'req', description: 'SEC-60' }
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../../test/renderApp';
import { untrusted } from '../../../api/untrusted';
import {
  findInjectedMarkup,
  XSS_PAYLOADS,
  xssFired,
} from '../../../components/testing/xssPayloads';
import enDbm from '../../../locales/en/dbm.json';
import { callingService } from '../testing/dbmC323Fixtures';
import {
  activityAnswer,
  activitySession,
  blockingAnswer,
  deadlockAnswer,
  installSqlAnswer,
  monitoringView,
  overviewAnswer,
  planAnswer,
  procedureRow,
  queryDetail,
  queryRow,
  recommendation,
  snapshotsAnswer,
  T0,
  waitsAnswer,
} from '../testing/dbmFixtures';
import { dbEntity, DB_ORDERS, healthAnswer } from '../testing/fixtures';

// The overview tab's metric charts draw with uPlot (ADR-0011 C-306).
await vi.hoisted(async () => {
  (await import('../../../charts/testing/uplotDom')).installUplotDom();
});

let stub: ApiStub;
const FIND = { timeout: 5000 };
/** Whole-app screen tests: route load, several reads and tab changes (DashboardSections.test.tsx). */
const TEST_TIMEOUT_MS = 20_000;
const DB = `/api/v1/databases/${DB_ORDERS}/dbm`;
const PAYLOAD = XSS_PAYLOADS[0] ?? '<img src=x onerror=window.__xss=1>';

beforeAll(async () => {
  await preloadRoutes();
  // The database screen is a lazy route; transform it once here so the first test's 5 s waits
  // measure the page, not the cold module graph (the overview tab grew with ADR-0011 C-326).
  await import('../DatabasePage');
}, PRELOAD_TIMEOUT_MS);

const ORDERS = dbEntity(DB_ORDERS, 'postgresql://pg-orders:5432', {
  name: 'orders-db',
  sources: ['discovery', 'integration'],
  monitored: true,
  tags: { db_vendor: 'postgresql', db_instance: 'pg-orders:5432' },
});

beforeEach(() => {
  resetShellState();
  Reflect.deleteProperty(window, '__xss');
  stub = installApiStub();
  stub.on('GET /api/v1/entities', () => envelope([]));
  stub.on(`GET /api/v1/entities/${DB_ORDERS}`, () => envelope(ORDERS));
  stub.on(`GET /api/v1/entities/${DB_ORDERS}/relations`, () => envelope([]));
  stub.on('POST /api/v1/metrics/query', () =>
    envelope(healthAnswer([['pg-orders:5432', [0, 0, 0]]])),
  );
  stub.on(`GET /api/v1/databases/${DB_ORDERS}/monitoring`, () =>
    envelope(
      monitoringView(DB_ORDERS, {
        items: [
          { item: 'connection', status: 'ok' },
          {
            item: 'postgresql_query_metrics',
            status: 'warning',
            reason: 'pg_stat_statements_missing',
          },
        ],
      }),
    ),
  );
  stub.on(`GET ${DB}/overview`, () => envelope(overviewAnswer()));
});

afterEach(() => {
  uninstallApiStub();
});

async function open(path: string, roles: string[] = ['viewer']) {
  signedIn(stub, { roles });
  renderApp(path);
  return screen.findByTestId('dbm-view', {}, FIND);
}

/** No collected string became markup in the page, or a `title` attribute anywhere. */
function expectTextOnly(root: HTMLElement, payload: string): void {
  expect(findInjectedMarkup(root)).toEqual([]);
  for (const element of document.body.querySelectorAll('[title]')) {
    expect(element.getAttribute('title') ?? '').not.toContain(payload);
  }
  expect(xssFired()).toBe(false);
}

describe(
  'T-UI-dbm-14 a monitored database opens on its monitoring tabs',
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it('T-UI-dbm-14 facts, tabs, overview figures and charts, the summary under them', async () => {
      const view = await open(`/databases/${DB_ORDERS}`);
      expect(view).toHaveAttribute('data-tab', 'overview');
      const tabs = within(screen.getByTestId('dbm-tabs')).getAllByRole('tab');
      // Twelve tabs in incident order (docs/26 §2.2, ADR-0011 C-326): sessions and locks holds the
      // former blocking and deadlocks tabs, plan changes replaces plans. Recommendations are always
      // there, even when the server found none (they then say when they were computed).
      expect(tabs.map((tab) => tab.getAttribute('data-testid'))).toEqual([
        'dbm-tab-overview',
        'dbm-tab-sessions',
        'dbm-tab-queries',
        'dbm-tab-waits',
        'dbm-tab-plan-changes',
        'dbm-tab-samples',
        'dbm-tab-callers',
        'dbm-tab-metrics',
        'dbm-tab-events',
        'dbm-tab-settings',
        'dbm-tab-recommendations',
        'dbm-tab-collection',
      ]);
      expect(tabs[0]).toHaveAttribute('aria-selected', 'true');
      expect(await screen.findByTestId('dbm-version', {}, FIND)).toHaveTextContent('16.4');
      // One reduced item: the facts line says so and opens the collection tab.
      const summary = await screen.findByTestId('dbm-collection-summary', {}, FIND);
      expect(summary).toHaveAttribute('data-capability', 'reduced');
      expect(within(screen.getByTestId('dbm-tab-collection')).getByText('1')).toBeInTheDocument();
      expect(await screen.findByTestId('dbm-overview-connections', {}, FIND)).toBeInTheDocument();
      expect(screen.getByTestId('dbm-overview-throughput')).toBeInTheDocument();
      expect(screen.getByTestId('dbm-overview-latency')).toBeInTheDocument();
      expect(screen.getByTestId('dbm-overview-blocked')).toBeInTheDocument();
      expect(screen.getByTestId('dbm-overview-load')).toBeInTheDocument();
      expect(screen.getByTestId('dbm-kpi-load')).toBeInTheDocument();
      // The stage-1 summary stays on the overview tab.
      expect(screen.getByTestId('database-identity')).toBeInTheDocument();
      fireEvent.click(within(summary).getByTestId('dbm-collection-open'));
      await waitFor(() => {
        expect(screen.getByTestId('dbm-view')).toHaveAttribute('data-tab', 'collection');
      }, FIND);
    });

    it('T-UI-dbm-14 the tab is in the URL and the arrow keys move between tabs', async () => {
      stub.on(`GET ${DB}/queries`, () => envelope([]));
      stub.on(`GET ${DB}/activity`, () => envelope(activityAnswer([])));
      stub.on(`GET ${DB}/activity/snapshots`, () => envelope([]));
      await open(`/databases/${DB_ORDERS}?tab=queries`);
      expect(screen.getByTestId('dbm-view')).toHaveAttribute('data-tab', 'queries');
      const queries = screen.getByTestId('dbm-tab-queries');
      expect(queries).toHaveAttribute('tabindex', '0');
      fireEvent.keyDown(queries, { key: 'ArrowLeft' });
      await waitFor(() => {
        expect(screen.getByTestId('dbm-view')).toHaveAttribute('data-tab', 'sessions');
      }, FIND);
      expect(document.activeElement).toBe(screen.getByTestId('dbm-tab-sessions'));
    });
  },
);

describe(
  'T-UI-dbm-15 a read the server does not offer, a failed read',
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it('T-UI-dbm-15 404 says the server does not offer it; 500 offers retry, which asks again', async () => {
      await open(`/databases/${DB_ORDERS}?tab=queries`);
      expect(await screen.findByTestId('dbm-queries-not-offered', {}, FIND)).toHaveTextContent(
        enDbm.common.notOffered,
      );
      stub.on(`GET ${DB}/queries`, () => errorBody(500, 'internal'));
      fireEvent.click(screen.getByTestId('dbm-tab-sessions'));
      fireEvent.click(await screen.findByTestId('dbm-tab-queries', {}, FIND));
      const before = stub.calls(`GET ${DB}/queries`).length;
      const failed = await screen.findByTestId('dbm-queries-error', {}, FIND);
      fireEvent.click(within(failed).getByRole('button'));
      await waitFor(() => {
        expect(stub.calls(`GET ${DB}/queries`).length).toBeGreaterThan(before);
      }, FIND);
    });
  },
);

describe('T-UI-dbm-16 queries tab, query page, samples', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-dbm-16 top queries link to their page: totals, plans, samples and the services that run it', async () => {
    const text = `SELECT * FROM orders WHERE note = ? /* ${PAYLOAD} */`;
    stub.on(`GET ${DB}/queries`, () =>
      envelope([
        queryRow('1001', text),
        queryRow('0', 'other', { other: true, text: null, share: 0.05 }),
      ]),
    );
    stub.on(`GET ${DB}/queries/1001`, () => envelope(queryDetail('1001', text)));
    stub.on(`GET ${DB}/queries/1001/samples`, () =>
      envelope([{ ...activitySession('4242'), ts: new Date(T0).toISOString() }]),
    );
    stub.on(`GET ${DB}/plans/501`, () =>
      envelope(
        planAnswer('501', '1001', {
          plan: untrusted(
            JSON.stringify([
              { Plan: { 'Node Type': 'Seq Scan', 'Relation Name': 'orders', 'Total Cost': 120.5 } },
            ]),
          ),
          total_cost: 120.5,
          estimated_rows: 10,
        }),
      ),
    );
    await open(`/databases/${DB_ORDERS}?tab=queries`);
    const link = await screen.findByTestId('dbm-query-link', {}, FIND);
    expect(link).toHaveAttribute(
      'href',
      expect.stringContaining(`/databases/${DB_ORDERS}/queries/1001`),
    );
    // The "other" row has no page.
    expect(screen.getByTestId('dbm-query-other')).toBeInTheDocument();
    expect(screen.getAllByTestId('dbm-query-link')).toHaveLength(1);
    expectTextOnly(screen.getByTestId('dbm-view'), PAYLOAD);
    fireEvent.click(link);
    const page = await screen.findByTestId('dbm-query-page', {}, FIND);
    expect(page).toHaveAttribute('data-signature', '1001');
    expect(await screen.findByTestId('dbm-query-sql', {}, FIND)).toHaveTextContent(PAYLOAD);
    expect(screen.getByTestId('dbm-query-apm-sql')).toHaveAttribute(
      'href',
      expect.stringContaining('/apps/7/stats/sql/-123'),
    );
    expect(await screen.findByTestId('dbm-plan-ref', {}, FIND)).toBeInTheDocument();
    const sample = await screen.findByTestId('dbm-sample-link', {}, FIND);
    expect(sample).toHaveAttribute(
      'href',
      expect.stringContaining(`/databases/${DB_ORDERS}/samples/4242`),
    );
    expect(sample.getAttribute('href')).toContain(`ts=${String(T0)}`);
    expect(screen.getByTestId('dbm-query-back')).toHaveAttribute(
      'href',
      expect.stringContaining('tab=queries'),
    );
    expectTextOnly(screen.getByTestId('dbm-query-page'), PAYLOAD);
  });

  it('T-UI-dbm-16 a malformed signature is not found without a request', async () => {
    signedIn(stub, {});
    renderApp(`/databases/${DB_ORDERS}/queries/not-a-signature`);
    expect(await screen.findByTestId('dbm-query-not-found', {}, FIND)).toBeInTheDocument();
    expect(stub.requests.some((r) => r.path.startsWith(`${DB}/queries`))).toBe(false);
  });

  it('T-UI-dbm-16 the sample page shows the session at its snapshot; a session gone says so', async () => {
    stub.on(`GET ${DB}/activity`, () =>
      envelope(
        activityAnswer([
          activitySession('4242', { wait_group: 'lock', blocked_by: [untrusted('7')] }),
        ]),
      ),
    );
    stub.on(`GET ${DB}/queries/1001`, () =>
      envelope(queryDetail('1001', 'SELECT 1', { plans: [] })),
    );
    signedIn(stub, {});
    renderApp(`/databases/${DB_ORDERS}/samples/4242?ts=${String(T0)}`);
    expect(await screen.findByTestId('dbm-sample-detail', {}, FIND)).toBeInTheDocument();
    expect(stub.calls(`GET ${DB}/activity`)[0]?.query.get('at')).toBe(new Date(T0).toISOString());
    expect(screen.getByTestId('dbm-sample-blocked')).toHaveTextContent('7');
    expect(screen.getByTestId('dbm-sample-query')).toHaveAttribute(
      'href',
      expect.stringContaining(`/databases/${DB_ORDERS}/queries/1001`),
    );
  });
});

describe(
  'T-UI-dbm-17 active sessions: now and a past snapshot',
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it('T-UI-dbm-17 now refreshes and says when; blocked sessions show the lock chain first', async () => {
      stub.on(`GET ${DB}/activity`, () =>
        envelope(
          activityAnswer([
            activitySession('10', {
              state: 'idle_in_transaction',
              root_blocker: true,
              blocking_count: 1,
              user: untrusted(PAYLOAD),
            }),
            activitySession('11', {
              wait_group: 'lock',
              wait_event: untrusted('transactionid'),
              blocked_by: [untrusted('10')],
            }),
            activitySession('12'),
          ]),
        ),
      );
      stub.on(`GET ${DB}/activity/snapshots`, () =>
        envelope(snapshotsAnswer([T0 - 60_000, T0 - 30_000])),
      );
      await open(`/databases/${DB_ORDERS}?tab=sessions`);
      const tab = await screen.findByTestId('dbm-activity', {}, FIND);
      expect(tab).toHaveAttribute('data-mode', 'now');
      // "Now" asks for the newest snapshot (no `at`) and says when it refreshed.
      expect(stub.calls(`GET ${DB}/activity`)[0]?.query.get('at')).toBeNull();
      await waitFor(() => {
        expect(screen.getByTestId('dbm-refresh')).toHaveAttribute('data-state', 'ok');
      }, FIND);
      expect(screen.getByTestId('dbm-activity-blocked')).toHaveTextContent('1');
      const locks = await screen.findByTestId('dbm-activity-locks', {}, FIND);
      expect(within(locks).getAllByRole('treeitem')).toHaveLength(2);
      expect(within(locks).getByTestId('dbm-lock-root')).toBeInTheDocument();
      expectTextOnly(screen.getByTestId('dbm-view'), PAYLOAD);
    });

    it('T-UI-dbm-17 a past snapshot (at=) stays put and names its time', async () => {
      const at = T0 - 30_000;
      stub.on(`GET ${DB}/activity`, () =>
        envelope(activityAnswer([activitySession('12')], new Date(at).toISOString())),
      );
      stub.on(`GET ${DB}/activity/snapshots`, () => envelope(snapshotsAnswer([T0 - 60_000, at])));
      await open(`/databases/${DB_ORDERS}?tab=sessions&at=${String(at)}`);
      const tab = await screen.findByTestId('dbm-activity', {}, FIND);
      expect(tab).toHaveAttribute('data-mode', 'past');
      expect(await screen.findByTestId('dbm-activity-at', {}, FIND)).toBeInTheDocument();
      expect(screen.queryByTestId('dbm-refresh')).toBeNull();
      expect(stub.calls(`GET ${DB}/activity`)[0]?.query.get('at')).toBe(new Date(at).toISOString());
      expect(screen.queryByTestId('dbm-activity-locks')).toBeNull();
    });
  },
);

describe('T-UI-dbm-18 collection tab and setup SQL', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-dbm-18 an administrator sees what is reduced, its fix SQL and the script of the reported version', async () => {
    stub.on('GET /api/v1/admin/integrations/install-sql', () => envelope(installSqlAnswer()));
    await open(`/databases/${DB_ORDERS}?tab=collection`, ['admin']);
    const rows = await screen.findAllByTestId('dbm-collection-item', {}, FIND);
    const reduced = rows.find(
      (row) => row.getAttribute('data-item') === 'postgresql_query_metrics',
    );
    expect(reduced).toHaveAttribute('data-capability', 'reduced');
    // The reported 16.4 picks the version 16 script of a self-hosted server.
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/admin/integrations/install-sql').length).toBeGreaterThan(0);
    }, FIND);
    const request = stub.calls('GET /api/v1/admin/integrations/install-sql')[0];
    expect(request?.query.get('vendor')).toBe('postgresql');
    expect(request?.query.get('variant')).toBe('self_hosted');
    expect(request?.query.get('version')).toBe('16');
    fireEvent.click(
      await within(reduced ?? document.body).findByTestId('dbm-collection-fix', {}, FIND),
    );
    const fix = await screen.findByTestId('dbm-collection-fix-sql', {}, FIND);
    expect(within(fix).getAllByTestId('dbm-collection-fix-sql-step')).toHaveLength(1);
    const install = screen.getByTestId('dbm-collection-install');
    expect(within(install).getByTestId('dbm-install-sql-password-notice')).toBeInTheDocument();
    expect(await within(install).findAllByTestId('dbm-install-sql-step', {}, FIND)).toHaveLength(2);
  });

  it('T-UI-dbm-18 a viewer gets no setup SQL and is told to ask an administrator', async () => {
    await open(`/databases/${DB_ORDERS}?tab=collection`);
    expect(await screen.findByTestId('dbm-collection-ask', {}, FIND)).toHaveTextContent(
      enDbm.collection.askAdmin,
    );
    expect(screen.queryByTestId('dbm-collection-install')).toBeNull();
    expect(stub.calls('GET /api/v1/admin/integrations/install-sql')).toHaveLength(0);
  });
});

describe('T-UI-dbm-19 an unexpected answer', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-dbm-19 an answer that does not match the API is an error, not a blank screen', async () => {
    stub.on(`GET ${DB}/queries`, () => envelope({ not: 'a list' }));
    await open(`/databases/${DB_ORDERS}?tab=queries`);
    expect(await screen.findByTestId('dbm-queries-error', {}, FIND)).toBeInTheDocument();
  });
});

const MSSQL = dbEntity(DB_ORDERS, 'sqlserver://mssql-orders:1433', {
  name: 'orders-mssql',
  sources: ['integration'],
  monitored: true,
  tags: { db_vendor: 'sqlserver', db_instance: 'mssql-orders:1433' },
});

describe('T-UI-dbm-25 recommendations', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-dbm-25 the eight kinds, most severe first, with their evidence and what to do; names as text', async () => {
    stub.on(`GET ${DB}/recommendations`, () =>
      envelope([
        recommendation('unused_index', {
          severity: 'info',
          database: untrusted('orders'),
          schema: untrusted('public'),
          table: untrusted('orders'),
          index: untrusted(`idx_${PAYLOAD}`),
          detail: { scans: 0, size_bytes: 2 * 1024 * 1024 * 1024 },
        }),
        recommendation('query_regression', {
          severity: 'critical',
          signature: '1001',
          text: untrusted('SELECT * FROM orders WHERE id = ?'),
          detail: { avg_ms: 50, baseline_avg_ms: 8, ratio: 6.25 },
        }),
        recommendation('missing_index', {
          severity: 'warning',
          database: untrusted('orders'),
          schema: untrusted('dbo'),
          table: untrusted('orders'),
          detail: {
            source: 'optimizer',
            equality_columns: `[customer_id] ${PAYLOAD}`,
            seeks: 120,
            scans: 0,
            avg_user_impact: 87.5,
            improvement_measure: 240_000,
          },
        }),
        recommendation('high_impact_blocker', {
          severity: 'warning',
          signature: '2002',
          text: untrusted('UPDATE orders SET status = ? WHERE id = ?'),
          detail: { session_id: '77', max_blocked: 6, samples: 4 },
        }),
      ]),
    );
    await open(`/databases/${DB_ORDERS}?tab=recommendations`);
    const items = await screen.findAllByTestId('dbm-recommendation', {}, FIND);
    expect(screen.getByTestId('dbm-tab-recommendations')).toHaveTextContent('4');
    expect(items.map((i) => i.getAttribute('data-kind'))).toEqual([
      'query_regression',
      'high_impact_blocker',
      'missing_index',
      'unused_index',
    ]);
    const [regression, blocker, missing, unused] = items;
    if (
      regression === undefined ||
      blocker === undefined ||
      missing === undefined ||
      unused === undefined
    ) {
      throw new Error('missing recommendation');
    }
    expect(regression).toHaveAttribute('data-severity', 'critical');
    expect(within(regression).getByTestId('dbm-rec-severity')).toHaveTextContent(
      enDbm.recommendations.severity.critical,
    );
    expect(regression).toHaveTextContent(enDbm.recommendations.kind.query_regression);
    expect(within(regression).getByTestId('dbm-rec-query')).toHaveAttribute(
      'href',
      expect.stringContaining(`/databases/${DB_ORDERS}/queries/1001`),
    );
    expect(within(regression).getByTestId('dbm-rec-detail')).toHaveTextContent('×6.3');
    expect(within(regression).getByTestId('dbm-rec-hint')).toHaveTextContent(
      enDbm.recommendations.hint.query_regression,
    );
    expect(within(blocker).getByTestId('dbm-rec-detail')).toHaveTextContent('77');
    expect(within(missing).getByTestId('dbm-rec-object')).toHaveTextContent('orders.dbo.orders');
    expect(within(missing).getByTestId('dbm-rec-detail')).toHaveTextContent('87.5%');
    expect(within(unused).getByTestId('dbm-rec-detail')).toHaveTextContent('2');
    expectTextOnly(screen.getByTestId('dbm-view'), PAYLOAD);
    // The kind filter keeps one kind.
    fireEvent.click(
      within(screen.getByTestId('dbm-recommendations-kind')).getByText(
        new RegExp(enDbm.recommendations.kind.unused_index),
      ),
    );
    await waitFor(() => {
      expect(screen.getAllByTestId('dbm-recommendation')).toHaveLength(1);
    }, FIND);
  });
});

describe('T-UI-dbm-26 SQL Server modules and Oracle sessions', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-dbm-26 SQL Server "by procedure" reads the module statistics of the range', async () => {
    stub.on(`GET /api/v1/entities/${DB_ORDERS}`, () => envelope(MSSQL));
    stub.on(`GET /api/v1/databases/${DB_ORDERS}/monitoring`, () =>
      envelope(monitoringView(DB_ORDERS, { vendor: 'sqlserver', serverVersion: '16.0' })),
    );
    stub.on(`GET ${DB}/queries`, () => envelope([queryRow('1001', 'SELECT 1')]));
    stub.on(`GET ${DB}/procedures`, () =>
      envelope([procedureRow(`usp_orders_${PAYLOAD}`), procedureRow('trg_audit', { type: 'TR' })]),
    );
    await open(`/databases/${DB_ORDERS}?tab=queries`);
    // Statements carry no procedure, yet SQL Server offers the module view.
    const view = await screen.findByTestId('dbm-queries-view', {}, FIND);
    fireEvent.click(within(view).getByText(enDbm.queries.byProcedure));
    const rows = await screen.findAllByTestId('dbm-procedure-stat', {}, FIND);
    expect(rows).toHaveLength(2);
    expect(rows[0]).toHaveTextContent(`dbo.usp_orders_${PAYLOAD}`);
    expect(rows[0]).toHaveTextContent(enDbm.queries.procedureTypes.procedure);
    expect(rows[1]).toHaveTextContent(enDbm.queries.procedureTypes.trigger);
    const request = stub.calls(`GET ${DB}/procedures`)[0];
    expect(request?.query.get('sort')).toBe('total_time_ms:desc');
    expectTextOnly(screen.getByTestId('dbm-view'), PAYLOAD);
  });

  it('T-UI-dbm-26 an Oracle session (sid,serial) opens its sample page', async () => {
    stub.on(`GET ${DB}/activity`, () =>
      envelope(activityAnswer([activitySession('123,4567', { wait_group: 'none' })])),
    );
    stub.on(`GET ${DB}/queries/1001`, () =>
      envelope(queryDetail('1001', 'SELECT 1', { plans: [] })),
    );
    signedIn(stub, {});
    renderApp(`/databases/${DB_ORDERS}/samples/${encodeURIComponent('123,4567')}?ts=${String(T0)}`);
    const detail = await screen.findByTestId('dbm-sample-detail', {}, FIND);
    expect(detail).toHaveTextContent('123,4567');
    // An active session that reported no wait is on CPU.
    expect(detail).toHaveTextContent(enDbm.waitGroup.cpu);
    expect(screen.getByTestId('dbm-sample-app')).toHaveAttribute(
      'href',
      expect.stringContaining('/apps/7/dashboard'),
    );
  });
});

describe('T-UI-dbm-27 plans the screen cannot read', { timeout: TEST_TIMEOUT_MS }, () => {
  it("T-UI-dbm-27 a plan document that does not read shows the server's node rows", async () => {
    stub.on(`GET ${DB}/queries/1001`, () => envelope(queryDetail('1001', 'SELECT 1')));
    stub.on(`GET ${DB}/queries/1001/samples`, () => envelope([]));
    stub.on(`GET ${DB}/plans/501`, () =>
      envelope(
        planAnswer('501', '1001', {
          plan: untrusted('{not json'),
          nodes: [
            {
              id: 1,
              parent_id: null,
              depth: 0,
              operation: untrusted('Hash Join'),
              object: null,
              index: null,
              detail: untrusted('Hash Cond: (o.customer_id = c.id)'),
              estimated_rows: 50,
              total_cost: 200,
            },
            {
              id: 2,
              parent_id: 1,
              depth: 1,
              operation: untrusted('Seq Scan'),
              object: untrusted(`customers_${PAYLOAD}`),
              index: null,
              detail: null,
              estimated_rows: 1000,
              total_cost: 120,
            },
          ],
        }),
      ),
    );
    signedIn(stub, {});
    renderApp(`/databases/${DB_ORDERS}/queries/1001`);
    const plans = await screen.findByTestId('dbm-query-plans', {}, FIND);
    await waitFor(() => {
      expect(within(plans).getAllByText('Hash Join').length).toBeGreaterThan(0);
    }, FIND);
    expect(within(plans).queryByTestId('dbm-plan-unreadable')).toBeNull();
    expect(plans).toHaveTextContent(`customers_${PAYLOAD}`);
    expectTextOnly(screen.getByTestId('dbm-query-page'), PAYLOAD);
  });
});

describe(
  'T-UI-dbm-29 blocking, waits, deadlocks and callers as the server answers them',
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it("T-UI-dbm-29 a range past the read's limit reads its newest part and says so; root blockers still blocking", async () => {
      const answer = blockingAnswer();
      const blockers = answer.root_blockers.map((b) => ({
        ...b,
        user: untrusted(PAYLOAD),
        application: untrusted(''),
      }));
      stub.on(`GET ${DB}/blocking`, () => envelope({ ...answer, root_blockers: blockers }));
      await open(`/databases/${DB_ORDERS}?tab=sessions&view=history&range=30d`);
      const blocker = await screen.findByTestId('dbm-root-blocker', {}, FIND);
      expect(blocker).toHaveAttribute('data-active', 'true');
      expect(within(blocker).getByTestId('dbm-root-blocker-active')).toHaveTextContent(
        enDbm.blocking.active,
      );
      expect(blocker).toHaveTextContent('77');
      const request = stub.calls(`GET ${DB}/blocking`)[0];
      const from = Date.parse(request?.query.get('from') ?? '');
      const to = Date.parse(request?.query.get('to') ?? '');
      expect(to - from).toBe(15 * 24 * 3_600_000);
      expect(screen.getByTestId('dbm-clamped')).toBeInTheDocument();
      expectTextOnly(screen.getByTestId('dbm-view'), PAYLOAD);
    });

    it('T-UI-dbm-29 wait events: a CPU row without an event name is named by its group', async () => {
      stub.on(`GET ${DB}/waits`, () => envelope(waitsAnswer()));
      await open(`/databases/${DB_ORDERS}?tab=waits`);
      const events = await screen.findAllByTestId('dbm-wait-event', {}, FIND);
      expect(events.map((e) => e.getAttribute('data-group'))).toEqual(['lock', 'cpu']);
      expect(events[1]).toHaveTextContent(enDbm.waitGroup.cpu);
      expect(screen.queryByTestId('dbm-clamped')).toBeNull();
    });

    it('T-UI-dbm-29 deadlocks: the victim and the processes, session ids as text', async () => {
      stub.on(`GET /api/v1/entities/${DB_ORDERS}`, () => envelope(MSSQL));
      stub.on(`GET ${DB}/deadlocks`, () => envelope([deadlockAnswer('dl-1')]));
      stub.on(`GET ${DB}/deadlocks/dl-1`, () =>
        envelope(deadlockAnswer('dl-1', { report: untrusted(`<deadlock>${PAYLOAD}</deadlock>`) })),
      );
      await open(`/databases/${DB_ORDERS}?tab=sessions&view=history&focus=deadlocks`);
      const row = await screen.findByTestId('dbm-deadlock', {}, FIND);
      expect(row).toHaveTextContent('61');
      fireEvent.click(within(row).getByRole('button'));
      const processes = await screen.findAllByTestId('dbm-deadlock-process', {}, FIND);
      expect(processes).toHaveLength(2);
      expect(processes[0]).toHaveAttribute('data-victim', 'true');
      expect(await screen.findByTestId('dbm-deadlock-detail', {}, FIND)).toHaveTextContent(PAYLOAD);
      expectTextOnly(screen.getByTestId('dbm-view'), PAYLOAD);
    });

    it('T-UI-dbm-29 callers: an application known only by its relation has no statement counts', async () => {
      stub.on(`GET ${DB}/services`, () =>
        envelope([
          callingService(7, 'shop'),
          callingService(9, 'billing', {
            queries: 0,
            calls: 0,
            calls_per_second: 0,
            relation_only: true,
            last_deploy: null,
          }),
        ]),
      );
      await open(`/databases/${DB_ORDERS}?tab=callers`);
      const rows = await screen.findAllByTestId('dbm-caller', {}, FIND);
      expect(rows.map((r) => r.getAttribute('data-app'))).toEqual(['7', '9']);
      expect(
        within(rows[1] ?? document.body).getByTestId('dbm-caller-relation-only'),
      ).toHaveTextContent(enDbm.callers.relationOnly);
    });
  },
);
