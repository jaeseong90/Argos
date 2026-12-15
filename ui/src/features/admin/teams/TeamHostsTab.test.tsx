// SPDX-License-Identifier: Apache-2.0
//
// T-UI-675, T-UI-676: the Hosts tab of a team (docs/15 §9.10, docs/27 §3.3.9, ADR-0011 C-341 (1)):
// the hosts assigned to the team asked with `kind=host` (never the databases' list), each linked to
// its host page, the link to the host list filtered by the team, the dialog that searches the host
// catalog and saves one PUT `?kind=host` with the complete set, the server's refusals (not a host,
// unknown, more than 200) named in the dialog, and host names as text. The tab is on the team
// screen between Databases and Notifications.
// Requirements (test/README.md §5): { type: 'req', description: 'C-341' }, { type: 'req', description: 'SEC-60' }
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { I18nextProvider } from 'react-i18next';
import { createMemoryRouter, RouterProvider } from 'react-router';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import { installDomStubs } from '../../../components/testing/dom';
import {
  findInjectedMarkup,
  XSS_PAYLOADS,
  xssFired,
} from '../../../components/testing/xssPayloads';
import { createI18n } from '../../../i18n';
import enEntities from '../../../locales/en/entities.json';
import { ADMIN_TEAM_TABS } from '../../../state/urlState';

import { hostSaveProblem, TeamHostsTab, teamHostsPath } from './TeamHostsTab';

export const REQ = { type: 'req', description: 'C-341' };

const FIND = { timeout: 5000 };
const PATH = '/api/v1/admin/teams/t-1/entities';
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';

let stub: ApiStub;
let assigned: Record<string, unknown>[];
/** The `kind` of every request of the team's entity list. */
let kinds: (string | null)[];

function host(id: string, name: string, env: string | null = 'prod'): Record<string, unknown> {
  return {
    id,
    kind: 'host',
    name,
    identity_key: `host:${name}`,
    env,
    tags: {},
    teams: [],
    app_id: null,
    instance_id: null,
    sources: ['host_agent'],
    monitored: false,
    aliases: [],
    member_of: [],
    member_count: 0,
    first_seen: '2026-12-01T00:00:00.000Z',
    last_seen: '2026-12-14T00:00:00.000Z',
  };
}

function renderTab(team = { id: 't-1', name: 'Payments' }) {
  installDomStubs();
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const router = createMemoryRouter(
    [
      { path: '/admin/teams', element: <TeamHostsTab team={team} /> },
      { path: '/hosts', element: <p data-testid="hosts-stub" /> },
      { path: '/hosts/:entityId', element: <p data-testid="host-stub" /> },
    ],
    { initialEntries: ['/admin/teams'] },
  );
  render(
    <QueryClientProvider client={queryClient}>
      <I18nextProvider i18n={createI18n('en')}>
        <RouterProvider router={router} />
      </I18nextProvider>
    </QueryClientProvider>,
  );
  return router;
}

beforeEach(() => {
  stub = installApiStub();
  kinds = [];
  assigned = [host('7001', 'rocky-web-1'), host('7003', XSS, null)];
  stub.on(`GET ${PATH}`, (request) => {
    kinds.push(request.query.get('kind'));
    return envelope(assigned);
  });
  stub.on('GET /api/v1/entities', (request) => {
    expect(request.query.get('kind')).toBe('host');
    const q = request.query.get('q') ?? '';
    const all = [
      host('7001', 'rocky-web-1'),
      host('7003', XSS, null),
      host('7009', 'rocky-batch-1'),
    ];
    return envelope(all.filter((h) => String(h.name).includes(q)));
  });
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

describe('T-UI-675 the hosts of a team (ADR-0011 C-341 (1))', () => {
  it('T-UI-675 the team screen has a Hosts tab after Databases', () => {
    expect(ADMIN_TEAM_TABS).toEqual(['members', 'services', 'databases', 'hosts', 'notifications']);
  });

  it('T-UI-675 lists the hosts asked with kind=host, each linked to its page, and links to the filtered host list', async () => {
    const router = renderTab();
    const tab = await screen.findByTestId('team-hosts-tab', {}, FIND);
    const links = await screen.findAllByTestId('team-host-link', {}, FIND);
    expect(links).toHaveLength(2);
    expect(links[0]).toHaveAttribute('href', '/hosts/7001');
    expect(kinds).toEqual(['host']);
    expect(screen.getByTestId('team-hosts-count')).toHaveTextContent('2 hosts');
    expect(tab).toHaveTextContent(enEntities.teamHosts.note);
    const list = screen.getByTestId('team-hosts-list-link');
    expect(list).toHaveAttribute('href', '/hosts?team=Payments');
    expect(teamHostsPath('A & B')).toBe('/hosts?team=A%20%26%20B');
    fireEvent.click(list);
    await waitFor(() => {
      expect(router.state.location.pathname).toBe('/hosts');
    }, FIND);
    expect(router.state.location.search).toBe('?team=Payments');
  });

  it('T-UI-675 searches the host catalog and saves the complete set in one PUT with kind=host', async () => {
    let body: unknown = null;
    let putKind: string | null = null;
    stub.on(`PUT ${PATH}`, (request) => {
      body = request.body;
      putKind = request.query.get('kind');
      assigned = [host('7001', 'rocky-web-1'), host('7009', 'rocky-batch-1')];
      return envelope(assigned);
    });
    renderTab();
    await waitFor(() => {
      expect(screen.getByTestId('team-hosts-edit')).toBeEnabled();
    }, FIND);
    fireEvent.click(screen.getByTestId('team-hosts-edit'));
    await screen.findByTestId('team-hosts-picker', {}, FIND);
    fireEvent.change(screen.getByTestId('team-hosts-search'), { target: { value: 'batch' } });
    fireEvent.click(await screen.findByTestId('team-host-option-7009', {}, FIND));
    fireEvent.click(screen.getByTestId('team-host-option-7003'));
    expect(screen.getByTestId('team-hosts-selected')).toHaveTextContent('2 selected');
    fireEvent.click(screen.getByTestId('admin-confirm-ok'));
    expect(await screen.findByTestId('team-hosts-saved', {}, FIND)).toBeInTheDocument();
    expect(body).toEqual({ entity_ids: ['7001', '7009'] });
    expect(putKind).toBe('host');
    await waitFor(() => {
      expect(screen.getAllByTestId('team-host-link').map((n) => n.textContent)).toEqual([
        'rocky-web-1',
        'rocky-batch-1',
      ]);
    }, FIND);
  });

  it('T-UI-675 names the server refusals in the dialog and keeps the choice', async () => {
    let reason = 'not_host';
    stub.on(`PUT ${PATH}`, () =>
      errorBody(400, reason === 'too_many' ? 'limit_exceeded' : 'invalid_request', {
        details: [{ field: 'entity_ids', reason }],
      }),
    );
    renderTab();
    await waitFor(() => {
      expect(screen.getByTestId('team-hosts-edit')).toBeEnabled();
    }, FIND);
    fireEvent.click(screen.getByTestId('team-hosts-edit'));
    await screen.findByTestId('team-hosts-picker', {}, FIND);
    fireEvent.click(screen.getByTestId('admin-confirm-ok'));
    expect(await screen.findByTestId('team-hosts-problem', {}, FIND)).toHaveTextContent(
      enEntities.teamHosts.error.not_host,
    );
    expect(screen.getByTestId('team-hosts-picker')).toBeInTheDocument();
    reason = 'too_many';
    fireEvent.click(screen.getByTestId('admin-confirm-ok'));
    await waitFor(() => {
      expect(screen.getByTestId('team-hosts-problem')).toHaveTextContent(
        enEntities.teamHosts.error.limit.replace('{{max}}', '200'),
      );
    }, FIND);
    expect(hostSaveProblem(new Error('network'))).toBeNull();
  });

  it('T-UI-675 says so when no host is assigned', async () => {
    assigned = [];
    renderTab();
    expect(await screen.findByTestId('team-hosts-empty', {}, FIND)).toHaveTextContent(
      enEntities.teamHosts.none,
    );
    expect(screen.queryByTestId('team-hosts-list-link')).toBeNull();
  });
});

describe('T-UI-676 host names in the team tab are text', () => {
  it('T-UI-676 names and environments render as text in the list and the picker (XSS seeds inert)', async () => {
    assigned = XSS_PAYLOADS.map((payload, i) => host(String(8000 + i), payload, payload));
    renderTab();
    const tab = await screen.findByTestId('team-hosts-tab', {}, FIND);
    await waitFor(() => {
      expect(screen.getAllByTestId('team-host-link').length).toBe(XSS_PAYLOADS.length);
    }, FIND);
    fireEvent.click(screen.getByTestId('team-hosts-edit'));
    const picker = await screen.findByTestId('team-hosts-picker', {}, FIND);
    expect(within(picker).getAllByRole('checkbox').length).toBeGreaterThan(0);
    expect(tab).toHaveTextContent(XSS);
    expect(findInjectedMarkup(document.body)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
