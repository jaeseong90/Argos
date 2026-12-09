// SPDX-License-Identifier: Apache-2.0
//
// T-UI-dbm-9 to T-UI-dbm-13: the presentation components of the database monitoring screens
// (docs/21 §8, docs/15 §9.22, ADR-0011 C-306) on their own: the "now" refresh line (live, stale,
// failing: old data never looks current), the load chart (one keyboard stop, column values for
// screen readers, Enter picks a step), the lock chain tree (root blocker first, tree keyboard,
// query links only where the page exists), the plan tree (costliest node, own-cost share, node
// details) and the setup SQL panel (password notice, steps with reasons, copy, the hosting and
// version choice, an item's fix). Collected strings render as text, never as markup or `title`.
// Requirements (test/README.md §5): { type: 'req', description: 'C-306' }, { type: 'req', description: 'SEC-60' }
import { fireEvent, render, screen, within } from '@testing-library/react';
import type { ReactNode } from 'react';
import { I18nextProvider } from 'react-i18next';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { beforeEach, describe, expect, it, vi } from 'vitest';

import { untrusted } from '../../../api/untrusted';
import { installDomStubs } from '../../../components/testing/dom';
import {
  findInjectedMarkup,
  XSS_PAYLOADS,
  xssFired,
} from '../../../components/testing/xssPayloads';
import { createI18n } from '../../../i18n';
import enDbm from '../../../locales/en/dbm.json';

import type { InstallScript } from './collection';
import { InstallSqlPanel } from './InstallSqlPanel';
import { LockChainTree } from './LockChainTree';
import { RefreshLine } from './parts';
import { parsePlan } from './planTree';
import { PlanTreeView } from './PlanTreeView';
import type { ActiveSessionView } from './sessions';
import { waitLoadOf } from './waitGroups';
import { WaitLoadChart } from './WaitLoadChart';

const T0 = Date.parse('2026-12-08T09:00:00Z');
const MIN = 60_000;

function show(node: ReactNode) {
  installDomStubs();
  const router = createMemoryRouter([{ path: '/', element: node }], { initialEntries: ['/'] });
  return render(
    <I18nextProvider i18n={createI18n('en')}>
      <RouterProvider router={router} />
    </I18nextProvider>,
  );
}

/**
 * No collected string reached the page as markup, and none sits in a `title` attribute (Ant Design
 * puts the chosen option's label of a select in one: product text, never collected text).
 */
function expectTextOnly(container: HTMLElement, collected: readonly string[]): void {
  expect(findInjectedMarkup(container)).toEqual([]);
  for (const element of container.querySelectorAll('[title]')) {
    const title = element.getAttribute('title') ?? '';
    for (const text of collected) {
      expect(title).not.toContain(text);
    }
  }
  expect(xssFired()).toBe(false);
}

beforeEach(() => {
  Reflect.deleteProperty(window, '__xss');
});

describe('T-UI-dbm-9 the "now" refresh line', () => {
  it('T-UI-dbm-9 live, stale after three intervals, failing, never', () => {
    const { rerender } = show(
      <RefreshLine updatedAt={null} now={T0} intervalMs={10_000} failing={false} />,
    );
    const line = screen.getByTestId('dbm-refresh');
    expect(line).toHaveAttribute('role', 'status');
    expect(line).toHaveTextContent(enDbm.refresh.never);
    const at = (updatedAt: number, failing: boolean) => (
      <I18nextProvider i18n={createI18n('en')}>
        <RefreshLine updatedAt={updatedAt} now={T0} intervalMs={10_000} failing={failing} />
      </I18nextProvider>
    );
    rerender(at(T0 - 5_000, false));
    expect(screen.getByTestId('dbm-refresh')).toHaveAttribute('data-state', 'ok');
    expect(screen.getByTestId('dbm-refresh')).toHaveTextContent(/Refreshes every 10 s/);
    // Older than three intervals: the sessions shown are old, and the line says so.
    rerender(at(T0 - 31_000, false));
    expect(screen.getByTestId('dbm-refresh')).toHaveAttribute('data-state', 'stale');
    expect(screen.getByTestId('dbm-refresh')).toHaveTextContent(/Not refreshed since/);
    // A failing refresh is the disconnected state, whatever the age.
    rerender(at(T0 - 5_000, true));
    expect(screen.getByTestId('dbm-refresh')).toHaveAttribute('data-state', 'down');
    expect(screen.getByTestId('dbm-refresh')).toHaveTextContent(/Refresh failing since/);
  });
});

describe('T-UI-dbm-10 load chart', () => {
  const timestamps = [0, 1, 2, 3].map((i) => new Date(T0 - (3 - i) * 5 * MIN).toISOString());
  const load = waitLoadOf(timestamps, [
    { group: { wait_group: 'cpu' }, values: [0.5, 0.6, null, 0.8] },
    { group: { wait_group: 'lock' }, values: [0, 0, null, 2] },
  ]);
  const range = { from: T0 - 20 * MIN, to: T0 };

  it('T-UI-dbm-10 one keyboard stop: arrows move the column, Enter picks its time', () => {
    const onSelect = vi.fn();
    show(<WaitLoadChart title="Load" load={load} range={range} onSelect={onSelect} />);
    const plot = screen.getByTestId('dbm-load-chart-plot');
    expect(plot).toHaveAttribute('role', 'slider');
    expect(plot).toHaveAttribute('tabindex', '0');
    expect(plot).toHaveAttribute('aria-valuemin', '0');
    expect(plot).toHaveAttribute('aria-valuemax', '3');
    fireEvent.focus(plot);
    fireEvent.keyDown(plot, { key: 'End' });
    expect(plot).toHaveAttribute('aria-valuenow', '3');
    fireEvent.keyDown(plot, { key: 'ArrowLeft' });
    expect(plot).toHaveAttribute('aria-valuenow', '2');
    fireEvent.keyDown(plot, { key: 'Home' });
    expect(plot).toHaveAttribute('aria-valuenow', '0');
    fireEvent.keyDown(plot, { key: 'Enter' });
    expect(onSelect).toHaveBeenCalledWith(Date.parse(timestamps[0] ?? ''));
    // The legend names the groups present; a hidden table gives every column's values.
    expect(screen.getByTestId('dbm-load-chart-legend')).toHaveTextContent(/CPU/);
    expect(document.querySelector('table.visually-hidden')).not.toBeNull();
  });

  it('T-UI-dbm-10 a range without snapshots says so instead of drawing zeros', () => {
    show(<WaitLoadChart title="Load" load={waitLoadOf([], [])} range={range} />);
    expect(screen.getByTestId('dbm-load-chart-empty')).toBeInTheDocument();
  });
});

function session(id: string, overrides: Partial<ActiveSessionView> = {}): ActiveSessionView {
  return {
    id,
    database: untrusted('orders'),
    user: untrusted('app'),
    application: null,
    client: null,
    state: 'active',
    background: false,
    waitGroup: null,
    waitEvent: null,
    transactionStart: null,
    statementStart: T0 - 5_000,
    stateSince: null,
    signature: null,
    text: null,
    textTruncated: false,
    blockedBy: [],
    ...overrides,
  };
}

describe('T-UI-dbm-11 lock chain tree', () => {
  const payload = XSS_PAYLOADS[0] ?? '<img src=x onerror=window.__xss=1>';
  const sessions = [
    session('10', {
      state: 'idle_in_transaction',
      transactionStart: T0 - 10 * MIN,
      signature: '1001',
      text: untrusted(`UPDATE orders SET note = ? /* ${payload} */`),
    }),
    session('11', { blockedBy: ['10'], waitGroup: 'lock', waitEvent: untrusted('transactionid') }),
    session('12', {
      blockedBy: ['11'],
      waitGroup: 'lock',
      signature: '0',
      text: untrusted('DELETE ...'),
    }),
    session('13'),
  ];

  it('T-UI-dbm-11 root blocker first, waits under it, tree keyboard, query links where a page exists', () => {
    const onSelect = vi.fn();
    const { container } = show(
      <LockChainTree
        sessions={sessions}
        at={T0}
        onSelect={onSelect}
        queryHref={(signature) => (signature === '0' ? null : `/databases/1/queries/${signature}`)}
      />,
    );
    const tree = screen.getByRole('tree', { name: enDbm.locks.title });
    const items = within(tree).getAllByRole('treeitem');
    expect(items.map((i) => i.getAttribute('aria-level'))).toEqual(['1', '2', '3']);
    expect(within(items[0] ?? tree).getByTestId('dbm-lock-root')).toHaveTextContent(
      enDbm.locks.rootBlocker,
    );
    expect(screen.getByTestId('dbm-lock-tree')).toHaveAttribute('data-blocked', '2');
    // The unblocked session is not in a chain.
    expect(tree).not.toHaveTextContent('13');
    // The blocker's statement links to its query page; the "other" signature has no page.
    expect(within(tree).getAllByRole('link')).toHaveLength(1);
    expect(within(tree).getByRole('link')).toHaveAttribute('href', '/databases/1/queries/1001');
    // Keyboard: one tab stop; Down moves, Left collapses, Enter selects.
    expect(items[0]).toHaveAttribute('tabindex', '0');
    expect(items[1]).toHaveAttribute('tabindex', '-1');
    fireEvent.keyDown(items[0] ?? tree, { key: 'ArrowDown' });
    expect(document.activeElement).toBe(items[1]);
    fireEvent.keyDown(items[1] ?? tree, { key: 'Enter' });
    expect(onSelect).toHaveBeenCalledWith('11');
    fireEvent.keyDown(items[0] ?? tree, { key: 'ArrowLeft' });
    expect(within(tree).getAllByRole('treeitem')).toHaveLength(1);
    expect(within(tree).getByRole('treeitem')).toHaveAttribute('aria-expanded', 'false');
    expectTextOnly(container, [payload]);
  });

  it('T-UI-dbm-11 nothing blocked: says so', () => {
    show(<LockChainTree sessions={[session('1')]} at={T0} />);
    expect(screen.getByTestId('dbm-lock-tree-empty')).toHaveTextContent(enDbm.locks.none);
  });
});

describe('T-UI-dbm-12 plan tree', () => {
  const plan = parsePlan(
    'postgresql_json',
    JSON.stringify([
      {
        Plan: {
          'Node Type': 'Hash Join',
          'Total Cost': 100,
          'Plan Rows': 10,
          'Hash Cond': '(o.customer_id = c.id)',
          Plans: [
            {
              'Node Type': 'Seq Scan',
              'Relation Name': 'orders',
              'Total Cost': 80,
              'Plan Rows': 1000,
            },
            {
              'Node Type': 'Index Scan',
              'Relation Name': 'customers',
              'Index Name': 'customers_pkey',
              'Total Cost': 5,
              'Plan Rows': 1,
              Filter: '<script>window.__xss=1</script>',
            },
          ],
        },
      },
    ]),
  );

  it("T-UI-dbm-12 the costliest node, own-cost shares and a node's details as text", () => {
    if (plan === null) {
      throw new Error('plan did not parse');
    }
    const { container } = show(<PlanTreeView plan={plan} />);
    expect(screen.getByTestId('dbm-plan-tree')).toHaveAttribute('data-nodes', '3');
    expect(screen.getByTestId('dbm-plan-tree-costliest')).toHaveTextContent('Seq Scan');
    expect(screen.getByTestId('dbm-plan-tree-costliest')).toHaveTextContent('orders');
    const rows = screen.getAllByTestId('dbm-plan-row');
    expect(rows).toHaveLength(3);
    expect(screen.getAllByTestId('dbm-plan-costliest')).toHaveLength(1);
    // Picking the index scan shows its properties (the filter as text).
    const indexRow = rows.find((r) => within(r).queryByText(/Index Scan/) !== null);
    fireEvent.click(within(indexRow ?? container).getByTestId('dbm-plan-node'));
    expect(screen.getByTestId('dbm-plan-tree-details')).toHaveTextContent(
      '<script>window.__xss=1</script>',
    );
    expectTextOnly(container, ['<script>window.__xss=1</script>']);
  });
});

describe('T-UI-dbm-13 setup SQL panel', () => {
  const script: InstallScript = {
    steps: [
      {
        purpose: untrusted('Create the monitoring user'),
        sql: untrusted("CREATE USER argos WITH PASSWORD '<password>';"),
        connectAs: untrusted('superuser'),
        database: null,
        requiredFor: ['connection'],
      },
      {
        purpose: untrusted('Read query statistics'),
        sql: untrusted('CREATE EXTENSION IF NOT EXISTS pg_stat_statements;'),
        connectAs: untrusted('superuser'),
        database: untrusted('orders'),
        requiredFor: ['postgresql_query_metrics'],
      },
    ],
    notes: [untrusted('Add pg_stat_statements to shared_preload_libraries and restart.')],
  };

  it('T-UI-dbm-13 password notice, steps with reasons and accounts, copy, hosting and version', () => {
    const onVariant = vi.fn();
    const onVersion = vi.fn();
    const { container } = show(
      <InstallSqlPanel
        script={script}
        variants={['self_hosted', 'aws_rds', 'aws_aurora']}
        variant="self_hosted"
        onVariantChange={onVariant}
        versions={[
          { value: '17', label: '2025' },
          { value: '16', label: '2022' },
        ]}
        version="16"
        onVersionChange={onVersion}
      />,
    );
    expect(screen.getByTestId('dbm-install-sql-password-notice')).toHaveTextContent(
      enDbm.install.passwordNotice,
    );
    const steps = screen.getAllByTestId('dbm-install-sql-step');
    expect(steps).toHaveLength(2);
    expect(steps[0]).toHaveTextContent('Create the monitoring user');
    expect(steps[0]).toHaveTextContent('superuser');
    expect(steps[1]).toHaveTextContent('orders');
    expect(steps[1]).toHaveTextContent(enDbm.collection.item.query_metrics);
    expect(screen.getByTestId('dbm-install-sql-placeholder')).toHaveTextContent(
      enDbm.install.placeholderHint,
    );
    expect(screen.getByTestId('dbm-install-sql-notes')).toHaveTextContent(
      'shared_preload_libraries',
    );
    expect(screen.getByTestId('dbm-install-sql-copy-all')).toBeInTheDocument();
    expect(screen.getByTestId('dbm-install-sql-variant')).toBeInTheDocument();
    // The chosen version is the reader's value (16) under the name operators know (SQL Server 2022).
    expect(screen.getByTestId('dbm-install-sql-version')).toHaveTextContent('2022');
    // No input asks for a password anywhere on the panel.
    expect(container.querySelector('input[type="password"]')).toBeNull();
    expectTextOnly(container, ['Create the monitoring user', 'Read query statistics', 'superuser']);
  });

  it("T-UI-dbm-13 an item's fix shows only its steps; a missing script says so", () => {
    const { unmount } = show(<InstallSqlPanel script={script} item="postgresql_query_metrics" />);
    expect(screen.getAllByTestId('dbm-install-sql-step')).toHaveLength(1);
    expect(screen.getByTestId('dbm-install-sql-step')).toHaveTextContent('pg_stat_statements');
    unmount();
    show(<InstallSqlPanel script={null} />);
    expect(screen.getByTestId('dbm-install-sql-unavailable')).toHaveTextContent(
      enDbm.install.unavailable,
    );
    expect(screen.getByTestId('dbm-install-sql-password-notice')).toBeInTheDocument();
  });
});
