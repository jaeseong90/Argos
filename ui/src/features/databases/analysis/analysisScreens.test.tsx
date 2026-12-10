// SPDX-License-Identifier: Apache-2.0
//
// T-UI-510 to T-UI-514: the database area's P1 screens through the whole app with the HTTP
// boundary stubbed (docs/26 §2.1.4 to §2.1.6, ADR-0011 C-326): changes and events (the density
// band narrowing the list, a type from the URL reaching the read, every line opening its place),
// recommendations (stored state filter, first and last seen, incident mark), and analysis (the day
// by hour with its peak and an hour's detail, the period comparison with the change in words, the
// plan changes). Collected strings are text only.
// Requirements (test/README.md §5): { type: 'req', description: 'C-326' }
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../../test/renderApp';
import { findInjectedMarkup, xssFired } from '../../../components/testing/xssPayloads';
import { dbEntity, DB_BILLING, DB_ORDERS, healthAnswer } from '../testing/fixtures';

let stub: ApiStub;
const FIND = { timeout: 10_000 };
const TEST_TIMEOUT_MS = 30_000;
const FLEET = 'GET /api/v1/databases/dbm/fleet';
const MARKUP = '<img src=x onerror=window.__xss=1>';
const T0 = Date.parse('2026-12-10T03:00:00.000Z');
const iso = (ms: number) => new Date(ms).toISOString();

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

function event(overrides: Record<string, unknown>) {
  return {
    id: 'e1',
    ts: iso(T0),
    type: 'role_change',
    severity: 'warning',
    entity_id: DB_ORDERS,
    entity_name: 'orders-db',
    engine: 'postgresql',
    from_state: 'primary',
    to_state: 'replica',
    signature: null,
    plan_signature: null,
    previous_plan_signature: null,
    cost_ratio: null,
    setting: null,
    old_value: null,
    new_value: null,
    category: null,
    text: null,
    deadlock_id: null,
    app_id: null,
    app_name: null,
    version: null,
    rule_id: null,
    rule_name: null,
    ...overrides,
  };
}

function eventsAnswer() {
  return {
    items: [
      event({ id: 'e3', ts: iso(T0 + 120_000), type: 'deadlock', severity: 'critical' }),
      event({
        id: 'e2',
        ts: iso(T0 + 60_000),
        type: 'setting_change',
        severity: 'info',
        entity_id: DB_BILLING,
        entity_name: MARKUP,
        engine: 'mysql',
        setting: 'max_connections',
        old_value: '100',
        new_value: MARKUP,
      }),
      event({
        id: 'e1',
        type: 'plan_cost_change',
        severity: 'warning',
        signature: '00000000000003e9',
        cost_ratio: 4,
      }),
    ],
    step_s: 60,
    density: [
      { ts: iso(T0), total: 1, critical: 0, warning: 1, info: 0 },
      { ts: iso(T0 + 60_000), total: 1, critical: 0, warning: 0, info: 1 },
      { ts: iso(T0 + 120_000), total: 1, critical: 1, warning: 0, info: 0 },
    ],
    total: 3,
    databases: 2,
    scope_truncated: false,
  };
}

function recommendation(overrides: Record<string, unknown>) {
  return {
    entity_id: DB_ORDERS,
    entity_name: 'orders-db',
    engine: 'postgresql',
    kind: 'long_running',
    severity: 'critical',
    state: 'open',
    database: 'shop',
    schema: 'public',
    table: null,
    index: null,
    signature: null,
    text: null,
    detail: { max_seconds: 45 },
    first_seen: iso(T0 - 3_600_000),
    last_seen: iso(T0),
    resolved_at: null,
    incident_related: false,
    ...overrides,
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
});

afterEach(() => {
  uninstallApiStub();
});

function expectTextOnly(root: HTMLElement): void {
  expect(findInjectedMarkup(root)).toEqual([]);
  expect(xssFired()).toBe(false);
}

describe(
  'T-UI-510 changes and events of the databases (docs/26 §2.1.4)',
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it('T-UI-510 the type in the URL reaches the read; a density bucket narrows the list; each line opens its place', async () => {
      stub.on(`${FLEET}/events`, () => envelope(eventsAnswer()));
      signedIn(stub, {});
      renderApp('/databases/events?type=all');
      const page = await screen.findByTestId('db-events-page', {}, FIND);
      await waitFor(() => {
        expect(within(page).getAllByTestId('db-event-row')).toHaveLength(3);
      }, FIND);
      const rows = within(page).getAllByTestId('db-event-row');
      expect(rows.map((r) => r.dataset.type)).toEqual([
        'deadlock',
        'setting_change',
        'plan_cost_change',
      ]);
      // Severity is written, not only coloured.
      expect(within(rows[0] as HTMLElement).getByTestId('db-event-severity')).toHaveTextContent(
        'Critical',
      );
      expect(within(page).getByTestId('db-events-summary')).toHaveTextContent('3');
      // The plan cost change opens its query, the deadlock the sessions history.
      const links = within(page).getAllByTestId('db-event-link');
      expect(
        links.some((a) =>
          (a.getAttribute('href') ?? '').includes(
            `/databases/${DB_ORDERS}/queries/00000000000003e9`,
          ),
        ),
      ).toBe(true);
      expect(links.some((a) => (a.getAttribute('href') ?? '').includes('focus=deadlocks'))).toBe(
        true,
      );
      // The density band: three buckets, the last critical; picking one narrows the list.
      const buckets = within(page).getAllByTestId('db-events-bucket');
      expect(buckets).toHaveLength(3);
      expect(buckets[2]?.getAttribute('aria-label')).toContain('1 critical');
      fireEvent.click(buckets[1] as HTMLElement);
      await waitFor(() => {
        expect(
          within(page)
            .getAllByTestId('db-event-row')
            .map((r) => r.dataset.type),
        ).toEqual(['setting_change']);
      }, FIND);
      fireEvent.click(within(page).getByTestId('db-events-bucket-clear'));
      await waitFor(() => {
        expect(within(page).getAllByTestId('db-event-row')).toHaveLength(3);
      }, FIND);
      expectTextOnly(page);
    });

    it('T-UI-510 a type link from the overview filters the read on the server', async () => {
      stub.on(`${FLEET}/events`, (r) =>
        envelope({
          ...eventsAnswer(),
          items: eventsAnswer().items.filter(
            (e) => r.query.get('type') === null || e.type === r.query.get('type'),
          ),
        }),
      );
      signedIn(stub, {});
      renderApp('/databases/events?type=deadlock');
      const page = await screen.findByTestId('db-events-page', {}, FIND);
      await waitFor(() => {
        expect(within(page).getAllByTestId('db-event-row')).toHaveLength(1);
      }, FIND);
      const calls = stub.calls(`${FLEET}/events`);
      expect(calls.at(-1)?.query.get('type')).toBe('deadlock');
    });
  },
);

describe(
  'T-UI-511 recommendations of the databases (docs/26 §2.1.6)',
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it('T-UI-511 stored rows with first and last seen; the state filter reaches the read', async () => {
      stub.on(`${FLEET}/recommendations`, (r) =>
        envelope({
          items:
            r.query.get('state') === 'resolved'
              ? [recommendation({ state: 'resolved', resolved_at: iso(T0), severity: 'warning' })]
              : [
                  recommendation({ incident_related: true, schema: MARKUP }),
                  recommendation({
                    entity_id: DB_BILLING,
                    entity_name: 'billing-db',
                    engine: 'mysql',
                    kind: 'unused_index',
                    severity: 'info',
                    table: 'orders',
                    index: 'ix_old',
                  }),
                ],
          open_by_kind: { long_running: 1, unused_index: 1 },
          evaluated: 2,
          unevaluated: 0,
          databases: 2,
          scope_truncated: false,
        }),
      );
      signedIn(stub, {});
      renderApp('/databases/recommendations');
      const page = await screen.findByTestId('db-recs-page', {}, FIND);
      await waitFor(() => {
        expect(within(page).getAllByTestId('db-rec-row')).toHaveLength(2);
      }, FIND);
      expect(stub.calls(`${FLEET}/recommendations`).at(-1)?.query.get('state')).toBe('open');
      const first = within(page).getAllByTestId('db-rec-row')[0] as HTMLElement;
      expect(within(first).getByTestId('db-rec-incident')).toBeInTheDocument();
      expect(within(first).getByTestId('db-rec-first-seen').textContent).not.toBe('');
      expect(within(page).getByTestId('db-recs-coverage')).toHaveTextContent('2 of 2');
      expectTextOnly(page);
      const state = within(page).getByTestId('db-recs-state');
      fireEvent.mouseDown(within(state).getByRole('combobox'));
      fireEvent.click(await screen.findByTestId('db-recs-state-resolved', {}, FIND));
      await waitFor(() => {
        expect(stub.calls(`${FLEET}/recommendations`).at(-1)?.query.get('state')).toBe('resolved');
      }, FIND);
      await waitFor(() => {
        const rows = within(page).getAllByTestId('db-rec-row');
        expect(rows).toHaveLength(1);
        expect(within(rows[0] as HTMLElement).getByTestId('db-rec-state')).toHaveTextContent(
          'Resolved',
        );
      }, FIND);
    });
  },
);

function dayAnswer() {
  const hours = [T0 - 2 * 3_600_000, T0 - 3_600_000, T0];
  return {
    hours: hours.map(iso),
    databases: [{ entity_id: DB_ORDERS, name: 'orders-db', engine: 'postgresql' }],
    series: [
      {
        entity_id: DB_ORDERS,
        load: { cpu: [0.5, 1.5, null], lock: [0, 1, null] },
        blocked: [0, 2, null],
        db_time_ms: [1000, 5000, null],
        calls: [10, 50, null],
      },
    ],
    peak: { entity_id: DB_ORDERS, ts: iso(T0 - 3_600_000), load: 2.5 },
    activity_retention_exceeded: false,
    scope_truncated: false,
  };
}

describe('T-UI-512 the day by hour (docs/26 §2.1.5)', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-512 one bar per hour with the peak marked; an hour opens its top queries and most blocked snapshot', async () => {
    stub.on(`${FLEET}/analysis/day`, () => envelope(dayAnswer()));
    stub.on(`${FLEET}/queries`, () =>
      envelope({ rows: [], groups: [], signatures: 0, databases: 1, calls: 0, total_time_ms: 0 }),
    );
    stub.on(`GET /api/v1/databases/${DB_ORDERS}/dbm/activity/most-blocked`, () =>
      envelope({
        snapshot: {
          ts: iso(T0 - 3_000_000),
          sessions: 9,
          active: 5,
          blocked: 3,
          idle_in_transaction: 0,
          truncated: false,
        },
        retention_exceeded: false,
      }),
    );
    signedIn(stub, {});
    renderApp('/databases/analysis?view=day');
    const page = await screen.findByTestId('db-analysis-page', {}, FIND);
    const row = await within(page).findByTestId('db-day-row', {}, FIND);
    const hours = within(row).getAllByTestId('db-day-hour');
    expect(hours).toHaveLength(3);
    expect(hours.map((h) => h.dataset.total)).toEqual(['0.5', '2.5', '']);
    expect(hours[1]).toHaveAttribute('data-peak', 'true');
    expect(within(page).getByTestId('db-day-peak')).toHaveTextContent('2.5');
    fireEvent.click(hours[1] as HTMLElement);
    const snapshot = await within(page).findByTestId('db-hour-blocked-snapshot', {}, FIND);
    expect(snapshot).toHaveAttribute('data-ts', String(T0 - 3_000_000));
    const call = stub.calls(`GET /api/v1/databases/${DB_ORDERS}/dbm/activity/most-blocked`).at(-1);
    expect(call?.query.get('from')).toBe(iso(T0 - 3_600_000));
    expect(call?.query.get('to')).toBe(iso(T0));
    const open = within(page).getByTestId('db-hour-blocked-open');
    expect(open.getAttribute('href')).toContain(`/databases/${DB_ORDERS}`);
    expect(open.getAttribute('href')).toContain('tab=sessions');
  });
});

describe('T-UI-513 the period comparison (docs/26 §2.1.5)', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-513 the earlier period is a week back by default; changes are written in words', async () => {
    stub.on(`${FLEET}/analysis/compare`, (r) =>
      envelope({
        base_from: r.query.get('base_from'),
        base_to: r.query.get('base_to'),
        databases: [{ entity_id: DB_ORDERS, name: 'orders-db', engine: 'postgresql' }],
        load: [
          {
            entity_id: DB_ORDERS,
            current: { cpu: 2 },
            base: { cpu: 1 },
            current_db_time_ms: 2000,
            base_db_time_ms: 1000,
            current_calls: 20,
            base_calls: 10,
          },
        ],
        queries: [
          {
            entity_id: DB_ORDERS,
            signature: '00000000000003e9',
            text: `SELECT '${MARKUP}'`,
            current: { rank: 1, calls: 20, total_time_ms: 2000, avg_ms: 100, rows: 20 },
            base: { rank: 3, calls: 10, total_time_ms: 500, avg_ms: 50, rows: 10 },
            change: 'up',
            rank_delta: 2,
            total_time_ratio: 4,
            avg_ratio: 2,
            calls_ratio: 2,
          },
          {
            entity_id: DB_ORDERS,
            signature: '00000000000003ea',
            text: 'SELECT 1',
            current: { rank: 2, calls: 5, total_time_ms: 100, avg_ms: 20, rows: 5 },
            base: null,
            change: 'new',
            rank_delta: null,
            total_time_ratio: null,
            avg_ratio: null,
            calls_ratio: null,
          },
        ],
        apps: [],
        activity_retention_exceeded: false,
        scope_truncated: false,
      }),
    );
    signedIn(stub, {});
    renderApp('/databases/analysis?view=compare');
    const page = await screen.findByTestId('db-analysis-page', {}, FIND);
    const rows = await within(page).findAllByTestId('db-compare-query-row', {}, FIND);
    expect(rows.map((r) => r.dataset.change)).toEqual(['up', 'new']);
    const call = stub.calls(`${FLEET}/analysis/compare`).at(-1);
    const from = Date.parse(call?.query.get('from') ?? '');
    const to = Date.parse(call?.query.get('to') ?? '');
    const baseFrom = Date.parse(call?.query.get('base_from') ?? '');
    const baseTo = Date.parse(call?.query.get('base_to') ?? '');
    expect(from - baseFrom).toBe(7 * 24 * 3_600_000);
    expect(to - from).toBe(baseTo - baseFrom);
    const ratio = within(rows[0] as HTMLElement).getByTestId('db-compare-total-ratio');
    expect(ratio).toHaveTextContent('+300%');
    expect(ratio).toHaveTextContent('worse');
    expect(within(rows[1] as HTMLElement).getByTestId('db-compare-change')).toHaveTextContent(
      'New',
    );
    expectTextOnly(page);
  });
});

function planBody(plan: string, cost: number) {
  return {
    plan_signature: plan,
    signature: '00000000000003e9',
    format: 'postgresql_json',
    plan: JSON.stringify([
      {
        Plan: {
          'Node Type': 'Seq Scan',
          'Relation Name': 'orders',
          'Total Cost': cost,
          'Plan Rows': 100,
        },
      },
    ]),
    nodes: [],
    first_seen: iso(T0 - 3_600_000),
    last_seen: iso(T0),
    total_cost: cost,
    estimated_rows: 100,
  };
}

describe('T-UI-514 the plan changes (docs/26 §2.1.5)', { timeout: TEST_TIMEOUT_MS }, () => {
  it('T-UI-514 each changed query with its before and after, opening the plans side by side', async () => {
    const side = (avg: number, cost: number) => ({
      calls: 10,
      avg_ms: avg,
      rows: 10,
      cost,
      estimated_rows: 100,
    });
    stub.on(`${FLEET}/analysis/plan-changes`, () =>
      envelope({
        items: [
          {
            entity_id: DB_ORDERS,
            entity_name: 'orders-db',
            engine: 'postgresql',
            signature: '00000000000003e9',
            text: `SELECT '${MARKUP}'`,
            changed_at: iso(T0),
            plan_signature: '00000000000000b2',
            previous_plan_signature: '00000000000000b1',
            before: side(10, 100),
            after: side(30, 400),
            avg_ratio: 3,
            cost_ratio: 4,
          },
        ],
        databases: 1,
        scope_truncated: false,
      }),
    );
    stub.on(`GET /api/v1/databases/${DB_ORDERS}/dbm/plans/00000000000000b1`, () =>
      envelope(planBody('00000000000000b1', 100)),
    );
    stub.on(`GET /api/v1/databases/${DB_ORDERS}/dbm/plans/00000000000000b2`, () =>
      envelope(planBody('00000000000000b2', 400)),
    );
    signedIn(stub, {});
    renderApp('/databases/analysis?view=plans');
    const page = await screen.findByTestId('db-analysis-page', {}, FIND);
    const row = await within(page).findByTestId('db-plan-row', {}, FIND);
    expect(within(row).getByTestId('db-plan-cost-ratio')).toHaveTextContent('+300%');
    expect(within(row).getByTestId('db-plan-avg-ratio')).toHaveTextContent('+200%');
    const toggle = within(row).getByTestId('db-plan-compare-toggle');
    expect(toggle).toHaveAttribute('aria-expanded', 'false');
    fireEvent.click(toggle);
    await waitFor(() => {
      expect(
        stub.calls(`GET /api/v1/databases/${DB_ORDERS}/dbm/plans/00000000000000b1`).length,
      ).toBeGreaterThan(0);
    }, FIND);
    expect(
      stub.calls(`GET /api/v1/databases/${DB_ORDERS}/dbm/plans/00000000000000b2`).length,
    ).toBeGreaterThan(0);
    expect(within(page).getByTestId('db-plan-compare-toggle')).toHaveAttribute(
      'aria-expanded',
      'true',
    );
    expectTextOnly(page);
  });
});
