// SPDX-License-Identifier: Apache-2.0
//
// T-UI-099b: "My notifications" of the account page (docs/15 §9.11, ADR-0010 C-284 (6)): the
// stored subscriptions, the notes for a missing SMTP server and a missing address, an entry that is
// no longer accessible, adding "my teams' services", removing an entry, the PUT of the whole list,
// an incomplete entry, and group names rendered as text (T-UI-005).
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import type { ReactNode } from 'react';
import { I18nextProvider } from 'react-i18next';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../test/apiStub';
import type { AlertSubscriptions } from '../../api/alertAudience';
import { untrusted } from '../../api/untrusted';
import { installDomStubs } from '../../components/testing/dom';
import { findInjectedMarkup, XSS_PAYLOADS } from '../../components/testing/xssPayloads';
import { createI18n } from '../../i18n';

import { groupsOf, MyNotifications } from './MyNotifications';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-S27' };
export const REQ_SEC = { type: 'req', description: 'SEC-96' };

const FIND = { timeout: 5000 };
const PATH = '/api/v1/account/notifications';
const XSS_GROUP = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';

let stub: ApiStub;
let stored: AlertSubscriptions;

function mine(overrides: Partial<AlertSubscriptions> = {}): AlertSubscriptions {
  return {
    subscriptions: [
      {
        kind: 'app',
        app_id: 7,
        app_group: null,
        min_severity: 'critical',
        include_resolved: true,
        accessible: true,
      },
      {
        kind: 'group',
        app_id: null,
        app_group: untrusted(XSS_GROUP),
        min_severity: 'warn',
        include_resolved: false,
        accessible: false,
      },
    ],
    smtp_configured: true,
    has_email: true,
    team_ids: ['t-1'],
    ...overrides,
  };
}

function app(id: number, name: string, group: string | null) {
  return {
    app_id: id,
    name: untrusted(name),
    env: untrusted('prod'),
    group: group === null ? null : untrusted(group),
    apdex_t_ms: 500,
    app_packages: [],
    created_at: '2026-11-01T00:00:00.000Z',
    instances_total: 1,
    instances_up: 1,
    kinds: null,
    last_seen_at: null,
    recommended_rules_applied: true,
    registered_from_app_id: null,
    registration_policy: 'auto',
    registration_policy_inherited: true,
    slow_threshold_ms: 3000,
    tokens_active: 1,
  };
}

function renderCard() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const wrapper = ({ children }: { readonly children: ReactNode }) => (
    <QueryClientProvider client={queryClient}>
      <I18nextProvider i18n={createI18n('en')}>{children}</I18nextProvider>
    </QueryClientProvider>
  );
  return render(<MyNotifications />, { wrapper });
}

beforeEach(() => {
  installDomStubs();
  stub = installApiStub();
  stored = mine();
  stub.on(`GET ${PATH}`, () => envelope(stored));
  stub.on('GET /api/v1/apps', () =>
    envelope([app(7, 'shop', 'payments'), app(8, 'billing', 'payments'), app(9, 'web', null)]),
  );
  stub.on('GET /api/v1/teams', () =>
    envelope([
      {
        id: 't-1',
        name: untrusted('payments team'),
        description: null,
        member_count: 3,
        mine: true,
        app_ids: [7],
      },
    ]),
  );
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-099b My notifications (docs/15 §9.11)', () => {
  it('lists the stored subscriptions, flags the inaccessible one and renders names as text', async () => {
    renderCard();
    const card = await screen.findByTestId('my-notifications', {}, FIND);
    const rows = await within(card).findAllByTestId('my-notifications-row', {}, FIND);
    expect(rows).toHaveLength(2);
    expect(rows[0]).toHaveAttribute('data-kind', 'app');
    expect(rows[1]).toHaveAttribute('data-accessible', 'false');
    expect(
      within(rows[1] as HTMLElement).getByTestId('my-notifications-inaccessible'),
    ).toBeVisible();
    expect(screen.queryByTestId('my-notifications-no-smtp')).toBeNull();
    expect(screen.queryByTestId('my-notifications-no-email')).toBeNull();
    expect(findInjectedMarkup(card)).toEqual([]);
    expect(screen.getByTestId('my-notifications-save')).toBeDisabled();
  });

  it('says when the server cannot send mail and when the user has no address', async () => {
    stored = mine({ smtp_configured: false, has_email: false, subscriptions: [] });
    renderCard();
    expect(await screen.findByTestId('my-notifications-no-smtp', {}, FIND)).toHaveTextContent(
      'no SMTP server',
    );
    expect(screen.getByTestId('my-notifications-no-email')).toHaveTextContent('no e-mail address');
    expect(screen.getByTestId('my-notifications-empty')).toBeInTheDocument();
  });

  it('adds "my teams\' services", removes an entry and saves the whole list', async () => {
    stub.on(`PUT ${PATH}`, (request) => {
      const body = request.body as { subscriptions: { kind: string }[] };
      stored = mine({
        subscriptions: body.subscriptions.map((s) => ({
          kind: s.kind as 'app' | 'group' | 'my_teams',
          app_id: s.kind === 'app' ? 7 : null,
          app_group: null,
          min_severity: 'warn',
          include_resolved: true,
          accessible: true,
        })),
      });
      return envelope(stored);
    });
    renderCard();
    const rows = await screen.findAllByTestId('my-notifications-row', {}, FIND);
    fireEvent.click(within(rows[1] as HTMLElement).getByTestId('my-notifications-remove'));
    fireEvent.click(screen.getByTestId('my-notifications-add'));
    const added = screen.getAllByTestId('my-notifications-row');
    expect(added).toHaveLength(2);
    expect(added[1]).toHaveAttribute('data-kind', 'my_teams');
    expect(added[1]).toHaveTextContent('payments team');
    fireEvent.click(screen.getByTestId('my-notifications-save'));
    await waitFor(() => {
      expect(stub.calls(`PUT ${PATH}`)).toHaveLength(1);
    }, FIND);
    expect(stub.calls(`PUT ${PATH}`)[0]?.body).toEqual({
      subscriptions: [
        { kind: 'app', app_id: 7, min_severity: 'critical', include_resolved: true },
        { kind: 'my_teams', min_severity: 'warn', include_resolved: true },
      ],
    });
    expect(await screen.findByTestId('my-notifications-saved', {}, FIND)).toBeInTheDocument();
  });

  it('a new entry without a chosen application cannot be saved', async () => {
    stored = mine({
      subscriptions: [
        {
          kind: 'my_teams',
          app_id: null,
          app_group: null,
          min_severity: 'warn',
          include_resolved: true,
          accessible: true,
        },
      ],
    });
    renderCard();
    await screen.findAllByTestId('my-notifications-row', {}, FIND);
    // A new entry starts as an application when "my teams" is taken.
    fireEvent.click(screen.getByTestId('my-notifications-add'));
    const rows = screen.getAllByTestId('my-notifications-row');
    expect(rows[1]).toHaveAttribute('data-kind', 'app');
    expect(screen.getByTestId('my-notifications-save')).toBeDisabled();
  });

  it('offers each application group of the visible applications once', () => {
    expect(
      groupsOf([app(7, 'shop', 'payments'), app(8, 'billing', 'payments'), app(9, 'web', null)]),
    ).toEqual(['payments']);
  });
});
