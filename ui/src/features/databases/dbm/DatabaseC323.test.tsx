// SPDX-License-Identifier: Apache-2.0
//
// T-UI-435 to T-UI-447: the database screens' ADR-0011 C-323 additions through the whole app with
// the HTTP boundary stubbed (docs/21 §1, §8, §9): the list's cluster rows that open on their
// members with each member's role; the page's role, cluster and newest failover that opens the
// events; the events tab (role changes, plan cost changes with the new plan's link, cloud events);
// top queries grouped by database and user with a group's "all queries"; SQL Server keeps its
// stored-procedure view; calling services with the APM request rate, errors, latency and last
// deploy; the sample explorer's facets, views and links; the SQL Server deadlock graph drawn from
// the server's structure; recommendations that are always there and say when they were computed;
// a page opened from an alert; every collected string of these parts rendered as text; the role
// column of a single instance once the summary answers; many metric groups as one list.
// Requirements (test/README.md §5): { type: 'req', description: 'C-323' }, { type: 'req', description: 'SEC-60' }
import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../../test/apiStub';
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
import {
  callingService,
  clusterAnswer,
  dbmEvent,
  deadlockGraph,
  explorerAnswer,
  queryGroup,
} from '../testing/dbmC323Fixtures';
import {
  deadlockAnswer,
  monitoringView,
  overviewAnswer,
  procedureRow,
  queryDetail,
  queryRow,
  recommendation,
  summaryRow,
  T0,
} from '../testing/dbmFixtures';
import { dbEntity, DB_ORDERS, healthAnswer } from '../testing/fixtures';

// The overview tab's metric charts draw with uPlot (ADR-0011 C-306).
await vi.hoisted(async () => {
  (await import('../../../charts/testing/uplotDom')).installUplotDom();
});

let stub: ApiStub;
const FIND = { timeout: 5000 };
const TEST_TIMEOUT_MS = 20_000;
const DB = `/api/v1/databases/${DB_ORDERS}/dbm`;
const PAYLOAD = XSS_PAYLOADS[0] ?? '<img src=x onerror=window.__xss=1>';
const CLUSTER = '77';

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

const ORDERS = dbEntity(DB_ORDERS, 'postgresql://pg-orders:5432', {
  name: 'orders-db',
  sources: ['discovery', 'integration'],
  monitored: true,
  tags: { db_vendor: 'postgresql', db_instance: 'pg-orders:5432' },
});

const MSSQL = dbEntity(DB_ORDERS, 'sqlserver://mssql-orders:1433', {
  name: 'orders-mssql',
  sources: ['integration'],
  monitored: true,
  tags: { db_vendor: 'sqlserver', db_instance: 'mssql-orders:1433' },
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
    envelope(monitoringView(DB_ORDERS, {})),
  );
  stub.on(`GET ${DB}/overview`, () => envelope(overviewAnswer()));
});

afterEach(() => {
  uninstallApiStub();
});

async function open(path: string, roles: string[] = ['viewer']) {
  signedIn(stub, { roles });
  const app = renderApp(path);
  await screen.findByTestId('dbm-view', {}, FIND);
  return app;
}

/** No collected string became markup in the page, or a `title` attribute anywhere. */
function expectTextOnly(root: HTMLElement, payload: string): void {
  expect(findInjectedMarkup(root)).toEqual([]);
  for (const element of document.body.querySelectorAll('[title]')) {
    expect(element.getAttribute('title') ?? '').not.toContain(payload);
  }
  expect(xssFired()).toBe(false);
}

function rowOf(id: string): HTMLElement {
  const row = document.querySelector<HTMLElement>(`[data-entity-id="${id}"]`);
  if (row === null) {
    throw new Error(`no row ${id}`);
  }
  return row;
}

function only<T>(items: readonly T[], i = 0): T {
  const item = items[i];
  if (item === undefined) {
    throw new Error(`no item ${String(i)}`);
  }
  return item;
}

describe('T-UI-435 the database list groups clusters', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-435 a cluster opens on its members, each with its role and its own state; the role column', async () => {
    const rows = [
      dbEntity(CLUSTER, 'aurora-postgresql://orders-cluster', {
        name: 'orders-cluster',
        sources: ['integration'],
        member_count: 2,
      }),
      dbEntity('78', 'postgresql://orders-1:5432', {
        name: 'orders-1',
        monitored: true,
        sources: ['discovery', 'integration'],
        member_of: [{ id: CLUSTER, name: 'orders-cluster' }],
      }),
      dbEntity('79', 'postgresql://orders-2:5432', {
        name: 'orders-2',
        monitored: true,
        sources: ['discovery', 'integration'],
        member_of: [{ id: CLUSTER, name: 'orders-cluster' }],
      }),
      dbEntity('80', 'mysql://billing:3306', { name: 'billing-db' }),
    ];
    stub.on('GET /api/v1/entities', () => envelope(rows));
    stub.on('GET /api/v1/databases/dbm/summary', () =>
      envelope([
        summaryRow('78', { replication_role: 'writer', cluster_entity_id: CLUSTER }),
        summaryRow('79', { replication_role: 'reader', cluster_entity_id: CLUSTER }),
      ]),
    );
    signedIn(stub, {});
    renderApp('/databases');
    const page = await screen.findByTestId('databases-page', {}, FIND);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    const listed = () =>
      [...document.querySelectorAll<HTMLElement>('[data-entity-id]')].map((r) => [
        r.dataset.entityId,
        r.dataset.depth,
      ]);
    // Closed: the cluster once, its members out of the list; the unmonitored database last (the
    // default order of docs/26 §2.1.1, ADR-0011 C-326).
    expect(listed()).toEqual([
      [CLUSTER, '0'],
      ['80', '0'],
    ]);
    const cluster = rowOf(CLUSTER);
    await waitFor(() => {
      expect(within(cluster).getByTestId('db-cluster-roles')).toHaveTextContent(
        '1 writer · 1 reader',
      );
    }, FIND);
    const toggle = within(cluster).getByTestId('db-cluster-toggle');
    expect(toggle).toHaveAttribute('aria-expanded', 'false');
    fireEvent.click(toggle);
    await waitFor(() => {
      expect(listed()).toEqual([
        [CLUSTER, '0'],
        ['78', '1'],
        ['79', '1'],
        ['80', '0'],
      ]);
    }, FIND);
    const writer = rowOf('78');
    expect(writer).toHaveAttribute('data-parent', CLUSTER);
    expect(within(writer).getByTestId('db-role')).toHaveAttribute('data-role', 'writer');
    expect(within(writer).getByTestId('db-role')).toHaveTextContent(enDbm.role.writer);
    expect(within(writer).getByTestId('db-cluster-member')).toBeInTheDocument();
    const reader = rowOf('79');
    expect(within(reader).getByTestId('db-role')).toHaveTextContent(enDbm.role.reader);
    fireEvent.click(within(cluster).getByTestId('db-cluster-toggle'));
    await waitFor(() => {
      expect(listed()).toHaveLength(2);
    }, FIND);
  });
});

describe(
  'T-UI-436 a database page: role, cluster, newest failover',
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it('T-UI-436 the facts name the role and the cluster’s members; the failover opens the role changes', async () => {
      stub.on(`GET ${DB}/cluster`, () =>
        envelope(
          clusterAnswer(DB_ORDERS, CLUSTER, {
            cluster_name: untrusted(`orders-cluster ${PAYLOAD}`),
            role_changes: [
              dbmEvent('rc-1', 'role_change', {
                ts: new Date(Date.now() - 30 * 60_000).toISOString(),
                entity_id: DB_ORDERS,
                cluster_entity_id: CLUSTER,
                from_role: 'writer',
                to_role: 'reader',
              }),
            ],
          }),
        ),
      );
      stub.on(`GET ${DB}/events`, () =>
        envelope([
          dbmEvent('rc-1', 'role_change', {
            entity_id: DB_ORDERS,
            from_role: 'writer',
            to_role: 'reader',
          }),
        ]),
      );
      const app = await open(`/databases/${DB_ORDERS}`);
      const role = await screen.findByTestId('dbm-role', {}, FIND);
      expect(role).toHaveAttribute('data-role', 'reader');
      expect(role).toHaveTextContent(enDbm.role.reader);
      const cluster = screen.getByTestId('dbm-cluster-fact');
      expect(within(cluster).getByTestId('dbm-cluster-link')).toHaveAttribute(
        'href',
        expect.stringContaining(`/databases/${CLUSTER}`),
      );
      const members = within(cluster).getAllByTestId('dbm-cluster-member');
      // The writer first; the open instance is not a link.
      expect(members.map((m) => [m.dataset.role, m.dataset.current])).toEqual([
        ['writer', undefined],
        ['reader', 'true'],
      ]);
      const change = screen.getByTestId('dbm-role-change');
      expect(change).toHaveAttribute('data-recent', 'true');
      expect(change).toHaveTextContent(`${enDbm.role.writer} → ${enDbm.role.reader}`);
      expectTextOnly(screen.getByTestId('dbm-view'), PAYLOAD);
      fireEvent.click(within(change).getByTestId('dbm-role-change-open'));
      await waitFor(() => {
        expect(screen.getByTestId('dbm-view')).toHaveAttribute('data-tab', 'events');
      }, FIND);
      expect(app.url()).toContain('etype=role_change');
    });

    it('T-UI-436 an instance in no cluster shows its role only; a server without the read leaves the facts as they were', async () => {
      stub.on(`GET ${DB}/cluster`, () =>
        envelope(
          clusterAnswer(DB_ORDERS, CLUSTER, {
            cluster_entity_id: null,
            cluster_name: null,
            members: [
              {
                entity_id: DB_ORDERS,
                name: untrusted('orders-db'),
                replication_role: 'primary',
                role_changed_at: null,
                role_seen_at: null,
              },
            ],
            role_changes: [],
          }),
        ),
      );
      await open(`/databases/${DB_ORDERS}`);
      expect(await screen.findByTestId('dbm-role', {}, FIND)).toHaveTextContent(enDbm.role.primary);
      expect(screen.queryByTestId('dbm-cluster-fact')).toBeNull();
      expect(screen.queryByTestId('dbm-role-change')).toBeNull();
    });
  },
);

describe('T-UI-437 the events tab', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-437 role changes, plan cost changes with the new plan, cloud events; the type filter', async () => {
    stub.on(`GET ${DB}/events`, () =>
      envelope([
        dbmEvent('e-1', 'role_change', {
          ts: new Date(T0 - 60_000).toISOString(),
          entity_id: '78',
          entity_name: untrusted('orders-2'),
          from_role: 'reader',
          to_role: 'writer',
        }),
        dbmEvent('e-2', 'plan_cost_change', {
          signature: '1001',
          text: untrusted('SELECT * FROM orders WHERE customer = ?'),
          plan_signature: 'p-new',
          previous_plan_signature: 'p-old',
          cost: 980,
          previous_cost: 120,
          cost_ratio: 8.17,
        }),
        dbmEvent('e-3', 'aws_event', {
          ts: new Date(T0 - 120_000).toISOString(),
          category: 'failover',
          message: untrusted(`Multi-AZ failover started ${PAYLOAD}`),
        }),
      ]),
    );
    const app = await open(`/databases/${DB_ORDERS}?tab=events`);
    const rows = await screen.findAllByTestId('dbm-event', {}, FIND);
    expect(rows.map((r) => r.dataset.type)).toEqual([
      'plan_cost_change',
      'role_change',
      'aws_event',
    ]);
    const [plan, role, cloud] = [only(rows, 0), only(rows, 1), only(rows, 2)];
    expect(within(plan).getByTestId('dbm-event-change')).toHaveTextContent('120 → 980');
    expect(within(plan).getByTestId('dbm-event-change')).toHaveTextContent('×8.2');
    const query = within(plan).getByTestId('dbm-event-query');
    expect(query).toHaveAttribute(
      'href',
      expect.stringContaining(`/databases/${DB_ORDERS}/queries/1001`),
    );
    expect(query).toHaveAttribute('href', expect.stringContaining('plan=p-new'));
    expect(within(role).getByTestId('dbm-event-change')).toHaveTextContent(
      `${enDbm.role.reader} → ${enDbm.role.writer}`,
    );
    expect(within(role).getByTestId('dbm-event-entity')).toHaveAttribute(
      'href',
      expect.stringContaining('/databases/78'),
    );
    expect(cloud).toHaveTextContent(enDbm.events.type.aws_event);
    expect(within(cloud).getByTestId('dbm-event-change')).toHaveTextContent('failover');
    expect(within(cloud).getByTestId('dbm-event-change')).toHaveTextContent(PAYLOAD);
    expectTextOnly(screen.getByTestId('dbm-view'), PAYLOAD);
    fireEvent.click(
      within(screen.getByTestId('dbm-events-type')).getByText(
        new RegExp(enDbm.events.type.plan_cost_change),
      ),
    );
    await waitFor(() => {
      expect(screen.getAllByTestId('dbm-event')).toHaveLength(1);
    }, FIND);
    expect(app.url()).toContain('etype=plan_cost_change');
    // One read for every type: the filter does not ask again.
    expect(stub.calls(`GET ${DB}/events`)).toHaveLength(1);
  });
});

describe('T-UI-438 top queries grouped by tags', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-438 group by database and user; a group opens on its top queries; "all queries" filters the list', async () => {
    stub.on(`GET ${DB}/queries`, () => envelope([queryRow('1001', 'SELECT 1')]));
    stub.on(`GET ${DB}/query-groups`, () =>
      envelope([
        queryGroup({ user: untrusted(`app_${PAYLOAD}`) }),
        queryGroup({
          database: null,
          user: null,
          other: true,
          top: [],
          more: false,
          queries: 1,
          share: 0.05,
        }),
      ]),
    );
    const app = await open(`/databases/${DB_ORDERS}?tab=queries`);
    fireEvent.click(
      within(screen.getByTestId('dbm-queries-group')).getByText(enDbm.groups.databaseUser),
    );
    const groups = await screen.findAllByTestId('dbm-query-group', {}, FIND);
    expect(decodeURIComponent(app.url())).toContain('group=database,user');
    const asked = only(stub.calls(`GET ${DB}/query-groups`));
    expect(asked.query.get('group_by')).toBe('database,user');
    expect(asked.query.get('sort')).toBe('total_time_ms:desc');
    expect(groups).toHaveLength(2);
    const first = only(groups);
    expect(within(first).getByTestId('dbm-query-group-database')).toHaveTextContent('orders');
    expect(within(first).getByTestId('dbm-query-group-queries')).toHaveTextContent('7');
    expect(only(groups, 1)).toHaveAttribute('data-other', 'true');
    expect(within(only(groups, 1)).queryByTestId('dbm-query-group-toggle')).toBeNull();
    fireEvent.click(within(first).getByTestId('dbm-query-group-toggle'));
    const queries = await within(first).findAllByTestId('dbm-query-group-query', {}, FIND);
    expect(queries).toHaveLength(2);
    expect(within(only(queries)).getByRole('link')).toHaveAttribute(
      'href',
      expect.stringContaining(`/databases/${DB_ORDERS}/queries/1001`),
    );
    expectTextOnly(screen.getByTestId('dbm-view'), PAYLOAD);
    fireEvent.click(within(first).getByTestId('dbm-query-group-all'));
    await waitFor(() => {
      expect(screen.getByTestId('dbm-queries-filter')).toBeInTheDocument();
    }, FIND);
    expect(app.url()).not.toContain('group=');
    const filtered = stub.calls(`GET ${DB}/queries`).at(-1);
    expect(filtered?.query.get('database')).toBe('orders');
    expect(filtered?.query.get('user')).toBe(`app_${PAYLOAD}`);
    fireEvent.click(screen.getByTestId('dbm-queries-filter-clear'));
    await waitFor(() => {
      expect(screen.queryByTestId('dbm-queries-filter')).toBeNull();
    }, FIND);
  });

  it('T-UI-439 SQL Server keeps the stored-procedure view next to the grouping', async () => {
    stub.on(`GET /api/v1/entities/${DB_ORDERS}`, () => envelope(MSSQL));
    stub.on(`GET /api/v1/databases/${DB_ORDERS}/monitoring`, () =>
      envelope(monitoringView(DB_ORDERS, { vendor: 'sqlserver', serverVersion: '16.0' })),
    );
    stub.on(`GET ${DB}/queries`, () =>
      envelope([queryRow('1001', 'SELECT 1', { procedure: untrusted('dbo.usp_orders') })]),
    );
    stub.on(`GET ${DB}/procedures`, () => envelope([procedureRow('usp_orders')]));
    await open(`/databases/${DB_ORDERS}?tab=queries`);
    expect(await screen.findByTestId('dbm-queries-group', {}, FIND)).toBeInTheDocument();
    fireEvent.click(
      within(await screen.findByTestId('dbm-queries-view', {}, FIND)).getByText(
        enDbm.queries.byProcedure,
      ),
    );
    await waitFor(() => {
      expect(stub.calls(`GET ${DB}/procedures`).length).toBeGreaterThan(0);
    }, FIND);
    // The procedure view is a grouping of its own: the tag grouping steps aside.
    expect(screen.queryByTestId('dbm-queries-group')).toBeNull();
  });
});

describe('T-UI-440 calling services with their APM figures', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-440 request rate, error rate, latency, calls per second and the last deploy linked to the service screen', async () => {
    stub.on(`GET ${DB}/services`, () =>
      envelope([
        callingService(7, `shop ${PAYLOAD}`, { error_rate: 0.08 }),
        callingService(9, 'billing', {
          requests_per_second: null,
          error_rate: null,
          avg_latency_ms: null,
          last_deploy: null,
        }),
      ]),
    );
    await open(`/databases/${DB_ORDERS}?tab=callers`);
    const rows = await screen.findAllByTestId('dbm-caller', {}, FIND);
    const [shop, billing] = [only(rows, 0), only(rows, 1)];
    expect(within(shop).getByTestId('dbm-caller-rps')).toHaveTextContent('25.5/s');
    expect(within(shop).getByTestId('dbm-caller-errors')).toHaveTextContent('8%');
    expect(within(shop).getByTestId('dbm-caller-errors')).toHaveClass('dbm-num--warn');
    expect(within(shop).getByTestId('dbm-caller-latency')).toHaveTextContent('120ms');
    expect(within(shop).getByTestId('dbm-caller-cps')).toHaveTextContent('0.94/s');
    const deploy = within(shop).getByTestId('dbm-caller-deploy-link');
    expect(deploy).toHaveTextContent('2.4.1');
    expect(deploy).toHaveAttribute('href', '/apps/7/stats/services');
    expect(within(shop).getByTestId('dbm-caller-services')).toHaveAttribute(
      'href',
      '/apps/7/stats/services',
    );
    // Unknown APM figures are a dash, never zero.
    expect(within(billing).getByTestId('dbm-caller-rps')).toHaveTextContent('—');
    expect(within(billing).getByTestId('dbm-caller-errors')).toHaveTextContent('—');
    expect(within(billing).getByTestId('dbm-caller-deploy')).toHaveTextContent(
      enDbm.callers.noDeploy,
    );
    expectTextOnly(screen.getByTestId('dbm-view'), PAYLOAD);
  });
});

describe('T-UI-441 the sample explorer', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-441 facets with counts filter the samples (in the URL); four views; a sample opens its page', async () => {
    stub.on(`GET ${DB}/samples`, (request) =>
      envelope(
        explorerAnswer(
          request.query.get('top') === 'user'
            ? {
                top: {
                  dimension: 'user',
                  by: 'count',
                  values: [
                    {
                      value: untrusted(`app_${PAYLOAD}`),
                      count: 2,
                      share: 1,
                      avg_elapsed_ms: 950,
                      p90_elapsed_ms: 1390,
                      max_elapsed_ms: 1500,
                      text: null,
                    },
                  ],
                },
              }
            : {},
        ),
        { truncated: false },
      ),
    );
    const app = await open(`/databases/${DB_ORDERS}?tab=samples`);
    const facets = await screen.findAllByTestId('dbm-facet', {}, FIND);
    expect(facets.map((f) => f.dataset.dimension)).toEqual([
      'wait_group',
      'state',
      'user',
      'database',
      'application',
      'client',
      'signature',
    ]);
    expect(screen.getByTestId('dbm-explorer-total')).toHaveTextContent('2 samples');
    const waits = within(only(facets)).getAllByTestId('dbm-facet-value');
    expect(waits.map((w) => w.textContent)).toEqual([
      `${enDbm.waitGroup.lock}1`,
      `${enDbm.waitGroup.cpu}1`,
    ]);
    const first = only(stub.calls(`GET ${DB}/samples`));
    expect(first.query.get('limit')).toBe('200');
    expect(first.query.get('sort')).toBe('ts');
    // The list: newest first, each sample a link to its page at its time.
    const links = await screen.findAllByTestId('dbm-explorer-sample', {}, FIND);
    expect(only(links)).toHaveAttribute(
      'href',
      expect.stringMatching(new RegExp(`/databases/${DB_ORDERS}/samples/61\\?.*ts=${String(T0)}`)),
    );
    fireEvent.click(only(waits));
    await waitFor(() => {
      expect(app.url()).toContain('wait=lock');
    }, FIND);
    await waitFor(() => {
      expect(stub.calls(`GET ${DB}/samples`).at(-1)?.query.get('wait_group')).toBe('lock');
    }, FIND);
    expect(await screen.findByTestId('dbm-explorer-clear', {}, FIND)).toBeInTheDocument();
    // Over time: one column per step, the groups named in the legend.
    fireEvent.click(
      within(screen.getByTestId('dbm-explorer-view')).getByText(enDbm.explorer.views.series),
    );
    const columns = await screen.findAllByTestId('dbm-series-column', {}, FIND);
    expect(columns.map((c) => c.dataset.count)).toEqual(['0', '1', '1']);
    expect(screen.getAllByTestId('dbm-series-legend').map((l) => l.dataset.group)).toEqual([
      'cpu',
      'lock',
    ]);
    // Percentiles of the statement time.
    fireEvent.click(
      within(screen.getByTestId('dbm-explorer-view')).getByText(enDbm.explorer.views.percentiles),
    );
    expect(await screen.findByTestId('dbm-explorer-p90', {}, FIND)).toHaveTextContent('1.39s');
    // Top values of a dimension; a value filters on it.
    fireEvent.click(
      within(screen.getByTestId('dbm-explorer-view')).getByText(enDbm.explorer.views.top),
    );
    await waitFor(() => {
      expect(app.url()).toContain('view=top');
    }, FIND);
    await act(async () => {
      await app.router.navigate(`/databases/${DB_ORDERS}?tab=samples&view=top&top=user`);
    });
    const top = await screen.findAllByTestId('dbm-explorer-top-row', {}, FIND);
    expect(only(top)).toHaveTextContent('100%');
    const asked = stub.calls(`GET ${DB}/samples`).at(-1);
    expect(asked?.query.get('top')).toBe('user');
    expect(asked?.query.get('top_by')).toBe('count');
    expectTextOnly(screen.getByTestId('dbm-view'), PAYLOAD);
    fireEvent.click(within(only(top)).getByTestId('dbm-explorer-top-value'));
    await waitFor(() => {
      expect(stub.calls(`GET ${DB}/samples`).at(-1)?.query.get('user')).toBe(`app_${PAYLOAD}`);
    }, FIND);
  });
});

describe('T-UI-442 the SQL Server deadlock graph', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-442 sessions, resources and the wait and hold arrows from the server’s graph; names as SVG text', async () => {
    stub.on(`GET /api/v1/entities/${DB_ORDERS}`, () => envelope(MSSQL));
    stub.on(`GET ${DB}/deadlocks`, () => envelope([deadlockAnswer('dl-1')]));
    const graph = deadlockGraph();
    const victim = only(graph.processes);
    stub.on(`GET ${DB}/deadlocks/dl-1`, () =>
      envelope(
        deadlockAnswer('dl-1', {
          graph: {
            ...graph,
            processes: [
              { ...victim, application: untrusted(`shop ${PAYLOAD}`) },
              only(graph.processes, 1),
            ],
          },
        }),
      ),
    );
    await open(`/databases/${DB_ORDERS}?tab=sessions&view=history&focus=deadlocks`);
    const row = await screen.findByTestId('dbm-deadlock', {}, FIND);
    fireEvent.click(within(row).getByRole('button'));
    const svg = await screen.findByTestId('dbm-deadlock-svg', {}, FIND);
    const nodes = within(screen.getByTestId('dbm-deadlock-graph')).getAllByTestId('dbm-dl-process');
    expect(nodes.map((n) => n.dataset.victim)).toEqual(['true', undefined]);
    expect(
      within(screen.getByTestId('dbm-deadlock-graph')).getAllByTestId('dbm-dl-resource'),
    ).toHaveLength(2);
    const edges = within(screen.getByTestId('dbm-deadlock-graph')).getAllByTestId('dbm-dl-edge');
    expect(edges.map((e) => e.dataset.kind)).toEqual(['waits', 'holds', 'waits', 'holds']);
    // Every collected name in the drawing is a text node of a <text> element.
    expect(svg.querySelectorAll('foreignObject')).toHaveLength(0);
    expect(svg.textContent).toContain('shop <img');
    const processRows = screen.getAllByTestId('dbm-dl-process-row');
    expect(processRows).toHaveLength(2);
    expect(only(processRows)).toHaveTextContent(enDbm.deadlocks.victimPill);
    expect(only(processRows)).toHaveTextContent(enDbm.deadlocks.inCycle);
    expect(within(only(processRows)).getByTestId('dbm-dl-query')).toHaveAttribute(
      'href',
      expect.stringContaining(`/databases/${DB_ORDERS}/queries/1001`),
    );
    expect(only(screen.getAllByTestId('dbm-dl-resource-row'))).toHaveTextContent('62 (X)');
    expectTextOnly(screen.getByTestId('dbm-view'), PAYLOAD);
  });
});

describe('T-UI-443 recommendations are always there', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-443 none found: the tab stays and says when the server computed them', async () => {
    stub.on(`GET ${DB}/recommendations`, () =>
      envelope([], { generated_at: new Date(T0).toISOString() }),
    );
    await open(`/databases/${DB_ORDERS}`);
    const tab = await screen.findByTestId('dbm-tab-recommendations', {}, FIND);
    expect(tab).toHaveTextContent(enDbm.tab.recommendations);
    fireEvent.click(tab);
    expect(await screen.findByTestId('dbm-recommendations-none', {}, FIND)).toHaveTextContent(
      enDbm.recommendations.none,
    );
    expect(screen.getByTestId('dbm-recommendations-computed')).toHaveTextContent(/Last computed/);
  });

  it('T-UI-443 a missing index from sequential scans: its source, the evidence and the queries behind it; a new kind', async () => {
    stub.on(`GET ${DB}/recommendations`, () =>
      envelope([
        recommendation('missing_index', {
          database: untrusted('shop'),
          schema: untrusted('public'),
          table: untrusted('orders'),
          detail: {
            source: 'seq_scan',
            equality_columns: ['customer'],
            inequality_columns: [],
            live_rows: 2_400_000,
            seq_scans: 1800,
            seq_scan_share: 0.99,
            queries: ['1001', '1002'],
          },
        }),
        recommendation('disk_queue_depth', {
          severity: 'info',
          detail: { source: 'cloudwatch', avg_disk_queue_depth: 12.5, minutes: 60 },
        }),
      ]),
    );
    await open(`/databases/${DB_ORDERS}?tab=recommendations`);
    const items = await screen.findAllByTestId('dbm-recommendation', {}, FIND);
    const missing = only(items);
    expect(within(missing).getByTestId('dbm-rec-source')).toHaveTextContent(
      enDbm.recommendations.source.seq_scan,
    );
    const detail = within(missing).getByTestId('dbm-rec-detail');
    expect(detail).toHaveTextContent('customer');
    expect(detail).toHaveTextContent('99%');
    expect(detail).not.toHaveTextContent(enDbm.recommendations.detail.source);
    const links = within(missing).getAllByTestId('dbm-rec-query-link');
    expect(links.map((l) => l.getAttribute('href'))).toEqual([
      expect.stringContaining(`/databases/${DB_ORDERS}/queries/1001`),
      expect.stringContaining(`/databases/${DB_ORDERS}/queries/1002`),
    ]);
    const disk = only(items, 1);
    expect(disk).toHaveTextContent(enDbm.recommendations.kind.disk_queue_depth);
    expect(within(disk).getByTestId('dbm-rec-source')).toHaveTextContent(
      enDbm.recommendations.source.cloudwatch,
    );
    // The kind filter offers the new kind too.
    expect(screen.getByTestId('dbm-recommendations-kind')).toHaveTextContent(
      enDbm.recommendations.kind.disk_queue_depth,
    );
  });
});

describe('T-UI-444 a page opened from a database alert', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-444 the query page of the alert says so and leads back to the alert', async () => {
    stub.on(`GET ${DB}/queries/1001`, () => envelope(queryDetail('1001', 'SELECT 1')));
    stub.on(`GET ${DB}/queries/1001/samples`, () => envelope([]));
    signedIn(stub, {});
    renderApp(
      `/databases/${DB_ORDERS}/queries/1001?from=2026-12-08T08:30:00.000Z&to=2026-12-08T09:30:00.000Z&alert=ev-42`,
    );
    const note = await screen.findByTestId('dbm-alert-note', {}, FIND);
    expect(note).toHaveTextContent(enDbm.common.fromAlert);
    expect(within(note).getByTestId('dbm-alert-history')).toHaveAttribute(
      'href',
      '/alerts?alert=ev-42',
    );
    expect(await screen.findByTestId('dbm-query-page', {}, FIND)).toHaveAttribute(
      'data-signature',
      '1001',
    );
  });
});

describe('T-UI-446 the role column of a single instance', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-446 the role column appears once the summary names a role, after the list is drawn', async () => {
    stub.on('GET /api/v1/entities', () =>
      envelope([
        dbEntity('81', 'postgresql://pg-main:5432', {
          name: 'pg-main',
          monitored: true,
          sources: ['discovery', 'integration'],
        }),
      ]),
    );
    stub.on('GET /api/v1/databases/dbm/summary', () =>
      envelope([summaryRow('81', { replication_role: 'primary' })]),
    );
    signedIn(stub, {});
    renderApp('/databases');
    const page = await screen.findByTestId('databases-page', {}, FIND);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    // The table is drawn before the summary answers; the role column still shows up.
    await waitFor(() => {
      expect(within(rowOf('81')).getByTestId('db-role')).toHaveAttribute('data-role', 'primary');
    }, FIND);
    expect(within(rowOf('81')).getByTestId('db-role')).toHaveTextContent(enDbm.role.primary);
  });
});

describe('T-UI-447 the metrics tab with many groups', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-447 many engine metric groups are one list, not a row of buttons wider than the screen', async () => {
    const words = ['activity', 'archiver', 'bgwriter', 'blk', 'buffer', 'commits', 'locks', 'wal'];
    stub.on('GET /api/v1/metrics/names', () =>
      envelope(
        words.map((word) => ({
          name: untrusted(`postgresql_${word}_total`),
          kind: 'counter',
          unit: null,
          entity_kind: 'database',
          series_count: 1,
          dropped_points_24h: 0,
        })),
      ),
    );
    await open(`/databases/${DB_ORDERS}?tab=metrics`);
    const picker = await screen.findByTestId('dbm-metrics-group', {}, FIND);
    expect(picker.querySelectorAll('[role="radio"]')).toHaveLength(0);
    expect(within(picker).getByText('activity (1)')).toBeInTheDocument();
  });
});
