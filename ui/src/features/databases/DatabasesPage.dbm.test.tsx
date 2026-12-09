// SPDX-License-Identifier: Apache-2.0
//
// T-UI-dbm-20, T-UI-dbm-21: the database list's monitoring columns and filters (docs/21 §8 (1),
// docs/15 §9.22, ADR-0011 C-306): the last 15 minutes of the monitored rows (load by wait group,
// average latency, throughput, connection usage with the limit, warning at 80 %), asked once for
// the monitored rows only; a failed summary says so while a server without it shows the stage-1
// list; the tag and calling-application filters in the URL. The whole app runs with the HTTP
// boundary stubbed.
// Requirements (test/README.md §5): { type: 'req', description: 'C-306' }
import { screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';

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

import { summaryRow } from './testing/dbmFixtures';
import {
  dbEntity,
  DB_BILLING,
  DB_ORDERS,
  DB_REPORTS,
  healthAnswer,
  relation,
  serviceRef,
} from './testing/fixtures';

let stub: ApiStub;
const FIND = { timeout: 5000 };
const SUMMARY = 'GET /api/v1/databases/dbm/summary';

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

const ROWS = [
  dbEntity(DB_ORDERS, 'postgresql://pg-orders:5432', {
    name: 'orders-db',
    sources: ['discovery', 'integration'],
    monitored: true,
    tags: { tier: 'gold' },
  }),
  dbEntity(DB_BILLING, 'mysql://billing:3306', {
    name: 'billing-db',
    sources: ['discovery', 'integration'],
    monitored: true,
    tags: { tier: 'silver' },
  }),
  dbEntity(DB_REPORTS, 'db2://reports:50000', { name: 'reports-db' }),
];

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on('GET /api/v1/entities', () => envelope(ROWS));
  stub.on('POST /api/v1/metrics/query', () =>
    envelope(
      healthAnswer([
        ['pg-orders:5432', [0, 0, 0]],
        ['billing:3306', [0, 0, 0]],
      ]),
    ),
  );
  stub.on(`GET /api/v1/entities/${DB_ORDERS}/relations`, () =>
    envelope([relation('uses', 'in', serviceRef('11', 1))]),
  );
  stub.on(`GET /api/v1/entities/${DB_BILLING}/relations`, () =>
    envelope([relation('uses', 'in', serviceRef('13', 3))]),
  );
  stub.on(`GET /api/v1/entities/${DB_REPORTS}/relations`, () => envelope([]));
});

afterEach(() => {
  uninstallApiStub();
});

async function openList(path = '/databases') {
  signedIn(stub, {});
  renderApp(path);
  const page = await screen.findByTestId('databases-page', {}, FIND);
  await waitFor(() => {
    expect(page).toHaveAttribute('data-state', 'ready');
  }, FIND);
  return page;
}

function rowOf(id: string): HTMLElement {
  const row = document.querySelector<HTMLElement>(`[data-entity-id="${id}"]`);
  if (row === null) {
    throw new Error(`no row ${id}`);
  }
  return row;
}

function listedIds(): (string | undefined)[] {
  return [...document.querySelectorAll<HTMLElement>('[data-entity-id]')].map(
    (r) => r.dataset.entityId,
  );
}

describe('T-UI-dbm-20 database list monitoring columns', () => {
  it('T-UI-dbm-20 load, latency and connections of the monitored rows from one summary read', async () => {
    stub.on(SUMMARY, () =>
      envelope([
        summaryRow(DB_ORDERS),
        summaryRow(DB_BILLING, {
          connections_used: 10,
          connections_max: 100,
          load_by_wait_group: {},
          load: 0.4,
        }),
      ]),
    );
    await openList();
    const orders = rowOf(DB_ORDERS);
    expect(await within(orders).findByTestId('db-connections', {}, FIND)).toHaveAttribute(
      'data-usage',
      '0.85',
    );
    expect(within(orders).getByTestId('db-connections')).toHaveClass('dbm-num--warn');
    expect(within(orders).getByTestId('db-connections')).toHaveTextContent('85');
    expect(within(orders).getByTestId('db-load')).toBeInTheDocument();
    const billing = rowOf(DB_BILLING);
    expect(within(billing).getByTestId('db-connections')).not.toHaveClass('dbm-num--warn');
    // The unmonitored row has no figures.
    expect(within(rowOf(DB_REPORTS)).queryByTestId('db-connections')).toBeNull();
    // One read for the monitored rows only, over the last 15 minutes.
    const calls = stub.calls(SUMMARY);
    expect(calls.length).toBeGreaterThan(0);
    const ids = (calls[0]?.query.get('entity_ids') ?? '').split(',').sort();
    expect(ids).toEqual([DB_ORDERS, DB_BILLING].sort());
    const from = Date.parse(calls[0]?.query.get('from') ?? '');
    const to = Date.parse(calls[0]?.query.get('to') ?? '');
    expect(to - from).toBe(15 * 60_000);
  });

  it('T-UI-dbm-20 a failed summary says so', async () => {
    stub.on(SUMMARY, () => errorBody(500, 'internal'));
    await openList();
    expect(await screen.findByTestId('db-summary-error', {}, FIND)).toBeInTheDocument();
    expect(listedIds()).toHaveLength(3);
  });

  it('T-UI-dbm-20 a server without the summary (404) shows the list as before, without a warning', async () => {
    await openList();
    await waitFor(() => {
      expect(stub.calls(SUMMARY).length).toBeGreaterThan(0);
    }, FIND);
    expect(screen.queryByTestId('db-summary-error')).toBeNull();
    expect(listedIds()).toHaveLength(3);
  });
});

describe('T-UI-dbm-21 database list filters: tag and calling application', () => {
  it('T-UI-dbm-21 the tag in the URL keeps the rows that carry it', async () => {
    stub.on(SUMMARY, () => envelope([]));
    await openList('/databases?tag=tier%3Dgold');
    expect(listedIds()).toEqual([DB_ORDERS]);
    expect(screen.getByTestId('db-filter-tag')).toBeInTheDocument();
  });

  it('T-UI-dbm-21 the calling application keeps the rows its services use', async () => {
    stub.on(SUMMARY, () => envelope([]));
    await openList('/databases?caller=3');
    await waitFor(() => {
      expect(listedIds()).toEqual([DB_BILLING]);
    }, FIND);
    expect(screen.getByTestId('db-filter-caller')).toBeInTheDocument();
  });
});
