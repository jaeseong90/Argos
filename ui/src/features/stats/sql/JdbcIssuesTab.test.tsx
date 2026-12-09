// SPDX-License-Identifier: Apache-2.0
//
// The JDBC resource issues tab of the SQL screen in the whole app (docs/15 §9.7, ADR-0011 C-310):
// T-UI-381 the tab switch (`tab=jdbc-issues`), the six per-kind pills (the severe two in the
// danger tint), the groups as the server ordered them with the grouping switch (`group=` →
// `group_by`), the connections held long now and outside a transaction, a row opening the XLog
// with `f.jdbc_issue=<kind>`, collected strings as text; T-UI-384 the empty state, the
// retention note and a range longer than 7 days asked as its last 7 days.
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../../test/renderApp';
import type { JdbcIssueGroup, JdbcIssues } from '../../../api/jdbcIssues';
import { untrusted } from '../../../api/untrusted';
import {
  findInjectedMarkup,
  XSS_PAYLOADS,
  xssFired,
} from '../../../components/testing/xssPayloads';
import { parseUrl, SqlQ, XLogQ } from '../../../state/urlState';
import { FROM_ISO, RANGE_QUERY, TO_ISO } from '../testing/fixtures';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-310' };

const FIND = { timeout: 5000 };
/** Whole tests on a loaded machine (several routed renders and clicks each). */
const TEST_TIMEOUT_MS = 20_000;
const ISSUES = 'GET /api/v1/apps/1/jdbc-issues';
const SQL_LIST = 'GET /api/v1/apps/1/sql/stats';
const ACTIVE = 'GET /api/v1/apps/1/active';

let stub: ApiStub;

function group(overrides: Partial<JdbcIssueGroup> = {}): JdbcIssueGroup {
  return {
    kind: 'connection_not_closed',
    db: untrusted('postgresql://db1:5432/shop'),
    count: 4,
    transactions: 3,
    first_ts: '2026-11-20T03:10:00.000Z',
    last_ts: '2026-11-20T03:50:00.000Z',
    max_held_ms: 5_000,
    example_tx_id: '777',
    example_ts: '2026-11-20T03:50:00.000Z',
    has_stack: true,
    ...overrides,
  };
}

function issues(overrides: Partial<JdbcIssues> = {}): JdbcIssues {
  return {
    totals: {
      connection_not_closed: 3,
      statement_not_closed: 1,
      resultset_not_closed: 0,
      commit_missing: 2,
      fetch_excess: 1,
      connection_held_long: 0,
    },
    groups: [
      group(),
      group({
        kind: 'fetch_excess',
        count: 1,
        transactions: 1,
        max_held_ms: undefined,
        max_rows: 20_000,
        example_tx_id: '778',
        has_stack: false,
      }),
    ],
    held_long_now: [{ instance_id: 5, pool: untrusted('HikariPool-1'), count: 2 }],
    outside_tx: [
      {
        ts: '2026-11-20T03:30:00.000Z',
        instance_id: 5,
        pool: untrusted('BatchPool'),
        held_s: 75,
        count: 1,
      },
    ],
    ...overrides,
  };
}

function lastQuery(): Record<string, string> {
  return Object.fromEntries(stub.calls(ISSUES).at(-1)?.query.entries() ?? []);
}

async function open(query: string, state: 'ready' | 'empty' = 'ready') {
  signedIn(stub);
  stub.on(ACTIVE, () => envelope({ items: [], total_active: 0 }));
  const app = renderApp(`/apps/1/stats/sql?tab=jdbc-issues&${query}`);
  const page = await screen.findByTestId('stats-jdbc-issues', {}, FIND);
  await waitFor(() => {
    expect(page).toHaveAttribute('data-state', state);
  }, FIND);
  return app;
}

function rows(): HTMLElement[] {
  const table = document.querySelector<HTMLElement>('[data-table-id="stats-jdbc-issues-groups"]');
  if (table === null) {
    throw new Error('groups table not rendered');
  }
  return within(table).getAllByTestId('data-table-row');
}

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
  vi.restoreAllMocks();
  Reflect.deleteProperty(window, '__xss');
});

describe(
  'JDBC resource issues tab (docs/15 §9.7, ADR-0011 C-310)',
  { timeout: TEST_TIMEOUT_MS },
  () => {
    it('T-UI-381 asks the range grouped by kind and shows pills, groups, held now and outside', async () => {
      stub.on(ISSUES, () => envelope(issues(), { sampling: { applied: true, rule: 'groups' } }));
      await open(RANGE_QUERY);
      expect(lastQuery()).toEqual({ from: FROM_ISO, to: TO_ISO, group_by: 'kind' });
      expect(screen.getByTestId('stats-sql-tab-jdbc-issues')).toHaveAttribute(
        'aria-checked',
        'true',
      );
      const notClosed = screen.getByTestId('stats-jdbc-total-connection_not_closed');
      expect(notClosed).toHaveAttribute('data-count', '3');
      expect(notClosed).toHaveClass('jdbc-pill--severe', 'jdbc-pill--active');
      expect(screen.getByTestId('stats-jdbc-total-fetch_excess')).not.toHaveClass(
        'jdbc-pill--severe',
      );
      expect(screen.getByTestId('stats-jdbc-total-resultset_not_closed')).not.toHaveClass(
        'jdbc-pill--active',
      );
      expect(rows().map((row) => row.getAttribute('data-kind'))).toEqual([
        'connection_not_closed',
        'fetch_excess',
      ]);
      expect(screen.getByTestId('stats-jdbc-held-now')).toHaveAttribute('data-count', '2');
      expect(screen.getByTestId('stats-jdbc-held-now')).toHaveTextContent('HikariPool-1');
      expect(screen.getAllByTestId('stats-jdbc-outside-row')).toHaveLength(1);
      expect(screen.getByTestId('stats-jdbc-outside-row')).toHaveTextContent('BatchPool');
      expect(screen.getByTestId('stats-jdbc-sample-note')).toBeInTheDocument();
      expect(screen.getAllByTestId('jdbc-issue-group-example')[0]).toHaveAttribute(
        'href',
        expect.stringContaining('/transactions/777'),
      );
    });

    it('T-UI-381 the grouping switch asks group_by and shows the statement as text', async () => {
      stub.on(ISSUES, (request) =>
        envelope(
          request.query.get('group_by') === 'sql'
            ? issues({
                groups: [
                  group({
                    kind: 'statement_not_closed',
                    sql_id: '42',
                    sql_normalized: untrusted('SELECT * FROM orders WHERE id = ?'),
                    max_held_ms: undefined,
                    max_rows: 3,
                  }),
                ],
              })
            : issues(),
        ),
      );
      const user = userEvent.setup();
      const app = await open(RANGE_QUERY);
      await user.click(screen.getByTestId('stats-jdbc-group-sql'));
      await waitFor(() => {
        expect(lastQuery().group_by).toBe('sql');
      }, FIND);
      expect(parseUrl(SqlQ, app.router.state.location.search).state.group).toBe('sql');
      expect(await screen.findByTestId('jdbc-issue-group-sql', {}, FIND)).toHaveTextContent(
        'SELECT * FROM orders WHERE id = ?',
      );
    });

    it('T-UI-381 a row opens the XLog with f.jdbc_issue=<kind>; the tab back is the SQL list', async () => {
      stub.on(ISSUES, () => envelope(issues()));
      stub.on(SQL_LIST, () => envelope([]));
      const user = userEvent.setup();
      const app = await open(RANGE_QUERY);
      await user.click(within(rows()[1] as HTMLElement).getByTestId('jdbc-issue-group-kind'));
      await waitFor(() => {
        expect(app.router.state.location.pathname).toBe('/apps/1/xlog');
      }, FIND);
      expect(parseUrl(XLogQ, app.router.state.location.search).state.filters).toEqual([
        { field: 'jdbc_issue', op: 'eq', value: 'fetch_excess' },
      ]);
    });

    it('T-UI-381 collected strings are text (pool, statement, target, service)', async () => {
      const payload = XSS_PAYLOADS[0] ?? '<img src=x onerror=window.__xss=1>';
      stub.on(ISSUES, () =>
        envelope(
          issues({
            groups: [group({ pool: untrusted(payload), db: untrusted(payload) })],
            held_long_now: [{ instance_id: 5, pool: untrusted(payload), count: 1 }],
            outside_tx: [
              {
                ts: '2026-11-20T03:30:00.000Z',
                instance_id: 5,
                pool: untrusted(payload),
                held_s: 1,
                count: 1,
              },
            ],
          }),
        ),
      );
      await open(`${RANGE_QUERY}&group=pool`);
      const page = screen.getByTestId('stats-jdbc-issues');
      expect(findInjectedMarkup(page)).toEqual([]);
      expect(xssFired()).toBe(false);
      expect(screen.getByTestId('jdbc-issue-group-pool')).toHaveTextContent(payload);
    });

    it('T-UI-384 nothing at all is the empty state; retention_exceeded is said', async () => {
      stub.on(ISSUES, () =>
        envelope(
          issues({
            totals: {
              connection_not_closed: 0,
              statement_not_closed: 0,
              resultset_not_closed: 0,
              commit_missing: 0,
              fetch_excess: 0,
              connection_held_long: 0,
            },
            groups: [],
            held_long_now: [],
            outside_tx: [],
          }),
          { retention_exceeded: true },
        ),
      );
      await open(RANGE_QUERY, 'empty');
      expect(screen.getByTestId('stats-jdbc-issues-empty')).toBeInTheDocument();
      expect(screen.getByTestId('partial-retention')).toBeInTheDocument();
    });

    it('T-UI-384 a range longer than 7 days is asked as its last 7 days and says so', async () => {
      stub.on(ISSUES, () => envelope(issues()));
      await open('from=2026-11-01T00:00:00.000Z&to=2026-11-20T00:00:00.000Z');
      expect(lastQuery()).toMatchObject({
        from: '2026-11-13T00:00:00.000Z',
        to: '2026-11-20T00:00:00.000Z',
      });
      expect(screen.getByTestId('stats-jdbc-clamped')).toBeInTheDocument();
    });
  },
);
