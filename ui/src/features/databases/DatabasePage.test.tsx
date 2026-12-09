// SPDX-License-Identifier: Apache-2.0
//
// T-UI-154: one database /databases/:entityId (docs/15 §9.22, ADR-0011 C-295 (5)): the summary
// until database monitoring collects more: identity (aliases, teams, cluster membership), the
// monitoring state with the last connection check or how to enable monitoring (administrators:
// Administration › Database monitoring; others: who to ask), the related services linked to their
// dashboards, cluster members, the host and the tags; not found for an unknown, hidden or
// non-database entity and for a malformed id; error with retry; a failed relation or check read
// leaves the rest of the page. Collected strings render as text.
// Requirements (test/README.md §5): { type: 'req', description: 'C-293' }, { type: 'req', description: 'SEC-60' }
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../test/renderApp';
import { XSS_PAYLOADS } from '../../components/testing/xssPayloads';
import enDatabases from '../../locales/en/databases.json';

import {
  dbEntity,
  DB_BILLING,
  DB_ORDERS,
  healthAnswer,
  relation,
  serviceRef,
} from './testing/fixtures';

// The overview tab's metric charts draw with uPlot (ADR-0011 C-306).
await vi.hoisted(async () => {
  (await import('../../charts/testing/uplotDom')).installUplotDom();
});

let stub: ApiStub;
const FIND = { timeout: 5000 };

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on('GET /api/v1/entities', () => envelope([]));
});

afterEach(() => {
  uninstallApiStub();
});

async function openDatabase(id: string, roles: string[] = ['viewer'], query = '') {
  signedIn(stub, { roles });
  const app = renderApp(`/databases/${id}${query}`);
  const page = await screen.findByTestId('database-page', {}, FIND);
  return { app, page };
}

const ORDERS = dbEntity(DB_ORDERS, 'postgresql://pg-orders.internal:5432', {
  name: 'orders-db',
  sources: ['discovery'],
  tags: { db_vendor: 'postgresql', db_instance: 'pg-orders.internal:5432', tier: 'gold' },
  teams: [{ id: 't-1', name: 'Payments' }],
  aliases: [{ identity_key: 'postgresql://orders-rw.internal:5432', source: 'admin' }],
  member_of: [{ id: '77', name: 'orders-cluster' }],
});

describe('T-UI-154 one database', () => {
  it('T-UI-154 a discovered database: identity, tags, the services that use it and how to ask for monitoring', async () => {
    stub.on(`GET /api/v1/entities/${DB_ORDERS}`, () => envelope(ORDERS));
    stub.on(`GET /api/v1/entities/${DB_ORDERS}/relations`, () =>
      envelope([
        relation('uses', 'in', serviceRef('11', 1)),
        relation('uses', 'in', serviceRef('14', null, 'legacy-batch')),
        relation('hosted_on', 'out', dbEntity('30', 'db-host-1', { kind: 'host' })),
        relation(
          'member_of',
          'out',
          dbEntity('77', 'postgresql://orders-cluster:5432', {
            name: 'orders-cluster',
            member_count: 2,
          }),
        ),
      ]),
    );
    const { page } = await openDatabase(DB_ORDERS, ['viewer'], '?from=now-6h');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(page).toHaveAttribute('data-entity-id', DB_ORDERS);
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent('orders-db');
    expect(screen.getByTestId('database-vendor')).toHaveTextContent('PostgreSQL');
    expect(screen.getByTestId('database-address')).toHaveTextContent('pg-orders.internal:5432');
    expect(screen.getByTestId('database-identity-key')).toHaveTextContent(
      'postgresql://pg-orders.internal:5432',
    );
    expect(screen.getByTestId('database-sources')).toHaveTextContent(
      enDatabases.detail.source.discovery,
    );
    expect(screen.getByTestId('database-teams')).toHaveTextContent('Payments');
    expect(screen.getByTestId('database-aliases')).toHaveTextContent(
      'postgresql://orders-rw.internal:5432',
    );
    expect(within(screen.getByTestId('database-member-of')).getByRole('link')).toHaveAttribute(
      'href',
      '/databases/77?from=now-6h',
    );
    expect(screen.getAllByTestId('database-tag').map((row) => row.textContent)).toEqual([
      'db_instancepg-orders.internal:5432',
      'db_vendorpostgresql',
      'tiergold',
    ]);
    // Not monitored: what that means and whom to ask (no register action for a viewer).
    expect(screen.getByTestId('database-monitoring')).toHaveAttribute('data-state', 'unmonitored');
    expect(screen.getByTestId('database-enable-hint')).toHaveTextContent(
      enDatabases.detail.unmonitoredAsk,
    );
    expect(screen.queryByTestId('database-register')).toBeNull();
    expect(screen.queryByTestId('database-integrations')).toBeNull();
    // Related: the application by its current name, linked to its dashboard; the other by its
    // relation's name; the host.
    const services = await screen.findAllByTestId('db-service', {}, FIND);
    expect(services.map((s) => s.textContent)).toEqual(['order-apiprod', 'legacy-batch']);
    expect(services[0]).toHaveAttribute('href', '/apps/1/dashboard?from=now-6h');
    expect(services[1]?.tagName).toBe('SPAN');
    expect(screen.getByTestId('database-hosts')).toHaveTextContent('db-host-1');
    expect(within(screen.getByTestId('database-clusters')).getByRole('link')).toHaveTextContent(
      'orders-cluster',
    );
    // No check is asked for a database that is not monitored.
    expect(stub.calls('POST /api/v1/metrics/query')).toHaveLength(0);
    // The way back keeps the global keys.
    expect(screen.getByTestId('database-back')).toHaveAttribute('href', '/databases?from=now-6h');
  });

  it('T-UI-154 an administrator gets the register action for a database that is not monitored', async () => {
    stub.on(`GET /api/v1/entities/${DB_ORDERS}`, () => envelope(ORDERS));
    stub.on(`GET /api/v1/entities/${DB_ORDERS}/relations`, () => envelope([]));
    const { page } = await openDatabase(DB_ORDERS, ['admin']);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(screen.getByTestId('database-enable-hint')).toHaveTextContent(
      enDatabases.detail.unmonitoredAdmin,
    );
    expect(screen.getByTestId('database-register')).toHaveAttribute('href', '/admin/integrations');
    expect(screen.getByTestId('database-integrations')).toHaveTextContent(
      enDatabases.detail.registerAction,
    );
    expect(await screen.findByTestId('database-used-by-empty', {}, FIND)).toHaveTextContent(
      enDatabases.detail.usedByEmpty,
    );
  });

  it('T-UI-154 a monitored database: the last check of its address', async () => {
    stub.on(`GET /api/v1/entities/${DB_BILLING}`, () =>
      envelope(
        dbEntity(DB_BILLING, 'mysql://billing:3306', {
          sources: ['discovery', 'integration'],
          monitored: true,
        }),
      ),
    );
    stub.on(`GET /api/v1/entities/${DB_BILLING}/relations`, () => envelope([]));
    stub.on('POST /api/v1/metrics/query', () =>
      envelope(healthAnswer([['billing:3306', [0, null, 1]]])),
    );
    const { page } = await openDatabase(DB_BILLING, ['admin']);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    const card = screen.getByTestId('database-monitoring-monitored');
    expect(card).toHaveTextContent(enDatabases.detail.monitoredText);
    expect(await within(card).findByTestId('database-check', {}, FIND)).toHaveAttribute(
      'data-state',
      'warning',
    );
    expect(card.querySelector('time')).toHaveAttribute('dateTime', '2026-12-07T09:00:00.000Z');
    // The check is the metrics query of the connection item (the overview tab asks its own).
    const check = stub
      .calls('POST /api/v1/metrics/query')
      .map((call) => call.body as { queries: { filters?: Record<string, string[]> }[] })
      .find((body) => body.queries[0]?.filters?.item?.[0] === 'connection');
    expect(check?.queries[0]?.filters).toEqual({
      item: ['connection'],
      db_instance: ['billing:3306'],
    });
    expect(screen.getByTestId('database-monitoring')).toHaveAttribute('data-state', 'warning');
    expect(screen.getByTestId('database-integrations')).toHaveTextContent(
      enDatabases.detail.openSettings,
    );
    expect(screen.queryByTestId('database-register')).toBeNull();
  });

  it('T-UI-154 a registered database without a check in 15 minutes says so; a failed read says that', async () => {
    stub.on(`GET /api/v1/entities/${DB_BILLING}`, () =>
      envelope(
        dbEntity(DB_BILLING, 'mysql://billing:3306', { sources: ['integration'], monitored: true }),
      ),
    );
    stub.on(`GET /api/v1/entities/${DB_BILLING}/relations`, () => envelope([]));
    stub.on('POST /api/v1/metrics/query', () => envelope(healthAnswer([])));
    await openDatabase(DB_BILLING);
    expect(await screen.findByTestId('database-no-check', {}, FIND)).toHaveTextContent(
      enDatabases.detail.noCheck,
    );
    expect(screen.getByTestId('database-monitoring')).toHaveAttribute('data-state', 'no_recent');
  });

  it('T-UI-154 a failed check read leaves the page and says the check could not be read', async () => {
    stub.on(`GET /api/v1/entities/${DB_BILLING}`, () =>
      envelope(dbEntity(DB_BILLING, 'mysql://billing:3306', { monitored: true })),
    );
    stub.on(`GET /api/v1/entities/${DB_BILLING}/relations`, () => envelope([]));
    stub.on('POST /api/v1/metrics/query', () => errorBody(500, 'internal'));
    await openDatabase(DB_BILLING);
    expect(await screen.findByTestId('database-check-unavailable', {}, FIND)).toHaveTextContent(
      enDatabases.detail.checkUnavailable,
    );
    expect(screen.getByTestId('database-monitoring')).toHaveAttribute('data-state', 'monitored');
  });

  it('T-UI-154 a cluster lists its member instances as links', async () => {
    stub.on('GET /api/v1/entities/77', () =>
      envelope(
        dbEntity('77', 'postgresql://orders-cluster:5432', {
          name: 'orders-cluster',
          member_count: 2,
          sources: ['integration'],
          monitored: true,
        }),
      ),
    );
    stub.on('GET /api/v1/entities/77/relations', () =>
      envelope([
        relation('member_of', 'in', dbEntity('78', 'postgresql://orders-1:5432')),
        relation('member_of', 'in', dbEntity('79', 'postgresql://orders-2:5432')),
      ]),
    );
    stub.on('POST /api/v1/metrics/query', () => envelope(healthAnswer([])));
    await openDatabase('77');
    expect(await screen.findByTestId('database-cluster', {}, FIND)).toHaveTextContent(
      'Cluster · 2 members',
    );
    expect(screen.getByTestId('database-members')).toHaveTextContent('2 member instances');
    const members = await screen.findByTestId('database-cluster-members', {}, FIND);
    expect(
      within(members)
        .getAllByRole('link')
        .map((a) => a.getAttribute('href')),
    ).toEqual(['/databases/78', '/databases/79']);
  });

  it.each([
    ['an unknown or hidden id (404)', '77', () => errorBody(404, 'not_found')],
    [
      'an entity of another kind',
      '78',
      () => envelope({ ...dbEntity('78', 'host-a'), kind: 'host' }),
    ],
  ])('T-UI-154 not found for %s, with the way back to the list', async (_what, id, answer) => {
    stub.on(`GET /api/v1/entities/${id}`, answer);
    const { app, page } = await openDatabase(id);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'not_found');
    }, FIND);
    expect(screen.getByTestId('database-not-found')).toHaveTextContent(
      enDatabases.detail.notFound.title,
    );
    fireEvent.click(within(screen.getByTestId('database-not-found')).getByRole('button'));
    await waitFor(() => {
      expect(app.url()).toBe('/databases');
    }, FIND);
  });

  it('T-UI-154 a malformed id is not found without a request', async () => {
    const { page } = await openDatabase('not-a-number');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'not_found');
    }, FIND);
    expect(stub.requests.some((r) => r.path.startsWith('/api/v1/entities/'))).toBe(false);
  });

  it('T-UI-154 error with retry; a failed relation read leaves the rest of the page', async () => {
    let fail = true;
    stub.on(`GET /api/v1/entities/${DB_ORDERS}`, () =>
      fail ? errorBody(503, 'unavailable') : envelope(ORDERS),
    );
    stub.on(`GET /api/v1/entities/${DB_ORDERS}/relations`, () => errorBody(500, 'internal'));
    const { page } = await openDatabase(DB_ORDERS);
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'error');
    }, FIND);
    fail = false;
    fireEvent.click(within(page).getByRole('button', { name: /retry/i }));
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(await screen.findByTestId('database-related-error', {}, FIND)).toHaveTextContent(
      enDatabases.detail.relatedError,
    );
    expect(screen.getByTestId('database-identity')).toBeInTheDocument();
    expect(screen.getByTestId('database-tags')).toBeInTheDocument();
  });

  it('T-UI-154 renders collected names, addresses and tags as text (XSS seeds)', async () => {
    const payload = XSS_PAYLOADS[1] ?? '"><svg/onload=alert(1)>';
    stub.on('GET /api/v1/entities/5', () =>
      envelope(
        dbEntity('5', `oracle://${payload}:1521/SVC`, { name: payload, tags: { note: payload } }),
      ),
    );
    stub.on('GET /api/v1/entities/5/relations', () =>
      envelope([relation('uses', 'in', serviceRef('11', null, payload))]),
    );
    const { page } = await openDatabase('5');
    await waitFor(() => {
      expect(page).toHaveAttribute('data-state', 'ready');
    }, FIND);
    await screen.findByTestId('db-service', {}, FIND);
    expect(screen.getByRole('heading', { level: 1 })).toHaveTextContent(payload);
    expect(page.querySelector('svg[onload], img')).toBeNull();
    for (const element of document.querySelectorAll('[title]')) {
      expect(element.getAttribute('title')).not.toContain(payload);
    }
  });
});
