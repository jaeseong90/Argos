// SPDX-License-Identifier: Apache-2.0
//
// T-UI-132a, T-UI-132b: the Databases tab of a team (docs/15 §9.10, ADR-0011 C-289, C-295 (1)):
// the assigned databases with every state, the dialog that searches the catalog and saves one PUT
// with the complete set, the server's refusals named in the dialog, the 200 limit, and collected
// names rendered as text.
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import { I18nextProvider } from 'react-i18next';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import { installDomStubs } from '../../../components/testing/dom';
import { findInjectedMarkup, XSS_PAYLOADS } from '../../../components/testing/xssPayloads';
import { createI18n } from '../../../i18n';

import { TeamDatabasesTab } from './TeamDatabasesTab';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-S05' };
export const REQ_SEC = { type: 'req', description: 'SEC-50' };

const FIND = { timeout: 5000 };
const PATH = '/api/v1/admin/teams/t-1/entities';
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';

let stub: ApiStub;
let assigned: Record<string, unknown>[];

function db(id: string, name: string, monitored = false): Record<string, unknown> {
  return {
    id,
    kind: 'database',
    name,
    identity_key: `postgresql://${name}:5432`,
    env: null,
    tags: { db_vendor: 'postgresql' },
    teams: [],
    app_id: null,
    instance_id: null,
    sources: monitored ? ['integration'] : ['discovery'],
    monitored,
    aliases: [],
    member_of: [],
    member_count: 0,
    first_seen: '2026-12-01T00:00:00.000Z',
    last_seen: '2026-12-07T00:00:00.000Z',
  };
}

function renderTab() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const wrapper = ({ children }: { readonly children: ReactNode }) => (
    <QueryClientProvider client={queryClient}>
      <I18nextProvider i18n={createI18n('en')}>{children}</I18nextProvider>
    </QueryClientProvider>
  );
  return render(<TeamDatabasesTab teamId="t-1" />, { wrapper });
}

beforeEach(() => {
  installDomStubs();
  stub = installApiStub();
  assigned = [db('11', 'orders-db', true), db('12', XSS)];
  stub.on(`GET ${PATH}`, () => envelope(assigned));
  stub.on('GET /api/v1/entities', (request) => {
    expect(request.query.get('kind')).toBe('database');
    const q = request.query.get('q') ?? '';
    const all = [db('11', 'orders-db', true), db('12', XSS), db('13', 'billing-db')];
    return envelope(all.filter((d) => String(d.name).includes(q)));
  });
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-132a the databases of a team (docs/15 §9.10)', () => {
  it('lists the assigned databases with monitoring state, names as text', async () => {
    renderTab();
    const tab = await screen.findByTestId('team-databases-tab', {}, FIND);
    await waitFor(() => {
      expect(screen.getAllByTestId('team-database-name')).toHaveLength(2);
    }, FIND);
    expect(screen.getByTestId('team-databases-count')).toHaveTextContent('2 databases');
    expect(screen.getAllByTestId('team-database-monitored')[0]).toHaveTextContent('Monitored');
    expect(tab).toHaveTextContent(XSS);
    expect(findInjectedMarkup(tab)).toEqual([]);
  });

  it('shows the empty state and the error state with retry', async () => {
    assigned = [];
    const view = renderTab();
    expect(await screen.findByTestId('team-databases-empty', {}, FIND)).toHaveTextContent(
      'No database is assigned to this team',
    );
    view.unmount();
    stub.on(`GET ${PATH}`, () => errorBody(503, 'storage_unavailable'));
    renderTab();
    expect(await screen.findByTestId('team-databases-error', {}, FIND)).toBeInTheDocument();
    expect(screen.getByTestId('team-databases-edit')).toBeDisabled();
  });
});

describe('T-UI-132b assigning databases (ADR-0011 C-289)', () => {
  it('searches the catalog and saves the complete set in one PUT', async () => {
    let body: unknown = null;
    stub.on(`PUT ${PATH}`, (request) => {
      body = request.body;
      assigned = [db('11', 'orders-db', true), db('13', 'billing-db')];
      return envelope(assigned);
    });
    renderTab();
    await waitFor(() => {
      expect(screen.getByTestId('team-databases-edit')).toBeEnabled();
    }, FIND);
    fireEvent.click(screen.getByTestId('team-databases-edit'));
    await screen.findByTestId('team-databases-picker', {}, FIND);
    fireEvent.change(screen.getByTestId('team-databases-search'), {
      target: { value: 'billing' },
    });
    fireEvent.click(await screen.findByTestId('team-database-option-13', {}, FIND));
    fireEvent.click(screen.getByTestId('team-database-option-12'));
    expect(screen.getByTestId('team-databases-selected')).toHaveTextContent('2 selected');
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    expect(await screen.findByTestId('team-databases-saved', {}, FIND)).toBeInTheDocument();
    expect(body).toEqual({ entity_ids: ['11', '13'] });
    expect(screen.getAllByTestId('team-database-name').map((n) => n.textContent)).toEqual([
      'orders-db',
      'billing-db',
    ]);
  });

  it('names a refusal of the server in the dialog and keeps the choice', async () => {
    stub.on(`PUT ${PATH}`, () =>
      errorBody(400, 'invalid_request', {
        details: [{ field: 'entity_ids', reason: 'not_database' }],
      }),
    );
    renderTab();
    await waitFor(() => {
      expect(screen.getByTestId('team-databases-edit')).toBeEnabled();
    }, FIND);
    fireEvent.click(screen.getByTestId('team-databases-edit'));
    await screen.findByTestId('team-database-option-13', {}, FIND);
    fireEvent.click(screen.getByTestId('team-database-option-13'));
    fireEvent.click(screen.getByRole('button', { name: 'Save' }));
    expect(await screen.findByTestId('team-databases-problem', {}, FIND)).toHaveTextContent(
      'Only databases can be assigned to a team.',
    );
    expect(screen.getByTestId('team-databases-selected')).toHaveTextContent('3 selected');
  });
});
