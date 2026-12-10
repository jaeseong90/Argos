// SPDX-License-Identifier: Apache-2.0
//
// T-UI-519: the cross-area links of the database area (docs/26 §2.4, ADR-0011 C-326): a running
// transaction's SQL opens the database's sessions it matches (application name and query) or says
// why there is none, and an incident's timeline names the database of a database row and opens
// the query of a plan cost change. Collected strings are text only.
// Requirements (test/README.md §5): { type: 'req', description: 'C-326' }
import { QueryClientProvider } from '@tanstack/react-query';
import { render, screen } from '@testing-library/react';
import type { ReactNode } from 'react';
import { I18nextProvider } from 'react-i18next';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import type { IncidentTimelineEntry } from '../../api/incidents';
import { createQueryClient } from '../../api/queryClient';
import { untrusted } from '../../api/untrusted';
import { installDomStubs } from '../../components/testing/dom';
import { findInjectedMarkup, xssFired } from '../../components/testing/xssPayloads';
import { createI18n } from '../../i18n';
import { activitySession } from '../databases/testing/dbmFixtures';
import { DB_ORDERS } from '../databases/testing/fixtures';
import { DatabaseEntryText, databaseEntryHref } from '../incidents/DatabaseEntryText';

import { ActiveDbSessions } from './ActiveDbSessions';

const MARKUP = '<img src=x onerror=window.__xss=1>';
const PATH = 'GET /api/v1/apps/7/active/abc/db-sessions';
let stub: ApiStub;

function show(node: ReactNode) {
  installDomStubs();
  const router = createMemoryRouter([{ path: '/', element: node }], { initialEntries: ['/'] });
  return render(
    <QueryClientProvider client={createQueryClient()}>
      <I18nextProvider i18n={createI18n('en')}>
        <RouterProvider router={router} />
      </I18nextProvider>
    </QueryClientProvider>,
  );
}

function answer(overrides: Record<string, unknown>) {
  return {
    status: 'ok',
    entity_id: DB_ORDERS,
    entity_name: 'orders-db',
    engine: 'postgresql',
    signature: '00000000000003e9',
    snapshot_ts: '2026-12-08T09:00:00.000Z',
    sessions: [],
    ...overrides,
  };
}

beforeEach(() => {
  Reflect.deleteProperty(window, '__xss');
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-519 a running SQL transaction opens its database sessions (docs/26 §2.4)', () => {
  it('T-UI-519 matched sessions link to their samples, the database to its sessions at the snapshot', async () => {
    stub.on(PATH, () =>
      envelope(
        answer({
          entity_name: MARKUP,
          sessions: [
            { match: 'both', session: activitySession('21') },
            { match: 'application', session: activitySession('23') },
          ],
        }),
      ),
    );
    show(<ActiveDbSessions appId={7} txId="abc" instanceId={3} />);
    const block = await screen.findByTestId('active-db-sessions');
    expect(block).toHaveAttribute('data-status', 'ok');
    expect(stub.calls(PATH).at(-1)?.query.get('instance')).toBe('3');
    const sessions = screen.getAllByTestId('active-db-session');
    expect(sessions).toHaveLength(2);
    expect(sessions[0]?.getAttribute('href')).toContain(`/databases/${DB_ORDERS}/samples/21`);
    expect(sessions[0]?.getAttribute('href')).toContain('ts=');
    expect(block).toHaveTextContent('application and query');
    expect(screen.getByTestId('active-db-snapshot').getAttribute('href')).toContain('tab=sessions');
    expect(findInjectedMarkup(block)).toEqual([]);
    expect(xssFired()).toBe(false);
  });

  it('T-UI-519 a hidden or unknown database says so, without a link', async () => {
    stub.on(PATH, () =>
      envelope(
        answer({
          status: 'no_database',
          entity_id: null,
          entity_name: null,
          engine: null,
          snapshot_ts: null,
        }),
      ),
    );
    show(<ActiveDbSessions appId={7} txId="abc" instanceId={3} />);
    const block = await screen.findByTestId('active-db-sessions');
    expect(block).toHaveAttribute('data-status', 'no_database');
    expect(screen.getByTestId('active-db-status')).toHaveTextContent('not known or not visible');
    expect(screen.queryByTestId('active-db-link')).toBeNull();
    expect(screen.queryByTestId('active-db-snapshot')).toBeNull();
  });
});

function dbEntry(
  kind: string,
  detail: Record<string, string>,
  title: string | null,
): IncidentTimelineEntry {
  return {
    entry_id: `dbm:${kind}`,
    ts: '2026-12-08T09:00:00.000Z',
    type: 'database',
    kind,
    text: null,
    author_id: null,
    actor: null,
    app_id: null,
    app_name: null,
    instance_id: null,
    instance_name: null,
    rule_id: null,
    rule_name: null,
    severity: null,
    from_state: null,
    to_state: null,
    event_id: null,
    command_id: null,
    status: null,
    title: title === null ? null : untrusted(title),
    version: null,
    detail,
  } as unknown as IncidentTimelineEntry;
}

describe('T-UI-519 database rows of an incident timeline (docs/26 §2.4)', () => {
  it('T-UI-519 each row opens its place: the query of a plan change, the deadlocks, the events', () => {
    expect(
      databaseEntryHref(
        dbEntry('plan_cost_change', { entity_id: DB_ORDERS, signature: '00000000000003e9' }, 'x'),
      ),
    ).toBe(`/databases/${DB_ORDERS}/queries/00000000000003e9`);
    expect(databaseEntryHref(dbEntry('deadlock', { entity_id: DB_ORDERS }, 'x'))).toContain(
      'focus=deadlocks',
    );
    expect(databaseEntryHref(dbEntry('role_change', { entity_id: DB_ORDERS }, 'x'))).toContain(
      'tab=events',
    );
    expect(databaseEntryHref(dbEntry('role_change', { entity_id: 'x/../1' }, 'x'))).toBeNull();
  });

  it('T-UI-519 the row says what happened and names the database as text', () => {
    show(
      <DatabaseEntryText
        entry={dbEntry(
          'role_change',
          { entity_id: DB_ORDERS, from: 'primary', to: 'replica' },
          MARKUP,
        )}
      />,
    );
    const row = screen.getByTestId('incident-database-entry');
    expect(row).toHaveTextContent('Role changed from primary to replica');
    expect(row).toHaveTextContent(MARKUP);
    expect(findInjectedMarkup(row)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
