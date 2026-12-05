// SPDX-License-Identifier: Apache-2.0
//
// T-UI-098a: the Teams screen (docs/15 §9.10, ADR-0010 C-284): the team list with counts, create
// (name checks), the selected team in the URL with its Members / Services / Notifications tabs,
// editing members (PUT with the complete set) and services (applications and groups, PUT
// /apps), rename and delete after a confirmation, and team, user and group names as text.
// T-UI-098f: deleting a team a notification policy still names (409 invalid_state, detail
// team: in_use, C-284 (7)) keeps the dialog open with a translated notice instead of the generic error.
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  noContent,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import { untrusted } from '../../../api/untrusted';
import { findInjectedMarkup, XSS_PAYLOADS } from '../../../components/testing/xssPayloads';
import { adminTeamBody, adminTeamDetailBody, appBody, userBody } from '../testing/fixtures';
import { adminApp, ME_ID } from '../testing/renderAdmin';

import { filterTeams, validTeamDescription, validTeamName } from './AdminTeamsPage';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'SEC-95' };

const FIND = { timeout: 5000 };
const T1 = '7e000000-0000-4000-8000-000000000001';
const T2 = '7e000000-0000-4000-8000-000000000002';
const U2 = '7f000000-0000-4000-8000-000000000002';
const U3 = '7f000000-0000-4000-8000-000000000003';

let stub: ApiStub;

function renderTeams(path = '/admin/teams') {
  const app = adminApp(path);
  return { ...render(app.element), ...app };
}

async function ready(): Promise<HTMLElement> {
  const page = await screen.findByTestId('admin-teams', {}, FIND);
  await waitFor(() => {
    expect(page.getAttribute('data-state')).toMatch(/ready|empty/);
  }, FIND);
  return page;
}

function teamRow(id: string): HTMLElement {
  const element = document.querySelector<HTMLElement>(
    `[data-table-id="admin-teams"] [data-row-key="${id}"]`,
  );
  if (element === null) {
    throw new Error(`no row ${id}`);
  }
  return element;
}

const payments = adminTeamBody(T1, {
  name: untrusted('Payments'),
  description: untrusted('Owns checkout'),
  member_count: 1,
  service_count: 2,
});
const platform = adminTeamBody(T2, { name: untrusted('Platform') });

beforeEach(() => {
  stub = installApiStub();
  stub.on('GET /api/v1/admin/teams', () => envelope([payments, platform]));
  stub.on(`GET /api/v1/admin/teams/${T1}`, () =>
    envelope(
      adminTeamDetailBody(
        payments,
        [
          {
            id: U2,
            username: untrusted('kim'),
            roles: ['viewer'],
            enabled: true,
            app_scope: 'listed',
          },
        ],
        { apps: [1], groups: [untrusted('payments')] },
      ),
    ),
  );
  stub.on(`GET /api/v1/admin/teams/${T2}`, () => envelope(adminTeamDetailBody(platform)));
  stub.on('GET /api/v1/admin/users', () =>
    envelope([
      userBody(ME_ID, { username: untrusted('me-admin'), roles: ['admin'] }),
      userBody(U2, { username: untrusted('kim') }),
      userBody(U3, { username: untrusted('lee'), roles: ['operator'] }),
    ]),
  );
  stub.on('GET /api/v1/apps', () =>
    envelope([
      appBody(1, { name: untrusted('orders') }),
      appBody(2, { name: untrusted('billing'), group: untrusted('payments') }),
    ]),
  );
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-098a Teams screen (ADR-0010 C-284)', () => {
  it('checks names and filters by name', () => {
    expect(validTeamName('  Payments ')).toBe('Payments');
    expect(validTeamName('   ')).toBeNull();
    expect(validTeamName('x'.repeat(65))).toBeNull();
    expect(validTeamDescription('d'.repeat(256))).toBe(true);
    expect(validTeamDescription('d'.repeat(257))).toBe(false);
    expect(filterTeams([payments, platform], 'pay').map((t) => t.id)).toEqual([T1]);
  });

  it('lists the teams with member and service counts and asks to select one', async () => {
    renderTeams();
    await ready();
    expect(within(teamRow(T1)).getByTestId('admin-team-members')).toHaveTextContent('1');
    expect(within(teamRow(T1)).getByTestId('admin-team-services-count')).toHaveTextContent('2');
    expect(screen.getByTestId('admin-team-none')).toBeInTheDocument();
  });

  it('opens a team from the URL with its members, services and notifications tabs', async () => {
    const { router } = renderTeams(`/admin/teams?team=${T1}`);
    await ready();
    const detail = await screen.findByTestId('admin-team-detail', {}, FIND);
    expect(screen.getByTestId('admin-team-title')).toHaveTextContent('Payments');
    expect(within(detail).getByTestId('admin-team-member-name')).toHaveTextContent('kim');
    expect(within(detail).getByTestId('admin-team-member-scope')).toHaveAttribute(
      'data-scope',
      'listed',
    );
    fireEvent.click(screen.getByTestId('admin-team-tab-services'));
    await waitFor(() => {
      expect(router.state.location.search).toContain('tab=services');
    });
    expect(await screen.findByTestId('admin-team-service-app', {}, FIND)).toHaveTextContent(
      'orders',
    );
    expect(screen.getByTestId('admin-team-service-group')).toHaveTextContent('payments');
    fireEvent.click(screen.getByTestId('admin-team-tab-notifications'));
    expect(await screen.findByTestId('admin-team-panel-notifications', {}, FIND)).toBeVisible();
  });

  it('creates a team and selects it', async () => {
    stub.on('POST /api/v1/admin/teams', () =>
      envelope(adminTeamDetailBody(adminTeamBody(T2, { name: untrusted('SRE') })), {}, 201),
    );
    const { router } = renderTeams();
    await ready();
    fireEvent.click(screen.getByTestId('admin-team-new'));
    const dialog = await screen.findByTestId('admin-confirm');
    const ok = within(dialog).getByTestId('admin-confirm-ok');
    expect(ok).toBeDisabled();
    fireEvent.change(within(dialog).getByTestId('admin-team-field-name'), {
      target: { value: '  SRE  ' },
    });
    fireEvent.change(within(dialog).getByTestId('admin-team-field-description'), {
      target: { value: 'On call' },
    });
    expect(ok).toBeEnabled();
    fireEvent.click(ok);
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/admin/teams')).toHaveLength(1);
    }, FIND);
    expect(stub.calls('POST /api/v1/admin/teams')[0]?.body).toEqual({
      name: 'SRE',
      description: 'On call',
    });
    await waitFor(() => {
      expect(router.state.location.search).toContain(`team=${T2}`);
    });
  });

  it('replaces the members with the complete set after a confirmation', async () => {
    stub.on(`PUT /api/v1/admin/teams/${T1}/members`, () => envelope(adminTeamDetailBody(payments)));
    renderTeams(`/admin/teams?team=${T1}`);
    await ready();
    fireEvent.click(await screen.findByTestId('admin-team-members-edit', {}, FIND));
    const dialog = await screen.findByTestId('admin-confirm');
    expect(dialog).toHaveTextContent('sessions end');
    fireEvent.click(await within(dialog).findByTestId(`admin-team-member-${U3}`, {}, FIND));
    fireEvent.click(within(dialog).getByTestId(`admin-team-member-${U2}`));
    fireEvent.click(within(dialog).getByTestId('admin-confirm-ok'));
    await waitFor(() => {
      expect(stub.calls(`PUT /api/v1/admin/teams/${T1}/members`)).toHaveLength(1);
    }, FIND);
    expect(stub.calls(`PUT /api/v1/admin/teams/${T1}/members`)[0]?.body).toEqual({
      user_ids: [U3],
    });
  });

  it('replaces the services: applications and groups, no all/selected choice', async () => {
    stub.on(`PUT /api/v1/admin/teams/${T1}/apps`, () => envelope(adminTeamDetailBody(payments)));
    renderTeams(`/admin/teams?team=${T1}&tab=services`);
    await ready();
    fireEvent.click(await screen.findByTestId('admin-team-services-edit', {}, FIND));
    const dialog = await screen.findByTestId('admin-confirm');
    expect(within(dialog).getByTestId('admin-team-services')).toBeInTheDocument();
    expect(within(dialog).queryByTestId('admin-user-access-scope')).toBeNull();
    fireEvent.click(await within(dialog).findByTestId('admin-user-access-app-2', {}, FIND));
    fireEvent.click(within(dialog).getByLabelText('payments'));
    fireEvent.click(within(dialog).getByTestId('admin-confirm-ok'));
    await waitFor(() => {
      expect(stub.calls(`PUT /api/v1/admin/teams/${T1}/apps`)).toHaveLength(1);
    }, FIND);
    expect(stub.calls(`PUT /api/v1/admin/teams/${T1}/apps`)[0]?.body).toEqual({
      apps: [1, 2],
      groups: [],
    });
  });

  it('renames and deletes a team from the detail menu', async () => {
    stub.on(`PATCH /api/v1/admin/teams/${T1}`, () => envelope(adminTeamDetailBody(payments)));
    stub.on(`DELETE /api/v1/admin/teams/${T1}`, () => noContent());
    const { router } = renderTeams(`/admin/teams?team=${T1}`);
    await ready();
    await screen.findByTestId('admin-team-detail', {}, FIND);
    fireEvent.click(screen.getByTestId('row-actions-more'));
    fireEvent.click(within(screen.getByTestId('row-actions-menu')).getByTestId('admin-team-edit'));
    let dialog = await screen.findByTestId('admin-confirm');
    fireEvent.change(within(dialog).getByTestId('admin-team-field-name'), {
      target: { value: 'Payments EU' },
    });
    fireEvent.click(within(dialog).getByTestId('admin-confirm-ok'));
    await waitFor(() => {
      expect(stub.calls(`PATCH /api/v1/admin/teams/${T1}`)[0]?.body).toEqual({
        name: 'Payments EU',
        description: 'Owns checkout',
      });
    }, FIND);
    await waitFor(() => {
      expect(screen.queryByTestId('admin-confirm')).toBeNull();
    }, FIND);
    fireEvent.click(screen.getByTestId('row-actions-more'));
    fireEvent.click(
      within(screen.getByTestId('row-actions-menu')).getByTestId('admin-team-delete'),
    );
    dialog = await screen.findByTestId('admin-confirm');
    expect(dialog).toHaveTextContent('sessions end');
    fireEvent.click(within(dialog).getByTestId('admin-confirm-ok'));
    await waitFor(() => {
      expect(stub.calls(`DELETE /api/v1/admin/teams/${T1}`)).toHaveLength(1);
    }, FIND);
    await waitFor(() => {
      expect(router.state.location.search).not.toContain('team=');
    });
  });

  it('T-UI-098f explains a delete refused because a notification policy names the team', async () => {
    stub.on(`DELETE /api/v1/admin/teams/${T1}`, () =>
      errorBody(409, 'invalid_state', { details: [{ field: 'team', reason: 'in_use' }] }),
    );
    renderTeams(`/admin/teams?team=${T1}`);
    await ready();
    await screen.findByTestId('admin-team-detail', {}, FIND);
    fireEvent.click(screen.getByTestId('row-actions-more'));
    fireEvent.click(
      within(screen.getByTestId('row-actions-menu')).getByTestId('admin-team-delete'),
    );
    const dialog = await screen.findByTestId('admin-confirm');
    fireEvent.click(within(dialog).getByTestId('admin-confirm-ok'));
    const notice = await within(dialog).findByTestId('admin-team-in-use', {}, FIND);
    expect(notice).toHaveTextContent('Notification policies still name this team');
    expect(within(dialog).queryByTestId('admin-confirm-error')).toBeNull();
    expect(screen.getByTestId('admin-confirm')).toBeInTheDocument();
  });

  it('renders team, user and group names as text (SEC-60)', async () => {
    const payload = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
    stub.on('GET /api/v1/admin/teams', () =>
      envelope([adminTeamBody(T1, { name: untrusted(payload) })]),
    );
    stub.on(`GET /api/v1/admin/teams/${T1}`, () =>
      envelope(
        adminTeamDetailBody(
          adminTeamBody(T1, { name: untrusted(payload), description: untrusted(payload) }),
          [
            {
              id: U2,
              username: untrusted(payload),
              roles: ['viewer'],
              enabled: true,
              app_scope: 'all',
            },
          ],
          { apps: [], groups: [untrusted(payload)] },
        ),
      ),
    );
    const { container } = renderTeams(`/admin/teams?team=${T1}`);
    await ready();
    await screen.findByTestId('admin-team-detail', {}, FIND);
    expect(findInjectedMarkup(container)).toEqual([]);
    expect(screen.getByTestId('admin-team-title')).toHaveTextContent(payload);
  });
});
