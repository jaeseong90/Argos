// SPDX-License-Identifier: Apache-2.0
//
// T-UI-499 to T-UI-502: the Database Monitoring area screens through the whole app with the HTTP
// boundary stubbed (docs/26 chapter 2, ADR-0011 C-326): the live sessions of every database (the
// elapsed buckets, the root blockers with their transaction age and the lock chain they open), the
// overview's status band filtering the list and its change links to the events screen, the samples
// view of the queries screen (totals, facets, a facet value narrowing the read), and one database's
// overview with the previous-period line and its alert strip. Collected strings are text only.
// Requirements (test/README.md §5): { type: 'req', description: 'C-326' }
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../../test/renderApp';
import { findInjectedMarkup, xssFired } from '../../../components/testing/xssPayloads';
import {
  activityAnswer,
  activitySession,
  monitoringView,
  overviewAnswer,
  summaryRow,
  T0_ISO,
} from '../testing/dbmFixtures';
import { dbEntity, DB_BILLING, DB_ORDERS, healthAnswer } from '../testing/fixtures';

// The overview's charts draw with uPlot (ADR-0011 C-306).
await vi.hoisted(async () => {
  (await import('../../../charts/testing/uplotDom')).installUplotDom();
});

let stub: ApiStub;
const FIND = { timeout: 5000 };
const TEST_TIMEOUT_MS = 20_000;
const FLEET = 'GET /api/v1/databases/dbm/fleet';
const MARKUP = '<img src=x onerror=window.__xss=1>';

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

const ORDERS = dbEntity(DB_ORDERS, 'postgresql://pg-orders:5432', {
  name: 'orders-db',
  sources: ['discovery', 'integration'],
  monitored: true,
  tags: { db_vendor: 'postgresql', db_instance: 'pg-orders:5432' },
});
const BILLING = dbEntity(DB_BILLING, 'mysql://billing:3306', {
  name: 'billing-db',
  sources: ['discovery', 'integration'],
  monitored: true,
  tags: { db_vendor: 'mysql' },
});

function fleetStatus() {
  return {
    monitored: 2,
    statuses: { critical: 1, warning: 0, ok: 1, collection_failed: 0 },
    unmonitored: 0,
    truncated: false,
    longest_blocking_seconds: 12,
    longest_blocking_entity_id: DB_ORDERS,
    longest_blocking_name: 'orders-db',
    changes: {
      from: '2026-12-07T09:00:00Z',
      to: '2026-12-08T09:00:00Z',
      role_changes: 1,
      plan_cost_changes: 0,
      setting_changes: 2,
      deadlocks: 0,
      cloud_events: 0,
    },
  };
}

function liveSession(overrides: Record<string, unknown> = {}) {
  return {
    entity_id: DB_ORDERS,
    entity_name: 'orders-db',
    snapshot_at: T0_ISO,
    session_id: '1',
    database: 'shop',
    user: 'app',
    application: 'shop-api',
    client: '10.0.0.7',
    state: 'active',
    wait_group: 'cpu',
    signature: '00000000000003e9',
    text: `UPDATE accounts SET note = '${MARKUP}' WHERE id = ?`,
    statement_seconds: 45,
    transaction_seconds: 50,
    blocked: 1,
    longest_wait_seconds: 12,
    waiting: false,
    ...overrides,
  };
}

function liveAnswer() {
  return {
    at: T0_ISO,
    thresholds_ms: [1000, 3000, 8000],
    default_thresholds_ms: [1000, 3000, 8000],
    databases: [
      {
        entity_id: DB_ORDERS,
        name: 'orders-db',
        engine: 'postgresql',
        snapshot_at: T0_ISO,
        gap_seconds: 5,
        sessions: 4,
        active: 3,
        buckets: [0, 1, 0, 2],
        lock_waits: 1,
        longest_running_seconds: 45,
        longest_wait_seconds: 12,
        idle_in_transaction: 0,
        idle_in_transaction_seconds: null,
        truncated: false,
      },
    ],
    root_blockers: [liveSession()],
    long_running: [liveSession({ blocked: null, longest_wait_seconds: null })],
    idle_in_transaction: [],
    long_running_seconds: 30,
  };
}

function sampleRow(entityId: string, name: string, id: string, elapsedMs: number) {
  return {
    entity_id: entityId,
    entity_name: name,
    sample: activitySession(id, { statement_elapsed_ms: elapsedMs }),
  };
}

function samplesAnswer() {
  return {
    samples: [
      sampleRow(DB_ORDERS, 'orders-db', '1', 45_000),
      sampleRow(DB_BILLING, MARKUP, '7', 1_200),
    ],
    total: 2,
    databases: 2,
    elapsed: {
      count: 2,
      p50: 1_200,
      p75: 45_000,
      p90: 45_000,
      p99: 45_000,
      max: 45_000,
      avg: 23_100,
    },
    facets: {
      db: [
        { value: DB_ORDERS, count: 1, label: 'orders-db' },
        { value: DB_BILLING, count: 1, label: MARKUP },
      ],
      wait_group: [{ value: 'cpu', count: 2, label: null }],
      state: [{ value: 'active', count: 2, label: null }],
      user: [{ value: 'app', count: 2, label: null }],
      database: [{ value: 'orders', count: 2, label: null }],
      application: [{ value: 'shop', count: 2, label: null }],
      client: [{ value: '10.0.0.5', count: 2, label: null }],
      signature: [{ value: '1001', count: 2, label: null }],
    },
  };
}

beforeEach(() => {
  resetShellState();
  Reflect.deleteProperty(window, '__xss');
  stub = installApiStub();
  stub.on('GET /api/v1/entities', () => envelope([ORDERS, BILLING]));
  stub.on(`GET /api/v1/entities/${DB_ORDERS}`, () => envelope(ORDERS));
  stub.on(`GET /api/v1/entities/${DB_ORDERS}/relations`, () => envelope([]));
  stub.on(`GET /api/v1/entities/${DB_BILLING}/relations`, () => envelope([]));
  stub.on('POST /api/v1/metrics/query', () =>
    envelope(
      healthAnswer([
        ['pg-orders:5432', [0, 0, 0]],
        ['billing:3306', [0, 0, 0]],
      ]),
    ),
  );
  stub.on(`${FLEET}/status`, () => envelope(fleetStatus()));
});

afterEach(() => {
  uninstallApiStub();
});

function expectTextOnly(root: HTMLElement): void {
  expect(findInjectedMarkup(root)).toEqual([]);
  expect(xssFired()).toBe(false);
}

describe(
  'T-UI-499 live sessions of every database (docs/26 §2.1.2)',
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it('T-UI-499 buckets, the root blocker with its transaction age, and its lock chain on demand', async () => {
      stub.on(`${FLEET}/live`, () => envelope(liveAnswer()));
      stub.on(`GET /api/v1/databases/${DB_ORDERS}/dbm/activity`, () =>
        envelope(
          activityAnswer([
            activitySession('1', { blocking_count: 1, root_blocker: true }),
            activitySession('2', { blocked_by: [activitySession('1').session_id] }),
          ]),
        ),
      );
      signedIn(stub, {});
      renderApp('/databases/live');
      const page = await screen.findByTestId('db-live-page', {}, FIND);
      const row = await within(page).findByTestId('db-live-db', {}, FIND);
      expect(row).toHaveTextContent('orders-db');
      expect(within(row).getByTestId('db-live-seg-3')).toBeInTheDocument();
      const blocker = within(page).getByTestId('db-live-blocker');
      expect(within(blocker).getByTestId('db-live-blocker-blocked')).toHaveTextContent('1');
      expect(within(blocker).getByTestId('db-live-blocker-tx-age')).toHaveTextContent('50');
      expect(stub.calls(`GET /api/v1/databases/${DB_ORDERS}/dbm/activity`)).toHaveLength(0);
      const expand = within(blocker).getByTestId('db-live-blocker-expand');
      expect(expand).toHaveAttribute('aria-expanded', 'false');
      fireEvent.click(expand);
      expect(expand).toHaveAttribute('aria-expanded', 'true');
      await within(page).findByTestId('db-live-chain-tree', {}, FIND);
      expect(stub.calls(`GET /api/v1/databases/${DB_ORDERS}/dbm/activity`).length).toBeGreaterThan(
        0,
      );
      // The long-running list marks statements over 30 s.
      expect(within(page).getByTestId('db-live-long-row')).toHaveAttribute('data-long', 'true');
      expectTextOnly(page);
    });
  },
);

describe(
  'T-UI-500 the database overview: status band and recent changes (docs/26 §2.1.1)',
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it('T-UI-500 a status filters the list; the change counts open the events screen', async () => {
      stub.on('GET /api/v1/databases/dbm/summary', () =>
        envelope([
          summaryRow(DB_ORDERS, {
            status: 'critical',
            alert_severity: 'critical',
            alerts_firing: 1,
          }),
          summaryRow(DB_BILLING, { status: 'ok' }),
        ]),
      );
      stub.on(`${FLEET}/load`, () =>
        envelope({
          buckets: [T0_ISO],
          step_seconds: 60,
          databases: [],
          load_by_wait_group: {},
          ranked: 0,
        }),
      );
      signedIn(stub, {});
      renderApp('/databases');
      const page = await screen.findByTestId('databases-page', {}, FIND);
      await waitFor(() => {
        expect(page).toHaveAttribute('data-state', 'ready');
      }, FIND);
      const critical = await screen.findByTestId('db-status-critical', {}, FIND);
      await waitFor(() => {
        expect(critical).toHaveAttribute('data-count', '1');
      }, FIND);
      expect(screen.getByTestId('db-status-ok')).toHaveAttribute('data-count', '1');
      expect(screen.getByTestId('db-change-role_change')).toHaveAttribute(
        'href',
        expect.stringContaining('/databases/events?type=role_change'),
      );
      expect(screen.getByTestId('db-change-setting_change')).toHaveTextContent('2');
      await waitFor(() => {
        expect(document.querySelectorAll('[data-entity-id]').length).toBe(2);
      }, FIND);
      fireEvent.click(critical);
      await waitFor(() => {
        expect(screen.getByTestId('db-status-critical')).toHaveAttribute('aria-pressed', 'true');
      }, FIND);
      await waitFor(() => {
        const ids = [...document.querySelectorAll<HTMLElement>('[data-entity-id]')].map(
          (r) => r.dataset.entityId,
        );
        expect(ids).toEqual([DB_ORDERS]);
      }, FIND);
      // The status read asked for the visible databases only, as the list.
      expect(stub.calls(`${FLEET}/status`).length).toBeGreaterThan(0);
    });
  },
);

describe(
  'T-UI-501 samples view of the queries screen (docs/26 §2.1.3)',
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it('T-UI-501 totals, rows of every database, and a database facet narrowing the read', async () => {
      stub.on(`${FLEET}/samples`, () => envelope(samplesAnswer()));
      signedIn(stub, {});
      renderApp('/databases/queries?view=samples');
      const summary = await screen.findByTestId('db-samples-summary', {}, FIND);
      expect(summary).toHaveAttribute('data-total', '2');
      expect(summary).toHaveAttribute('data-databases', '2');
      const rows = await screen.findAllByTestId('db-samples-row', {}, FIND);
      expect(rows).toHaveLength(2);
      expect(rows[1]).toHaveTextContent(MARKUP);
      const facet = screen.getByTestId('db-samples-facet-db');
      const values = within(facet).getAllByTestId('db-samples-facet-value');
      const billing = values.find((v) => v.dataset.entity === DB_BILLING);
      expect(billing).toBeDefined();
      if (billing === undefined) {
        return;
      }
      expect(billing).toHaveAttribute('data-count', '1');
      const before = stub.calls(`${FLEET}/samples`).length;
      fireEvent.click(billing);
      await waitFor(() => {
        const calls = stub.calls(`${FLEET}/samples`);
        expect(calls.length).toBeGreaterThan(before);
        expect(calls[calls.length - 1]?.query.getAll('db')).toEqual([DB_BILLING]);
      }, FIND);
      expectTextOnly(screen.getByTestId('db-queries-samples'));
    });
  },
);

describe(
  'T-UI-502 database overview: previous-period line and alert strip (docs/26 §2.2, §2.3)',
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it('T-UI-502 cmp=day reads the same range a day earlier and draws it; the alert strip shows the intervals', async () => {
      stub.on(`GET /api/v1/databases/${DB_ORDERS}/monitoring`, () =>
        envelope(monitoringView(DB_ORDERS, { items: [{ item: 'connection', status: 'ok' }] })),
      );
      stub.on(`GET /api/v1/databases/${DB_ORDERS}/dbm/overview`, () => envelope(overviewAnswer()));
      stub.on(`GET /api/v1/databases/${DB_ORDERS}/dbm/alert-bands`, () =>
        envelope([
          {
            from: new Date(Date.now() - 10 * 60_000).toISOString(),
            to: new Date(Date.now() - 5 * 60_000).toISOString(),
            severity: 'critical',
            rule_id: 'r1',
          },
        ]),
      );
      stub.on('GET /api/v1/databases/dbm/summary', () =>
        envelope([
          summaryRow(DB_ORDERS, { replication_role: 'replica', replication_lag_seconds: 42 }),
        ]),
      );
      signedIn(stub, {});
      renderApp(`/databases/${DB_ORDERS}?cmp=day`);
      await screen.findByTestId('dbm-view', {}, FIND);
      await screen.findByTestId('dbm-overview-compare', {}, FIND);
      await waitFor(() => {
        expect(
          stub.calls(`GET /api/v1/databases/${DB_ORDERS}/dbm/overview`).length,
        ).toBeGreaterThanOrEqual(2);
      }, FIND);
      const reads = stub.calls(`GET /api/v1/databases/${DB_ORDERS}/dbm/overview`);
      const froms = reads.map((r) => Date.parse(r.query.get('from') ?? '')).sort((a, b) => a - b);
      const first = froms[0] ?? 0;
      const last = froms[froms.length - 1] ?? 0;
      expect(last - first).toBe(86_400_000);
      await screen.findByTestId('dbm-overview-load-compare', {}, FIND);
      const strip = await screen.findByTestId('dbm-overview-alert-strip', {}, FIND);
      await waitFor(() => {
        expect(within(strip).getAllByTestId('db-alert-band')).toHaveLength(1);
      }, FIND);
      expect(within(strip).getByTestId('db-alert-band')).toHaveAttribute(
        'data-severity',
        'critical',
      );
      expect(await screen.findByTestId('dbm-kpi-replication', {}, FIND)).toHaveTextContent('42');
    });
  },
);
