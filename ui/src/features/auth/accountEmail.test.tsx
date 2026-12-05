// SPDX-License-Identifier: Apache-2.0
//
// T-UI-098d: the account page's "Teams" and "E-mail address" (docs/15 §9.11, ADR-0010 C-284 (3),
// (4)): the user's own teams from GET /teams (`mine`), the stored address in the field, a change
// sent with the current password, a wrong password shown in place, the form check before the call
// and an empty address that removes it.
import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../test/renderApp';
import enAuth from '../../locales/en/auth.json';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'SEC-95' };

const FIND = { timeout: 5000 };
let stub: ApiStub;

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  signedIn(stub);
  stub.on('GET /api/v1/auth/sessions', () => envelope([]));
  stub.on('GET /api/v1/teams', () =>
    envelope([
      {
        id: 'a0000000-0000-4000-8000-000000000001',
        name: 'Payments',
        description: null,
        member_count: 3,
        mine: true,
        app_ids: [1],
      },
      {
        id: 'b0000000-0000-4000-8000-000000000002',
        name: 'Platform',
        description: null,
        member_count: 2,
        mine: false,
        app_ids: [],
      },
    ]),
  );
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-098d account teams and e-mail address (ADR-0010 C-284)', () => {
  it('lists only the teams the user belongs to', async () => {
    stub.on('GET /api/v1/account/email', () => envelope({ email: null }));
    renderApp('/account');
    const teams = await screen.findByTestId('account-teams', {}, FIND);
    expect(
      within(teams)
        .getAllByTestId('account-team')
        .map((li) => li.textContent),
    ).toEqual(['Payments']);
  });

  it('changes the address with the current password and shows a wrong password in place', async () => {
    const user = userEvent.setup();
    stub.on('GET /api/v1/account/email', () => envelope({ email: 'old@example.com' }));
    let attempts = 0;
    stub.on('PUT /api/v1/account/email', () => {
      attempts += 1;
      return attempts === 1
        ? errorBody(422, 'password_policy', {
            details: [{ field: 'current', reason: 'incorrect' }],
          })
        : envelope({ email: 'new@example.com' });
    });
    renderApp('/account');
    const form = await screen.findByTestId('account-email', {}, FIND);
    const address = within(form).getByTestId('account-email-address');
    await waitFor(() => {
      expect(address).toHaveValue('old@example.com');
    }, FIND);

    // The form check runs before any call.
    await user.clear(address);
    await user.type(address, 'new@');
    await user.click(within(form).getByTestId('account-email-submit'));
    expect(await within(form).findByTestId('account-email-error')).toHaveTextContent(
      enAuth.account.email.error.invalid,
    );
    expect(stub.calls('PUT /api/v1/account/email')).toHaveLength(0);

    await user.clear(address);
    await user.type(address, 'new@example.com');
    await user.click(within(form).getByTestId('account-email-submit'));
    expect(await within(form).findByTestId('account-email-error')).toHaveTextContent(
      enAuth.account.email.error.required,
    );

    await user.type(within(form).getByTestId('account-email-current'), 'wrong');
    await user.click(within(form).getByTestId('account-email-submit'));
    await waitFor(() => {
      expect(within(form).getByTestId('account-email-error')).toHaveTextContent(
        enAuth.account.email.error.currentIncorrect,
      );
    }, FIND);

    await user.type(within(form).getByTestId('account-email-current'), '-right');
    await user.click(within(form).getByTestId('account-email-submit'));
    expect(await within(form).findByTestId('account-email-success', {}, FIND)).toHaveTextContent(
      enAuth.account.email.saved,
    );
    const calls = stub.calls('PUT /api/v1/account/email');
    expect(calls[1]?.body).toEqual({ current: 'wrong-right', email: 'new@example.com' });
    expect(within(form).getByTestId('account-email-current')).toHaveValue('');
  });

  it('removes the address when the field is empty', async () => {
    const user = userEvent.setup();
    stub.on('GET /api/v1/account/email', () => envelope({ email: 'old@example.com' }));
    stub.on('PUT /api/v1/account/email', () => envelope({ email: null }));
    renderApp('/account');
    const form = await screen.findByTestId('account-email', {}, FIND);
    const address = within(form).getByTestId('account-email-address');
    await waitFor(() => {
      expect(address).toHaveValue('old@example.com');
    }, FIND);
    await user.clear(address);
    await user.type(within(form).getByTestId('account-email-current'), 'secret-pass');
    await user.click(within(form).getByTestId('account-email-submit'));
    expect(await within(form).findByTestId('account-email-success', {}, FIND)).toHaveTextContent(
      enAuth.account.email.cleared,
    );
    expect(stub.calls('PUT /api/v1/account/email')[0]?.body).toEqual({
      current: 'secret-pass',
      email: '',
    });
  });
});
