// SPDX-License-Identifier: Apache-2.0
//
// T-UI-084: the application access of users (ADR-0010 C-276, docs/15 §9.10): the "Access" column,
// editing "All applications / Selected" with applications and groups (a PATCH with app_access, the
// sessions end like a role change), creating a listed user, administrators always all (no editor),
// and group names as text.
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../../test/apiStub';
import { untrusted } from '../../../api/untrusted';
import { findInjectedMarkup, XSS_PAYLOADS } from '../../../components/testing/xssPayloads';
import { appBody, userBody } from '../testing/fixtures';
import { adminApp, ME_ID } from '../testing/renderAdmin';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'SEC-50' };

const FIND = { timeout: 5000 };
const LIST = 'GET /api/v1/admin/users';
const U2 = '7f000000-0000-4000-8000-000000000002';
const U3 = '7f000000-0000-4000-8000-000000000003';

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
  stub.on(LIST, () =>
    envelope([
      userBody(ME_ID, { username: untrusted('me-admin'), roles: ['admin'] }),
      userBody(U2, {
        username: untrusted('kim'),
        roles: ['viewer'],
        app_access: { scope: 'listed', apps: [1, 2], groups: [untrusted('payments')] },
      }),
      userBody(U3, { username: untrusted('lee'), roles: ['operator'] }),
    ]),
  );
  stub.on('GET /api/v1/apps', () =>
    envelope([
      appBody(1, { name: untrusted('orders') }),
      appBody(2, { name: untrusted('billing'), group: untrusted('payments') }),
      appBody(3, { name: untrusted('ledger'), group: untrusted('finance') }),
    ]),
  );
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-084 application access of users (ADR-0010 C-276)', () => {
  it('lists the access: all applications or the number of grants', async () => {
    renderUsers();
    await ready();
    expect(within(row(U3)).getByTestId('admin-user-access-cell')).toHaveTextContent(
      'All applications',
    );
    expect(within(row(U2)).getByTestId('admin-user-access-cell')).toHaveTextContent(
      '2 applications, 1 group',
    );
    expect(within(row(ME_ID)).getByTestId('admin-user-access-cell')).toHaveTextContent(
      'All applications',
    );
  });

  it('changes a user to selected applications and groups after a confirmation', async () => {
    stub.on('PATCH /api/v1/admin/users/' + U3, () => envelope(userBody(U3)));
    renderUsers();
    await ready();
    fireEvent.click(within(menuOf(U3)).getByTestId('admin-user-access-edit'));
    const dialog = await screen.findByTestId('admin-confirm');
    const ok = within(dialog).getByTestId('admin-confirm-ok');
    expect(ok).toBeDisabled();
    expect(dialog).toHaveTextContent('sessions end');
    fireEvent.click(within(dialog).getByTestId('admin-user-access-listed'));
    expect(
      await within(dialog).findByTestId('admin-user-access-none', {}, FIND),
    ).toBeInTheDocument();
    fireEvent.click(await within(dialog).findByTestId('admin-user-access-app-3', {}, FIND));
    fireEvent.click(within(dialog).getByLabelText('payments'));
    expect(within(dialog).queryByTestId('admin-user-access-none')).toBeNull();
    expect(ok).toBeEnabled();
    fireEvent.click(ok);
    await waitFor(() => {
      expect(stub.calls('PATCH /api/v1/admin/users/' + U3)).toHaveLength(1);
    }, FIND);
    expect(stub.calls('PATCH /api/v1/admin/users/' + U3)[0]?.body).toEqual({
      app_access: { scope: 'listed', apps: [3], groups: ['payments'] },
    });
  });

  it('back to all applications sends scope all without grants', async () => {
    stub.on('PATCH /api/v1/admin/users/' + U2, () => envelope(userBody(U2)));
    renderUsers();
    await ready();
    fireEvent.click(within(menuOf(U2)).getByTestId('admin-user-access-edit'));
    const dialog = await screen.findByTestId('admin-confirm');
    expect(await within(dialog).findByTestId('admin-user-access-app-1', {}, FIND)).toBeChecked();
    fireEvent.click(within(dialog).getByTestId('admin-user-access-all'));
    fireEvent.click(within(dialog).getByTestId('admin-confirm-ok'));
    await waitFor(() => {
      expect(stub.calls('PATCH /api/v1/admin/users/' + U2)[0]?.body).toEqual({
        app_access: { scope: 'all' },
      });
    }, FIND);
  });

  it('never restricts an administrator: the menu item is disabled', async () => {
    renderUsers();
    await ready();
    expect(within(menuOf(ME_ID)).getByTestId('admin-user-access-edit')).toBeDisabled();
  });

  it('creates a listed user with its groups; an administrator is created with all', async () => {
    stub.on('POST /api/v1/admin/users', () => envelope({ user: userBody(U2) }, {}, 201));
    renderUsers();
    await ready();
    fireEvent.click(screen.getByTestId('admin-user-new'));
    let dialog = await screen.findByTestId('admin-confirm');
    fireEvent.change(within(dialog).getByTestId('admin-user-field-username'), {
      target: { value: 'park' },
    });
    fireEvent.click(within(dialog).getByTestId('admin-user-access-listed'));
    fireEvent.click(await within(dialog).findByLabelText('finance', {}, FIND));
    fireEvent.click(within(dialog).getByTestId('admin-confirm-ok'));
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/admin/users')).toHaveLength(1);
    }, FIND);
    expect(stub.calls('POST /api/v1/admin/users')[0]?.body).toEqual({
      username: 'park',
      roles: ['viewer'],
      must_change_password: true,
      app_access: { scope: 'listed', apps: [], groups: ['finance'] },
    });

    fireEvent.click(screen.getByTestId('admin-user-new'));
    dialog = await screen.findByTestId('admin-confirm');
    fireEvent.change(within(dialog).getByTestId('admin-user-field-username'), {
      target: { value: 'boss' },
    });
    fireEvent.click(within(dialog).getByTestId('admin-user-field-role-admin'));
    expect(within(dialog).getByTestId('admin-user-access-admin')).toHaveTextContent(
      'Administrators always see all applications',
    );
    fireEvent.click(within(dialog).getByTestId('admin-confirm-ok'));
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/admin/users')).toHaveLength(2);
    }, FIND);
    expect(stub.calls('POST /api/v1/admin/users')[1]?.body).toEqual({
      username: 'boss',
      roles: ['admin'],
      must_change_password: true,
    });
  });

  it('renders group and application names as text', async () => {
    stub.on('GET /api/v1/apps', () =>
      envelope(
        XSS_PAYLOADS.map((payload, index) =>
          appBody(index + 10, { name: untrusted(payload), group: untrusted(payload) }),
        ),
      ),
    );
    renderUsers();
    await ready();
    fireEvent.click(within(menuOf(U3)).getByTestId('admin-user-access-edit'));
    const dialog = await screen.findByTestId('admin-confirm');
    fireEvent.click(within(dialog).getByTestId('admin-user-access-listed'));
    await within(dialog).findByTestId('admin-user-access-app-10', {}, FIND);
    expect(findInjectedMarkup(dialog)).toEqual([]);
  });
});
