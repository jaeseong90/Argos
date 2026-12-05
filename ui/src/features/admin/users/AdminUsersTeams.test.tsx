// SPDX-License-Identifier: Apache-2.0
//
// T-UI-098c: e-mail address and teams of users (docs/15 §9.10, ADR-0010 C-284 (1), (4)): the
// "Teams" column with team names, editing the teams (PATCH team_ids, the complete set), editing
// the e-mail address (form check, empty clears), and creating a user with both.
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../../test/apiStub';
import { validEmail } from '../../../api/teams';
import { untrusted } from '../../../api/untrusted';
import { adminTeamBody, userBody } from '../testing/fixtures';
import { adminApp, ME_ID } from '../testing/renderAdmin';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'SEC-95' };

const FIND = { timeout: 5000 };
const U2 = '7f000000-0000-4000-8000-000000000002';
const U3 = '7f000000-0000-4000-8000-000000000003';
const T1 = '7e000000-0000-4000-8000-000000000001';
const T2 = '7e000000-0000-4000-8000-000000000002';

let stub: ApiStub;

function renderUsers() {
  const app = adminApp('/admin/users');
  return { ...render(app.element), ...app };
}

async function ready(): Promise<HTMLElement> {
  const page = await screen.findByTestId('admin-users', {}, FIND);
  await waitFor(() => {
    expect(page).toHaveAttribute('data-state', 'ready');
  }, FIND);
  return page;
}

function row(id: string): HTMLElement {
  const element = document.querySelector<HTMLElement>(
    `[data-table-id="admin-users"] [data-row-key="${id}"]`,
  );
  if (element === null) {
    throw new Error(`no row ${id}`);
  }
  return element;
}

function menuOf(id: string): HTMLElement {
  fireEvent.click(within(row(id)).getByTestId('row-actions-more'));
  return screen.getByTestId('row-actions-menu');
}

beforeEach(() => {
  stub = installApiStub();
  stub.on('GET /api/v1/admin/users', () =>
    envelope([
      userBody(ME_ID, { username: untrusted('me-admin'), roles: ['admin'] }),
      userBody(U2, {
        username: untrusted('kim'),
        team_ids: [T2, T1],
        email: untrusted('kim@example.com'),
      }),
      userBody(U3, { username: untrusted('lee'), roles: ['operator'] }),
    ]),
  );
  stub.on('GET /api/v1/admin/teams', () =>
    envelope([
      adminTeamBody(T1, { name: untrusted('Payments') }),
      adminTeamBody(T2, { name: untrusted('Checkout') }),
    ]),
  );
  stub.on('GET /api/v1/apps', () => envelope([]));
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-098c e-mail and teams of users (ADR-0010 C-284)', () => {
  it('checks the form of an address (empty is allowed)', () => {
    expect(validEmail('')).toBe(true);
    expect(validEmail('kim@example.com')).toBe(true);
    expect(validEmail('kim@example')).toBe(false);
    expect(validEmail('a b@example.com')).toBe(false);
    expect(validEmail('a@@example.com')).toBe(false);
  });

  it('lists the team names of each user', async () => {
    renderUsers();
    await ready();
    await waitFor(() => {
      expect(within(row(U2)).getByTestId('admin-user-teams-cell')).toHaveTextContent(
        'Checkout, Payments',
      );
    }, FIND);
    expect(within(row(U3)).getByTestId('admin-user-teams-cell')).toHaveTextContent('No team');
  });

  it('replaces the teams of a user with the complete set', async () => {
    stub.on('PATCH /api/v1/admin/users/' + U3, () => envelope(userBody(U3)));
    renderUsers();
    await ready();
    fireEvent.click(within(menuOf(U3)).getByTestId('admin-user-teams-edit'));
    const dialog = await screen.findByTestId('admin-confirm');
    const ok = within(dialog).getByTestId('admin-confirm-ok');
    expect(ok).toBeDisabled();
    fireEvent.click(await within(dialog).findByTestId(`admin-user-team-${T1}`, {}, FIND));
    expect(ok).toBeEnabled();
    fireEvent.click(ok);
    await waitFor(() => {
      expect(stub.calls('PATCH /api/v1/admin/users/' + U3)).toHaveLength(1);
    }, FIND);
    expect(stub.calls('PATCH /api/v1/admin/users/' + U3)[0]?.body).toEqual({ team_ids: [T1] });
  });

  it('changes and clears an e-mail address; an invalid one cannot be sent', async () => {
    stub.on('PATCH /api/v1/admin/users/' + U2, () => envelope(userBody(U2)));
    renderUsers();
    await ready();
    fireEvent.click(within(menuOf(U2)).getByTestId('admin-user-email-edit'));
    const dialog = await screen.findByTestId('admin-confirm');
    const field = within(dialog).getByTestId('admin-user-field-email');
    expect(field).toHaveValue('kim@example.com');
    const ok = within(dialog).getByTestId('admin-confirm-ok');
    fireEvent.change(field, { target: { value: 'kim@' } });
    expect(ok).toBeDisabled();
    expect(dialog).toHaveTextContent('name@example.com');
    fireEvent.change(field, { target: { value: '' } });
    expect(ok).toBeEnabled();
    fireEvent.click(ok);
    await waitFor(() => {
      expect(stub.calls('PATCH /api/v1/admin/users/' + U2)[0]?.body).toEqual({ email: '' });
    }, FIND);
  });

  it('creates a user with an e-mail address and teams', async () => {
    stub.on('POST /api/v1/admin/users', () =>
      envelope({ user: userBody(U3, { username: untrusted('park') }) }, {}, 201),
    );
    renderUsers();
    await ready();
    fireEvent.click(screen.getByTestId('admin-user-new'));
    const dialog = await screen.findByTestId('admin-confirm');
    fireEvent.change(within(dialog).getByTestId('admin-user-field-username'), {
      target: { value: 'park' },
    });
    fireEvent.change(within(dialog).getByTestId('admin-user-field-email'), {
      target: { value: 'park@example.com' },
    });
    fireEvent.click(await within(dialog).findByTestId(`admin-user-team-${T2}`, {}, FIND));
    fireEvent.click(within(dialog).getByTestId('admin-confirm-ok'));
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/admin/users')).toHaveLength(1);
    }, FIND);
    expect(stub.calls('POST /api/v1/admin/users')[0]?.body).toMatchObject({
      username: 'park',
      email: 'park@example.com',
      team_ids: [T2],
    });
  });
});
