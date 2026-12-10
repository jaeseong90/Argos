// SPDX-License-Identifier: Apache-2.0
//
// T-UI-515 to T-UI-518: one database's P1 additions through the whole app with the HTTP boundary
// stubbed (docs/26 §2.2, §2.3, ADR-0011 C-326): the stored recommendations with first and last
// seen and the open/resolved filter, the calling applications' JDBC pools and issues, the most
// blocked minutes of the sessions history opening their snapshot, the queries list's previous
// period columns, and a query's plans side by side with its blocking history. Collected strings
// are text only.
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
import { untrusted } from '../../../api/untrusted';
import { findInjectedMarkup, xssFired } from '../../../components/testing/xssPayloads';
import {
  blockingAnswer,
  monitoringView,
  planAnswer,
  planSummary,
  queryDetail,
  queryRow,
  recommendation,
  T0,
} from '../testing/dbmFixtures';
import { dbEntity, DB_ORDERS, healthAnswer } from '../testing/fixtures';

// The sessions history draws with uPlot (ADR-0011 C-306).
await vi.hoisted(async () => {
  (await import('../../../charts/testing/uplotDom')).installUplotDom();
});

let stub: ApiStub;
const FIND = { timeout: 10_000 };
const TEST_TIMEOUT_MS = 30_000;
const DB = `GET /api/v1/databases/${DB_ORDERS}`;
const MARKUP = '<img src=x onerror=window.__xss=1>';
const iso = (ms: number) => new Date(ms).toISOString();

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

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
  stub.on('GET /api/v1/entities', () => envelope([ORDERS]));
  stub.on(`GET /api/v1/entities/${DB_ORDERS}`, () => envelope(ORDERS));
  stub.on(`GET /api/v1/entities/${DB_ORDERS}/relations`, () => envelope([]));
  stub.on('POST /api/v1/metrics/query', () =>
    envelope(healthAnswer([['pg-orders:5432', [0, 0, 0]]])),
  );
  stub.on(`${DB}/monitoring`, () =>
    envelope(monitoringView(DB_ORDERS, { items: [{ item: 'connection', status: 'ok' }] })),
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
  'T-UI-515 stored recommendations of one database (docs/26 §2.2, §2.6)',
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it('T-UI-515 open ones with first and last seen; resolved ones on request', async () => {
      stub.on(`${DB}/dbm/recommendations`, (r) =>
        envelope(
          r.query.get('state') === 'resolved'
            ? [
                recommendation('long_running', {
                  severity: 'critical',
                  first_seen: iso(T0 - 7_200_000),
                  last_seen: iso(T0 - 3_600_000),
                  state: 'resolved',
                  resolved_at: iso(T0 - 3_000_000),
                }),
              ]
            : [
                recommendation('unused_index', {
                  severity: 'info',
                  schema: untrusted(MARKUP),
                  table: untrusted('orders'),
                  index: untrusted('ix_old'),
                  first_seen: iso(T0 - 86_400_000),
                  last_seen: iso(T0),
                  state: 'open',
                }),
                recommendation('missing_index', { severity: 'warning' }),
              ],
        ),
      );
      signedIn(stub, {});
      renderApp(`/databases/${DB_ORDERS}?tab=recommendations`);
      const tab = await screen.findByTestId('dbm-recommendations-state', {}, FIND);
      await waitFor(() => {
        expect(screen.getAllByTestId('dbm-recommendation')).toHaveLength(2);
      }, FIND);
      // The tab's reads carry the state; the tab bar's count reads the same path without one.
      const tabReads = () =>
        stub.calls(`${DB}/dbm/recommendations`).filter((c) => c.query.get('state') !== null);
      expect(tabReads().at(-1)?.query.get('state')).toBe('open');
      const sightings = screen.getAllByTestId('dbm-rec-sighting');
      // Sorted by severity: the warning one (found in this evaluation only) first.
      expect(sightings.map((s) => s.dataset.state)).toEqual(['new', 'open']);
      expect(sightings[1]).toHaveTextContent('First seen');
      fireEvent.click(within(tab).getByRole('radio', { name: 'Resolved' }));
      await waitFor(() => {
        expect(tabReads().at(-1)?.query.get('state')).toBe('resolved');
      }, FIND);
      await waitFor(() => {
        const rows = screen.getAllByTestId('dbm-recommendation');
        expect(rows).toHaveLength(1);
        expect(rows[0]).toHaveAttribute('data-state', 'resolved');
      }, FIND);
      expect(screen.getByTestId('dbm-rec-resolved')).toHaveTextContent('Resolved');
      // The whole screen (the shell's own search form and skip link are not data).
      const main = document.getElementById('argos-main');
      expect(main).not.toBeNull();
      if (main !== null) expectTextOnly(main);
    });
  },
);

describe(
  "T-UI-516 the calling applications' JDBC pools (docs/26 §2.2)",
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it("T-UI-516 each pool with use, waits and the application's JDBC issue count", async () => {
      stub.on(`${DB}/dbm/services`, () =>
        envelope([
          {
            app_id: 7,
            app_name: 'shop',
            calls: 1000,
            calls_per_second: 1,
            queries: 3,
            avg_latency_ms: 5,
            error_rate: 0,
            requests_per_second: 2,
            relation_only: false,
            last_deploy: null,
          },
        ]),
      );
      stub.on(`${DB}/dbm/services/jdbc`, () =>
        envelope([
          {
            app_id: 7,
            app_name: 'shop',
            pools: [
              {
                pool: MARKUP,
                instances: 2,
                active_avg: 4.5,
                active_max: 10,
                idle_avg: 2,
                max: 10,
                usage_max: 1,
                waiting_max: 3,
                wait_count: 12,
                wait_seconds: 4.5,
              },
            ],
            issues: {
              from: iso(T0 - 7 * 86_400_000),
              to: iso(T0),
              total: 5,
              by_kind: { leak: 2, timeout: 3 },
            },
          },
        ]),
      );
      signedIn(stub, {});
      renderApp(`/databases/${DB_ORDERS}?tab=callers`);
      const block = await screen.findByTestId('dbm-callers-jdbc', {}, FIND);
      const row = await within(block).findByTestId('dbm-callers-jdbc-row', {}, FIND);
      expect(row).toHaveAttribute('data-app', '7');
      expect(within(row).getByTestId('dbm-jdbc-usage')).toHaveTextContent('100%');
      expect(within(row).getByTestId('dbm-jdbc-active')).toHaveTextContent('4.5 / 10 / 10');
      expect(within(row).getByTestId('dbm-jdbc-waits')).toHaveTextContent('12');
      expect(within(row).getByTestId('dbm-jdbc-issues')).toHaveTextContent('5');
      expectTextOnly(block);
    });
  },
);

describe(
  'T-UI-517 the most blocked minutes of the sessions history (docs/26 §2.2)',
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it('T-UI-517 the minutes with the most blocked sessions first; one opens its most blocked snapshot', async () => {
      stub.on(`${DB}/dbm/blocking`, () => envelope(blockingAnswer()));
      stub.on(`${DB}/dbm/activity/most-blocked`, () =>
        envelope({
          snapshot: {
            ts: iso(T0 - 4 * 60_000),
            sessions: 12,
            active: 6,
            blocked: 3,
            idle_in_transaction: 0,
            truncated: false,
          },
          retention_exceeded: false,
        }),
      );
      signedIn(stub, {});
      const app = renderApp(`/databases/${DB_ORDERS}?tab=sessions&view=history`);
      const block = await screen.findByTestId('dbm-blocked-minutes', {}, FIND);
      const minutes = await within(block).findAllByTestId('dbm-blocked-minute', {}, FIND);
      const buckets = blockingAnswer().buckets.map((b) => Date.parse(b));
      // blocked_sessions [0, 0, 2, 3]: the fourth bucket first, then the third.
      expect(minutes.map((m) => Number(m.dataset.ts))).toEqual([buckets[3], buckets[2]]);
      fireEvent.click(minutes[0] as HTMLElement);
      const snapshot = await within(block).findByTestId('dbm-blocked-minute-snapshot', {}, FIND);
      expect(snapshot).toHaveAttribute('data-ts', String(T0 - 4 * 60_000));
      const call = stub.calls(`${DB}/dbm/activity/most-blocked`).at(-1);
      expect(Date.parse(call?.query.get('from') ?? '')).toBe(buckets[3]);
      fireEvent.click(within(block).getByTestId('dbm-blocked-minute-open'));
      await waitFor(() => {
        const url = new URL(app.url(), 'http://x');
        expect(url.searchParams.get('view')).not.toBe('history');
        expect(url.searchParams.get('at')).not.toBeNull();
      }, FIND);
    });
  },
);

describe(
  "T-UI-518 the queries list's previous period and a query's plans and blocking (docs/26 §2.2, §2.3)",
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it('T-UI-518 the share change in points and the latency change against the period before', async () => {
      stub.on(`${DB}/dbm/queries`, () =>
        envelope([
          queryRow('00000000000003e9', 'SELECT 1', { total_time_ms: 3_000, calls: 30 }),
          queryRow('00000000000003ea', 'SELECT 2', { total_time_ms: 1_000, calls: 10 }),
        ]),
      );
      stub.on(`${DB}/dbm/queries/previous`, () =>
        envelope({
          from: iso(T0 - 7_200_000),
          to: iso(T0 - 3_600_000),
          total_time_ms: 1_000,
          calls: 20,
          queries: [
            { signature: '00000000000003e9', calls: 10, total_time_ms: 500, avg_ms: 50, rows: 10 },
          ],
        }),
      );
      signedIn(stub, {});
      renderApp(`/databases/${DB_ORDERS}?tab=queries`);
      const share = await screen.findByTestId('dbm-query-prev-share', {}, FIND);
      // 3000/4000 = 75% now against 500/1000 = 50% before.
      expect(share).toHaveAttribute('data-delta', '25.000');
      expect(share).toHaveTextContent('+25');
      expect(screen.getByTestId('dbm-query-prev-new')).toHaveTextContent('New');
      const call = stub.calls(`${DB}/dbm/queries/previous`).at(-1);
      expect(call?.query.getAll('signature').join(',')).toContain('00000000000003e9');
    });

    it('T-UI-518 two plans side by side and the sessions on the other side of its locks', async () => {
      const sig = '00000000000003e9';
      stub.on(`${DB}/dbm/queries/${sig}`, () =>
        envelope(
          queryDetail(sig, 'SELECT * FROM orders WHERE id = ?', {
            plans: [
              planSummary('501', { last_seen: iso(T0 - 60_000) }),
              planSummary('500', { last_seen: iso(T0 - 3_600_000), total_cost: 400 }),
            ],
          }),
        ),
      );
      stub.on(`${DB}/dbm/plans/501`, () => envelope(planAnswer('501', sig)));
      stub.on(`${DB}/dbm/plans/500`, () =>
        envelope(
          planAnswer('500', sig, {
            plan: untrusted(
              JSON.stringify([
                {
                  Plan: {
                    'Node Type': 'Seq Scan',
                    'Relation Name': 'orders',
                    'Total Cost': 400,
                    'Plan Rows': 1,
                  },
                },
              ]),
            ),
            total_cost: 400,
          }),
        ),
      );
      stub.on(`${DB}/dbm/queries/${sig}/samples`, () => envelope([]));
      stub.on(`${DB}/dbm/queries/${sig}/blocking`, () =>
        envelope({
          blocked: {
            samples: 4,
            minutes: 2,
            max_ms: 12_000,
            max_blocked: 0,
            last_seen: iso(T0 - 60_000),
          },
          blocking: { samples: 0, minutes: 0, max_ms: null, max_blocked: 0, last_seen: null },
          counterparts: [
            {
              role: 'blocker',
              signature: '00000000000007d2',
              text: `UPDATE orders SET note = '${MARKUP}'`,
              samples: 4,
              last_seen: iso(T0 - 60_000),
            },
          ],
          episodes: [
            {
              ts: iso(T0 - 60_000),
              role: 'blocked',
              session_id: '42',
              other_sessions: ['77'],
              other_signatures: ['00000000000007d2'],
              blocking_count: 0,
              wait_event: 'Lock:transactionid',
              wait_ms: 12_000,
            },
          ],
          retention_exceeded: false,
        }),
      );
      signedIn(stub, {});
      renderApp(`/databases/${DB_ORDERS}/queries/${sig}`);
      const compare = await screen.findByTestId('dbm-query-plan-compare', {}, FIND);
      const diff = await within(compare).findByTestId('dbm-query-plan-diff', {}, FIND);
      await waitFor(() => {
        expect(within(diff).getAllByTestId('dbm-query-plan-diff-row').length).toBeGreaterThan(0);
      }, FIND);
      // Seq Scan (500, older) became Index Scan (501, newer) on the same table: one changed row.
      expect(within(diff).getAllByTestId('dbm-query-plan-diff-row')[0]).toHaveAttribute(
        'data-status',
        'changed',
      );
      const blocking = await screen.findByTestId('dbm-query-blocking', {}, FIND);
      const counterpart = await within(blocking).findByTestId('dbm-query-counterpart', {}, FIND);
      expect(counterpart).toHaveAttribute('data-role', 'blocker');
      expect(within(blocking).getByTestId('dbm-query-episode')).toHaveAttribute(
        'data-role',
        'blocked',
      );
      expectTextOnly(blocking);
    });
  },
);
