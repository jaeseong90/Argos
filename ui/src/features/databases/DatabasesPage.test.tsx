// SPDX-License-Identifier: Apache-2.0
//
// T-UI-153: the database list /databases (docs/15 §9.22, ADR-0011 C-295 (5)) in every state:
// loading, empty with the next step (how databases appear; administrators can register one), empty
// because of the team filter, error with retry, and the data (vendor, address, monitoring state
// with the last connection check, cluster, services that use it, last seen), partial data (the
// check or a row's services cannot be read), the vendor and monitoring filters, the server search,
// paging to 1,000 rows, the services read from the relations of the first 25 rows only, and
// collected names as text. The whole app runs with the HTTP boundary stubbed.
// Requirements (test/README.md §5): { type: 'req', description: 'C-293' }, { type: 'req', description: 'SEC-60' }
import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
  type StubRequest,
} from '../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../test/renderApp';
import { DATABASE_LIST_MAX, USED_BY_LOOKUP_MAX } from '../../api/databases';
import { XSS_PAYLOADS } from '../../components/testing/xssPayloads';
import enDatabases from '../../locales/en/databases.json';

import { DATABASE_LIST_SEARCH_DEBOUNCE_MS } from './DatabasesPage';
import {
  dbEntity,
  DB_BILLING,
  DB_ORDERS,
  DB_REPORTS,
  healthAnswer,
  relation,
  serviceRef,
} from './testing/fixtures';

// The area overview above the list draws its load chart with uPlot (ADR-0011 C-326).
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

let stub: ApiStub;
const FIND = { timeout: 5000 };

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
});

const ROWS = [
  dbEntity(DB_ORDERS, 'postgresql://pg-orders:5432', {
    name: 'orders-db',
    sources: ['discovery', 'integration'],
    monitored: true,
    member_count: 2,
  }),
  dbEntity(DB_BILLING, 'mysql://billing:3306', { name: 'billing-db' }),
  dbEntity(DB_REPORTS, 'db2://reports:50000', { name: 'reports-db' }),
];

/** The page's list requests (the top bar's selector asks the same path with limit=200 too). */
function pageCalls(): StubRequest[] {
  return stub.calls('GET /api/v1/entities');
}

async function openList(path = '/databases', roles: string[] = ['viewer']) {
  signedIn(stub, { roles });
  const app = renderApp(path);
  const page = await screen.findByTestId('databases-page', {}, FIND);
  return { app, page };
}

function rowOf(id: string): HTMLElement {
  const row = document.querySelector<HTMLElement>(`[data-entity-id="${id}"]`);
  if (row === null) {
    throw new Error(`no row ${id}`);
  }
  return row;
}

describe('T-UI-153 database list states', () => {
  it('T-UI-153 shows the loading state until the list answers', async () => {
    // The page and the top bar's selector both ask; every answer waits for the release.
    const waiting: (() => void)[] = [];
    stub.on(
      'GET /api/v1/entities',
      () =>
        new Promise<Response>((resolve) => {
          waiting.push(() => {
            resolve(envelope(ROWS));
          });
        }),
    );
    const { page } = await openList();
    await waitFor(() => {
      expect(waiting.length).toBeGreaterThan(0);
    }, FIND);
    expect(page).toHaveAttribute('data-state', 'loading');
    expect(page).toHaveAttribute('aria-busy', 'true');
    act(() => {
      for (const release of waiting) release();
    });
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
  });

  it('T-UI-153 empty: says how databases appear; a viewer gets no register action', async () => {
    stub.on('GET /api/v1/entities', () => envelope([]));
    const { page } = await openList();
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'empty');
    }, FIND);
    const empty = screen.getByTestId('db-empty');
    expect(empty).toHaveTextContent(enDatabases.list.empty.title);
    expect(empty).toHaveTextContent(enDatabases.list.empty.description);
    expect(screen.queryByTestId('db-register-empty')).toBeNull();
    expect(screen.queryByTestId('db-register')).toBeNull();
  });

  it('T-UI-153 empty for an administrator: the next step opens Administration › Database monitoring', async () => {
    stub.on('GET /api/v1/entities', () => envelope([]));
    const { app, page } = await openList('/databases', ['admin']);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'empty');
    }, FIND);
    expect(screen.getByTestId('db-empty')).toHaveTextContent(
      enDatabases.list.empty.descriptionAdmin,
    );
    expect(screen.getByTestId('db-register')).toHaveAttribute('href', '/admin/integrations');
    fireEvent.click(screen.getByTestId('db-register-empty'));
    await waitFor(() => {
      expect(app.url()).toBe('/admin/integrations');
    }, FIND);
  });

  it('T-UI-153 empty because of the team filter: says so and offers all teams', async () => {
    localStorage.setItem('argos.ui.teamFilter', 'mine');
    stub.on('GET /api/v1/teams', () =>
      envelope([
        {
          id: 't-1',
          name: 'Payments',
          description: null,
          member_count: 1,
          mine: true,
          app_ids: [3],
        },
      ]),
    );
    stub.on('GET /api/v1/entities', (request) =>
      envelope(request.query.get('team') === 'mine' ? [] : ROWS),
    );
    const { page } = await openList();
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'empty');
    }, FIND);
    expect(screen.getByTestId('db-team-empty')).toHaveTextContent(enDatabases.list.teamEmpty.title);
    fireEvent.click(screen.getByTestId('db-team-all'));
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(localStorage.getItem('argos.ui.teamFilter')).toBe('all');
    localStorage.removeItem('argos.ui.teamFilter');
  });

  it('T-UI-153 error: the error state with retry, which asks again', async () => {
    let fail = true;
    stub.on('GET /api/v1/entities', () => (fail ? errorBody(503, 'unavailable') : envelope(ROWS)));
    const { page } = await openList();
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'error');
    }, FIND);
    fail = false;
    fireEvent.click(within(page).getByRole('button', { name: /retry/i }));
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
  });

  it('T-UI-153 data: vendor, address, monitoring state, used by and last seen, in the default order', async () => {
    stub.on('GET /api/v1/entities', () => envelope(ROWS));
    stub.on('POST /api/v1/metrics/query', () =>
      envelope(healthAnswer([['pg-orders:5432', [0, 0, 2]]])),
    );
    stub.on(`GET /api/v1/entities/${DB_ORDERS}/relations`, () =>
      envelope([
        relation('uses', 'in', serviceRef('11', 1)),
        relation('uses', 'in', serviceRef('13', 3)),
        relation('uses', 'in', serviceRef('14', null, 'legacy-batch')),
      ]),
    );
    stub.on(`GET /api/v1/entities/${DB_BILLING}/relations`, () => envelope([]));
    stub.on(`GET /api/v1/entities/${DB_REPORTS}/relations`, () => errorBody(500, 'internal'));
    const { page } = await openList('/databases?from=now-6h');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    // The default order (docs/26 §2.1.1, ADR-0011 C-326; listDefaultOrder, T-UI-493): monitored
    // databases before unmonitored ones, then the name: orders-db, then billing-db and reports-db.
    const ids = [...document.querySelectorAll<HTMLElement>('[data-entity-id]')].map(
      (row) => row.dataset.entityId,
    );
    expect(ids).toEqual([DB_ORDERS, DB_BILLING, DB_REPORTS]);
    const orders = rowOf(DB_ORDERS);
    expect(within(orders).getByTestId('db-row-link')).toHaveAttribute(
      'href',
      `/databases/${DB_ORDERS}?from=now-6h`,
    );
    expect(orders).toHaveTextContent('PostgreSQL');
    expect(orders).toHaveTextContent('pg-orders:5432');
    await waitFor(() => {
      expect(within(orders).getByTestId('db-monitoring')).toHaveAttribute('data-state', 'critical');
    }, FIND);
    expect(within(orders).getByTestId('db-cluster')).toHaveTextContent('Cluster · 2 members');
    // The first two services by their current application names, then "+1 more".
    await waitFor(() => {
      expect(within(orders).getByTestId('db-used-by')).toHaveAttribute('data-count', '3');
    }, FIND);
    const services = within(orders).getAllByTestId('db-service');
    expect(services.map((s) => s.textContent)).toEqual(['order-apiprod', 'billingprod']);
    expect(services[0]).toHaveAttribute('href', '/apps/1/dashboard?from=now-6h');
    expect(within(orders).getByTestId('db-used-by-more')).toHaveTextContent('+1 more');
    const billing = rowOf(DB_BILLING);
    expect(within(billing).getByTestId('db-monitoring')).toHaveAttribute(
      'data-state',
      'unmonitored',
    );
    await waitFor(() => {
      expect(within(billing).getByTestId('db-used-by-none')).toBeInTheDocument();
    }, FIND);
    // A vendor outside the four: "Other" and the reported name.
    const reports = rowOf(DB_REPORTS);
    expect(reports).toHaveTextContent('Other db2');
    await waitFor(() => {
      expect(within(reports).getByTestId('db-used-by-error')).toBeInTheDocument();
    }, FIND);
    expect(screen.getByTestId('db-summary')).toHaveTextContent('3 databases');
    expect(screen.getByTestId('db-summary')).toHaveTextContent('1 monitored');
    expect(screen.getByTestId('db-summary')).toHaveTextContent('2 not monitored');
    // A viewer has no monitoring setup column.
    expect(screen.queryByTestId('db-row-setup')).toBeNull();
  });

  it('T-UI-153 partial data: a failed check read says so and monitored rows show "Monitored"', async () => {
    stub.on('GET /api/v1/entities', () => envelope(ROWS));
    stub.on('POST /api/v1/metrics/query', () => errorBody(503, 'unavailable'));
    const { page } = await openList();
    await waitFor(() => {
      expect(screen.getByTestId('db-health-error')).toHaveTextContent(enDatabases.list.healthError);
    }, FIND);
    expect(page).toHaveAttribute('data-state', 'ready');
    expect(within(rowOf(DB_ORDERS)).getByTestId('db-monitoring')).toHaveAttribute(
      'data-state',
      'monitored',
    );
    expect(within(rowOf(DB_BILLING)).getByTestId('db-monitoring')).toHaveAttribute(
      'data-state',
      'unmonitored',
    );
  });

  it('T-UI-153 a monitored database without a check in 15 minutes shows "No recent check"; the monitoring filter keeps monitored ones', async () => {
    stub.on('GET /api/v1/entities', () =>
      envelope([
        ...ROWS,
        dbEntity('5', 'sqlserver://mssql1:1433', { name: 'quiet-db', monitored: true }),
      ]),
    );
    stub.on('POST /api/v1/metrics/query', () =>
      envelope(healthAnswer([['pg-orders:5432', [0, 0, 0]]])),
    );
    await openList('/databases?monitoring=monitored');
    await waitFor(() => {
      expect(within(rowOf(DB_ORDERS)).getByTestId('db-monitoring')).toHaveAttribute(
        'data-state',
        'ok',
      );
    }, FIND);
    expect(within(rowOf('5')).getByTestId('db-monitoring')).toHaveAttribute(
      'data-state',
      'no_recent',
    );
    expect(within(rowOf('5')).getByTestId('db-monitoring')).toHaveTextContent(
      enDatabases.monitoring.health.no_recent,
    );
    expect(document.querySelector(`[data-entity-id="${DB_BILLING}"]`)).toBeNull();
    // Problems first when sorted by the monitoring column: no recent check before OK.
    expect(screen.queryByTestId('db-health-error')).toBeNull();
  });

  it('T-UI-153 asks for no check when no database is monitored', async () => {
    stub.on('GET /api/v1/entities', () => envelope([ROWS[1], ROWS[2]]));
    const { page } = await openList();
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(stub.calls('POST /api/v1/metrics/query')).toHaveLength(0);
  });

  it('T-UI-153 administrators get the setup link per row', async () => {
    stub.on('GET /api/v1/entities', () => envelope(ROWS));
    const { page } = await openList('/databases', ['admin']);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(within(rowOf(DB_ORDERS)).getByTestId('db-row-settings')).toHaveAttribute(
      'href',
      '/admin/integrations',
    );
    expect(within(rowOf(DB_BILLING)).getByTestId('db-row-setup')).toHaveTextContent(
      enDatabases.list.setUp,
    );
  });

  it('T-UI-153 the vendor and monitoring filters narrow the loaded rows; no match offers clearing them', async () => {
    stub.on('GET /api/v1/entities', () => envelope(ROWS));
    const { app, page } = await openList('/databases?vendor=mysql');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(document.querySelectorAll('[data-entity-id]')).toHaveLength(1);
    expect(rowOf(DB_BILLING)).toBeInTheDocument();
    act(() => {
      void app.router.navigate('/databases?vendor=mysql&monitoring=monitored');
    });
    await waitFor(() => {
      expect(document.querySelectorAll('[data-entity-id]')).toHaveLength(0);
    }, FIND);
    expect(page).toHaveTextContent(enDatabases.list.noMatch.title);
    fireEvent.click(within(page).getByRole('button', { name: /clear/i }));
    await waitFor(() => {
      expect(app.url()).toBe('/databases');
    }, FIND);
    await waitFor(() => {
      expect(document.querySelectorAll('[data-entity-id]')).toHaveLength(3);
    }, FIND);
  });

  it('T-UI-153 the search goes to the server after a pause and keeps the rows while it loads', async () => {
    const user = userEvent.setup();
    stub.on('GET /api/v1/entities', (request) => {
      const q = request.query.get('q');
      return envelope(q === null ? ROWS : ROWS.filter((row) => String(row.name).includes(q)));
    });
    const { app, page } = await openList();
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    await user.type(screen.getByTestId('db-search'), 'orders');
    await waitFor(
      () => {
        expect(app.url()).toBe('/databases?q=orders');
      },
      { timeout: DATABASE_LIST_SEARCH_DEBOUNCE_MS + 3000 },
    );
    await waitFor(() => {
      expect(document.querySelectorAll('[data-entity-id]')).toHaveLength(1);
    }, FIND);
    // One request for the finished text, none per key.
    const searches = pageCalls().filter((c) => c.query.has('q'));
    expect(searches.map((c) => c.query.get('q'))).toEqual(['orders']);
    expect(screen.getByTestId('db-search')).toHaveValue('orders');
    // A search without results keeps the search box (not the empty "no databases yet" state).
    await user.clear(screen.getByTestId('db-search'));
    await user.type(screen.getByTestId('db-search'), 'nothing');
    await waitFor(
      () => {
        expect(page).toHaveTextContent(enDatabases.list.noMatch.title);
      },
      { timeout: DATABASE_LIST_SEARCH_DEBOUNCE_MS + 3000 },
    );
    expect(page).toHaveAttribute('data-state', 'ready');
    expect(screen.getByTestId('db-search')).toBeInTheDocument();
  });

  it('T-UI-153 loads more pages on demand and stops at 1,000 rows with the note to search', async () => {
    const page200 = (start: number) =>
      Array.from({ length: 200 }, (_, i) =>
        dbEntity(String(start + i + 1), `postgresql://h${String(start + i + 1)}:5432`, {
          name: `db-${String(start + i + 1).padStart(4, '0')}`,
        }),
      );
    stub.on('GET /api/v1/entities', (request) => {
      const cursor = request.query.get('cursor');
      const start = cursor === null ? 0 : Number(cursor);
      return envelope(page200(start), { next_cursor: String(start + 200) });
    });
    const { page } = await openList('/databases?vendor=postgresql');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(screen.getByTestId('db-filters-partial')).toBeInTheDocument();
    for (let i = 1; i < DATABASE_LIST_MAX / 200; i += 1) {
      fireEvent.click(await screen.findByTestId('db-load-more', {}, FIND));
      await waitFor(() => {
        expect(screen.getByTestId('db-summary')).toHaveTextContent(
          `${(200 * (i + 1)).toLocaleString('en')} databases`,
        );
      }, FIND);
    }
    expect(screen.queryByTestId('db-load-more')).toBeNull();
    expect(screen.getByTestId('db-cap')).toHaveTextContent('The first 1,000 databases');
    // The services of the first 25 rows only, whatever the number of rows loaded.
    expect(
      new Set(stub.requests.filter((r) => r.path.endsWith('/relations')).map((r) => r.path)).size,
    ).toBe(USED_BY_LOOKUP_MAX);
  });

  it('T-UI-153 reads the relations of the first 25 rows only; the others link to their screen', async () => {
    const many = Array.from({ length: USED_BY_LOOKUP_MAX + 5 }, (_, i) =>
      dbEntity(String(i + 1), `mysql://m${String(i + 1)}:3306`, {
        name: `db-${String(i + 1).padStart(3, '0')}`,
      }),
    );
    stub.on('GET /api/v1/entities', () => envelope(many));
    for (let i = 1; i <= many.length; i += 1) {
      stub.on(`GET /api/v1/entities/${String(i)}/relations`, () => envelope([]));
    }
    const { page } = await openList();
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    await waitFor(() => {
      expect(screen.getAllByTestId('db-used-by-none')).toHaveLength(USED_BY_LOOKUP_MAX);
    }, FIND);
    const lookups = stub.requests.filter((r) => r.path.endsWith('/relations'));
    expect(lookups).toHaveLength(USED_BY_LOOKUP_MAX);
    expect(within(rowOf('30')).getByTestId('db-used-by-open')).toHaveAttribute(
      'href',
      '/databases/30',
    );
  });

  it('T-UI-153 renders collected names and addresses as text (XSS seeds)', async () => {
    const payload = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
    stub.on('GET /api/v1/entities', () =>
      envelope([dbEntity('1', `mysql://${payload}:3306`, { name: payload })]),
    );
    const { page } = await openList();
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(rowOf('1')).toHaveTextContent(payload);
    expect(page.querySelector('img')).toBeNull();
    for (const element of page.querySelectorAll('[title]')) {
      expect(element.getAttribute('title')).not.toContain(payload);
    }
  });
});
