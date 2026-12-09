// SPDX-License-Identifier: Apache-2.0
//
// T-UI-080b: the notification routing screen `/alerts/routing` (docs/15 §9.9, ADR-0010 C-274): the
// ordered policy list (order, conditions, channels by name, continue, grouping, renotify), move
// up and down as one reorder request with every id, the policy editor's client checks and its
// request, delete after a confirmation, the inhibition tab with the recommended rule in one step,
// viewers read-only, and entered names rendered as text (T-UI-005).
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { ReactNode } from 'react';
import { I18nextProvider } from 'react-i18next';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import {
  envelope,
  installApiStub,
  noContent,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import type { AlertInhibition, AlertPolicy } from '../../../api/alertRouting';
import type { AlertChannel } from '../../../api/alerts';
import { untrusted } from '../../../api/untrusted';
import { installDomStubs } from '../../../components/testing/dom';
import { findInjectedMarkup, XSS_PAYLOADS } from '../../../components/testing/xssPayloads';
import { createI18n } from '../../../i18n';
import { useAuthStore, type Role } from '../../../state/authStore';

import { AlertRoutingPage } from './AlertRoutingPage';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-S17' };
export const REQ_XSS = { type: 'req', description: 'SEC-61' };

const FIND = { timeout: 5000 };
const POLICIES = 'GET /api/v1/alerts/routing/policies';
const INHIBITIONS = 'GET /api/v1/alerts/routing/inhibitions';

let stub: ApiStub;
let policies: AlertPolicy[];
let inhibitions: AlertInhibition[];

function channel(id: string, name: string): AlertChannel {
  return {
    channel_id: id,
    type: 'webhook',
    name: untrusted(name),
    target_masked: 'https://hooks.example.com/****',
    allow_http: false,
    enabled: true,
    signing_enabled: true,
    status: 'ok',
    consecutive_failures: 0,
    last_success_at: null,
    last_failure_at: null,
    created_at: '2026-11-01T00:00:00.000Z',
    updated_at: '2026-11-01T00:00:00.000Z',
    settings: null,
    warnings: [],
  };
}

function policy(id: string, position: number, overrides: Partial<AlertPolicy> = {}): AlertPolicy {
  return {
    policy_id: id,
    position,
    name: untrusted(`policy ${id}`),
    enabled: true,
    matchers: [{ label: untrusted('team'), op: '=', value: untrusted('payments'), values: null }],
    channels: ['c-1'],
    teams: [],
    users: [],
    continue: false,
    group_by: null,
    renotify_interval: null,
    renotify_max: 0,
    escalation: [],
    version: 1,
    created_at: '2026-12-01T00:00:00.000Z',
    updated_at: '2026-12-01T00:00:00.000Z',
    updated_by_name: null,
    ...overrides,
  };
}

function renderPage(role: Role) {
  useAuthStore.setState({ status: 'authenticated', role, permissions: [] });
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const i18n = createI18n('en');
  const wrapper = ({ children }: { readonly children: ReactNode }) => (
    <QueryClientProvider client={queryClient}>
      <I18nextProvider i18n={i18n}>{children}</I18nextProvider>
    </QueryClientProvider>
  );
  return render(<AlertRoutingPage />, { wrapper });
}

function row(tableId: string, key: string): HTMLElement {
  const element = document.querySelector<HTMLElement>(
    `[data-table-id="${tableId}"] [data-row-key="${key}"]`,
  );
  if (element === null) {
    throw new Error(`no row ${key}`);
  }
  return element;
}

beforeEach(() => {
  installDomStubs();
  stub = installApiStub();
  policies = [
    policy('p-1', 0),
    policy('p-2', 1, {
      matchers: [],
      continue: true,
      group_by: ['team'],
      renotify_interval: '10m',
      channels: ['c-2', 'gone'],
    }),
  ];
  inhibitions = [];
  stub.on(POLICIES, () => envelope(policies));
  stub.on(INHIBITIONS, () => envelope(inhibitions));
  stub.on('GET /api/v1/alerts/channels', () =>
    envelope([channel('c-1', 'payments on-call'), channel('c-2', 'ops')]),
  );
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-080b notification policies (docs/15 §9.9)', () => {
  it('lists the policies in evaluation order with conditions, channel names, continue, grouping and renotify', async () => {
    renderPage('operator');
    await screen.findByTestId('routing-policies', {}, FIND);
    await waitFor(() => {
      expect(row('alert-routing-policies', 'p-2')).toBeInTheDocument();
    }, FIND);
    const first = row('alert-routing-policies', 'p-1');
    expect(first.querySelector('[data-column="order"]')).toHaveTextContent('1');
    expect(first.querySelector('[data-column="matchers"]')).toHaveTextContent('team=payments');
    expect(first.querySelector('[data-column="channels"]')).toHaveTextContent('payments on-call');
    expect(first.querySelector('[data-column="group_by"]')).toHaveTextContent('app, env, severity');
    expect(first.querySelector('[data-column="renotify"]')).toHaveTextContent("Rule's interval");
    const second = row('alert-routing-policies', 'p-2');
    expect(second.querySelector('[data-column="matchers"]')).toHaveTextContent(
      'Every notification',
    );
    expect(second.querySelector('[data-column="channels"]')).toHaveTextContent('ops');
    expect(second.querySelector('[data-column="channels"]')).toHaveTextContent('Deleted channel');
    expect(second.querySelector('[data-column="continue"]')).toHaveTextContent('Continues');
    expect(second.querySelector('[data-column="renotify"]')).toHaveTextContent('10m');
    expect(screen.getByTestId('routing-policy-count')).toHaveTextContent('2 of 100 policies');
  });

  it('moves a policy down with one reorder request naming every policy', async () => {
    stub.on('PUT /api/v1/alerts/routing/policies/order', (request) => {
      const ids = (request.body as { policy_ids: string[] }).policy_ids;
      policies = ids.map((id, i) => ({
        ...(policies.find((p) => p.policy_id === id) ?? policy(id, i)),
        position: i,
      }));
      return envelope(policies);
    });
    renderPage('operator');
    await waitFor(() => {
      expect(row('alert-routing-policies', 'p-1')).toBeInTheDocument();
    }, FIND);
    const down = within(row('alert-routing-policies', 'p-1')).getByTestId('routing-policy-down');
    expect(
      within(row('alert-routing-policies', 'p-1')).getByTestId('routing-policy-up'),
    ).toBeDisabled();
    fireEvent.click(down);
    await waitFor(() => {
      expect(stub.calls('PUT /api/v1/alerts/routing/policies/order')).toHaveLength(1);
    }, FIND);
    expect(stub.calls('PUT /api/v1/alerts/routing/policies/order')[0]?.body).toEqual({
      policy_ids: ['p-2', 'p-1'],
    });
    await waitFor(() => {
      expect(
        row('alert-routing-policies', 'p-1').querySelector('[data-column="order"]'),
      ).toHaveTextContent('2');
    }, FIND);
  });

  it('the editor checks the fields before sending and posts the policy', async () => {
    stub.on('POST /api/v1/alerts/routing/policies', () => envelope(policy('p-3', 2), {}, 201));
    renderPage('operator');
    await waitFor(() => {
      expect(row('alert-routing-policies', 'p-1')).toBeInTheDocument();
    }, FIND);
    fireEvent.click(screen.getByTestId('routing-new'));
    const editor = await screen.findByTestId('routing-policy-editor', {}, FIND);
    fireEvent.change(within(editor).getByTestId('routing-matcher-matchers-0-label'), {
      target: { value: 'Team' },
    });
    fireEvent.click(within(editor).getByTestId('routing-policy-save'));
    expect(await within(editor).findByTestId('routing-error-name')).toHaveTextContent('Required.');
    expect(within(editor).getByTestId('routing-error-matchers[0].label')).toBeInTheDocument();
    expect(stub.calls('POST /api/v1/alerts/routing/policies')).toHaveLength(0);

    fireEvent.change(within(editor).getByTestId('routing-policy-name'), {
      target: { value: 'payments' },
    });
    fireEvent.change(within(editor).getByTestId('routing-matcher-matchers-0-label'), {
      target: { value: 'team' },
    });
    fireEvent.change(within(editor).getByTestId('routing-matcher-matchers-0-op'), {
      target: { value: 'glob' },
    });
    fireEvent.change(within(editor).getByTestId('routing-matcher-matchers-0-value'), {
      target: { value: 'pay*' },
    });
    fireEvent.click(within(editor).getByTestId('routing-policy-channel-c-1'));
    fireEvent.click(within(editor).getByTestId('routing-policy-continue'));
    fireEvent.change(within(editor).getByTestId('routing-policy-renotify'), {
      target: { value: '15m' },
    });
    fireEvent.click(within(editor).getByTestId('routing-policy-save'));
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/alerts/routing/policies')).toHaveLength(1);
    }, FIND);
    expect(stub.calls('POST /api/v1/alerts/routing/policies')[0]?.body).toEqual({
      name: 'payments',
      enabled: true,
      matchers: [{ label: 'team', op: 'glob', value: 'pay*' }],
      channels: ['c-1'],
      teams: [],
      users: [],
      continue: true,
      renotify_interval: '15m',
      // No renotification limit and no escalation steps (ADR-0010 C-285 (3)).
      renotify_max: 0,
      escalation: [],
    });
    await waitFor(() => {
      expect(screen.queryByTestId('routing-policy-editor')).not.toBeInTheDocument();
    }, FIND);
  });

  it('T-UI-099d the editor adds teams and people as targets and the list names them', async () => {
    stub.on('GET /api/v1/alerts/routing/recipients', () =>
      envelope({
        teams: [
          {
            team_id: 't-1',
            name: untrusted('payments team'),
            members: 3,
            channels: [],
            member_email: true,
          },
          {
            team_id: 't-2',
            name: untrusted('quiet'),
            members: 0,
            channels: [],
            member_email: false,
          },
        ],
        users: [
          { id: 'u-1', name: untrusted('kim'), has_email: true },
          { id: 'u-2', name: untrusted('lee'), has_email: false },
        ],
      }),
    );
    policies = [policy('p-1', 0, { teams: ['t-1', 'gone'], users: ['u-2'] })];
    stub.on('PUT /api/v1/alerts/routing/policies/p-1', () => envelope(policies[0]));
    renderPage('operator');
    await waitFor(() => {
      expect(row('alert-routing-policies', 'p-1')).toBeInTheDocument();
    }, FIND);
    const cell = row('alert-routing-policies', 'p-1').querySelector('[data-column="channels"]');
    await waitFor(() => {
      expect(cell).toHaveTextContent('payments team');
    }, FIND);
    expect(cell).toHaveTextContent('lee');

    fireEvent.click(
      within(row('alert-routing-policies', 'p-1')).getByTestId('routing-policy-edit'),
    );
    const editor = await screen.findByTestId('routing-policy-editor', {}, FIND);
    const chips = within(editor).getAllByTestId('routing-policy-team');
    expect(chips.map((c) => c.getAttribute('data-team-id'))).toEqual(['t-1', 'gone']);
    expect(chips[1]).toHaveTextContent('no longer exists');
    expect(within(editor).getByTestId('routing-policy-user')).toHaveTextContent(
      'no e-mail address',
    );
    // Remove the team that is gone, add a person from the directory.
    fireEvent.click(within(chips[1] as HTMLElement).getByRole('button'));
    const user = userEvent.setup();
    await user.click(
      within(within(editor).getByTestId('routing-policy-add-user')).getByRole('combobox'),
    );
    const kim = await waitFor(() => {
      const option = [...document.querySelectorAll<HTMLElement>('.ant-select-item-option')].find(
        (node) => node.textContent === 'kim',
      );
      if (option === undefined) {
        throw new Error('kim not listed');
      }
      return option;
    }, FIND);
    await user.click(kim);
    fireEvent.click(within(editor).getByTestId('routing-policy-save'));
    await waitFor(() => {
      expect(stub.calls('PUT /api/v1/alerts/routing/policies/p-1')).toHaveLength(1);
    }, FIND);
    const body = stub.calls('PUT /api/v1/alerts/routing/policies/p-1')[0]?.body as {
      teams: string[];
      users: string[];
    };
    expect(body.teams).toEqual(['t-1']);
    expect(body.users).toEqual(['u-2', 'u-1']);
  });

  it('deletes a policy after the confirmation', async () => {
    stub.on('DELETE /api/v1/alerts/routing/policies/p-2', () => noContent());
    renderPage('admin');
    await waitFor(() => {
      expect(row('alert-routing-policies', 'p-2')).toBeInTheDocument();
    }, FIND);
    fireEvent.click(within(row('alert-routing-policies', 'p-2')).getByTestId('row-actions-more'));
    fireEvent.click(
      within(screen.getByTestId('row-actions-menu')).getByTestId('routing-policy-delete'),
    );
    fireEvent.click(await screen.findByTestId('routing-policy-confirm-ok', {}, FIND));
    await waitFor(() => {
      expect(stub.calls('DELETE /api/v1/alerts/routing/policies/p-2')).toHaveLength(1);
    }, FIND);
  });

  it('a viewer sees the policies read-only (no new, move, edit or delete)', async () => {
    renderPage('viewer');
    await waitFor(() => {
      expect(row('alert-routing-policies', 'p-1')).toBeInTheDocument();
    }, FIND);
    expect(screen.getByTestId('alert-routing')).toHaveAttribute('data-editable', 'false');
    expect(screen.getByTestId('routing-read-only')).toBeInTheDocument();
    expect(screen.queryByTestId('routing-new')).not.toBeInTheDocument();
    expect(screen.queryByTestId('routing-policy-down')).not.toBeInTheDocument();
    expect(screen.queryByTestId('row-actions-more')).not.toBeInTheDocument();
  });

  it('renders entered names and condition values as text (T-UI-005)', async () => {
    policies = XSS_PAYLOADS.slice(0, 3).map((payload, i) =>
      policy(`x-${String(i)}`, i, {
        name: untrusted(payload),
        matchers: [{ label: untrusted('team'), op: '=', value: untrusted(payload), values: null }],
      }),
    );
    renderPage('operator');
    await waitFor(() => {
      expect(row('alert-routing-policies', 'x-0')).toBeInTheDocument();
    }, FIND);
    expect(findInjectedMarkup(screen.getByTestId('alert-routing'))).toEqual([]);
  });
});

describe('T-UI-080b inhibition rules (docs/15 §9.9)', () => {
  it('adds the recommended rule in one step, then the button says it exists', async () => {
    stub.on('POST /api/v1/alerts/routing/inhibitions', (request) => {
      const body = request.body as { name: string };
      inhibitions = [
        {
          inhibition_id: 'i-1',
          name: untrusted(body.name),
          enabled: true,
          source: [
            {
              label: untrusted('metric'),
              op: '=',
              value: untrusted('instance_state'),
              values: null,
            },
          ],
          target: [
            {
              label: untrusted('metric'),
              op: '!=',
              value: untrusted('instance_state'),
              values: null,
            },
          ],
          equal: ['app', 'env', 'instance'],
          version: 1,
          created_at: null,
          updated_at: null,
          updated_by_name: null,
        },
      ];
      return envelope(inhibitions[0], {}, 201);
    });
    renderPage('operator');
    await screen.findByTestId('routing-tabs', {}, FIND);
    fireEvent.click(screen.getByTestId('routing-tab-inhibitions'));
    fireEvent.click(await screen.findByTestId('routing-inhibition-recommended-empty', {}, FIND));
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/alerts/routing/inhibitions')).toHaveLength(1);
    }, FIND);
    expect(stub.calls('POST /api/v1/alerts/routing/inhibitions')[0]?.body).toEqual({
      name: 'Instance down holds the other alerts of the instance',
      enabled: true,
      source: [{ label: 'metric', op: '=', value: 'instance_state' }],
      target: [{ label: 'metric', op: '!=', value: 'instance_state' }],
      equal: ['app', 'env', 'instance'],
    });
    await waitFor(() => {
      expect(row('alert-routing-inhibitions', 'i-1')).toBeInTheDocument();
    }, FIND);
    expect(
      row('alert-routing-inhibitions', 'i-1').querySelector('[data-column="equal"]'),
    ).toHaveTextContent('app, env, instance');
    expect(screen.getByTestId('routing-inhibition-recommended')).toBeDisabled();
  });

  it('a viewer sees the inhibition rules without the recommended button', async () => {
    renderPage('viewer');
    await screen.findByTestId('routing-tabs', {}, FIND);
    fireEvent.click(screen.getByTestId('routing-tab-inhibitions'));
    expect(await screen.findByTestId('routing-inhibitions-empty', {}, FIND)).toBeInTheDocument();
    expect(screen.queryByTestId('routing-inhibition-recommended')).not.toBeInTheDocument();
    expect(screen.queryByTestId('routing-inhibition-recommended-empty')).not.toBeInTheDocument();
  });
});
