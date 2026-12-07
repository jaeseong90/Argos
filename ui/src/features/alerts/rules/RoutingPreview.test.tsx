// SPDX-License-Identifier: Apache-2.0
//
// T-UI-080c: the rule editor's routing preview and labels (docs/15 §9.9, ADR-0010 C-274 (1), (4),
// (5)): a valid rule is sent to POST /alerts/routing/preview after the debounce, the answer lists
// per severity the matched policies, the channels by name with their source and the inhibition
// (held now, rules that can hold it); an invalid rule sends nothing; names render as text. The
// rule labels in the form model (request, client checks, server details) and the `labels.<key>`
// template references.
// T-UI-080d: the alert history shows "Held by <rule>" for a transition whose notification an
// inhibition rule held.
import { render, screen, waitFor, within } from '@testing-library/react';
import { I18nextProvider } from 'react-i18next';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../../test/apiStub';
import type { AlertRoutingPreviewResult } from '../../../api/alertRouting';
import type { AlertEvent } from '../../../api/alerts';
import { untrusted } from '../../../api/untrusted';
import { installDomStubs } from '../../../components/testing/dom';
import { findInjectedMarkup, XSS_PAYLOADS } from '../../../components/testing/xssPayloads';
import { createI18n } from '../../../i18n';
import { createFormatter } from '../../../i18n/format';
import { eventColumns } from '../history/eventColumns';

import { forbiddenReferences } from './messageTemplate';
import { RoutingPreview } from './RoutingPreview';
import { emptyForm, errorOfReason, fieldOfDetail, toRequest, validateForm } from './ruleForm';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-S17' };
export const REQ_TEMPLATE = { type: 'req', description: 'SEC-39' };

const FIND = { timeout: 5000 };
const ROUTE = 'POST /api/v1/alerts/routing/preview';

let stub: ApiStub;

function result(overrides: Partial<AlertRoutingPreviewResult> = {}): AlertRoutingPreviewResult {
  return {
    severity: 'warn',
    labels: { app: untrusted('shop'), team: untrusted('payments') },
    matched_policies: [
      { policy_id: 'p-1', name: untrusted('payments team'), position: 0, continue: true },
    ],
    channels: [
      { channel_id: 'c-1', source: 'rule', policy_id: null, team_id: null },
      { channel_id: 'c-2', source: 'policy', policy_id: 'p-1', team_id: null },
    ],
    inhibition_rules: [{ inhibition_id: 'i-1', name: untrusted('instance down') }],
    inhibited_by: null,
    teams: [],
    users: [],
    users_omitted: 0,
    ...overrides,
  };
}

const CHANNELS = [
  { id: 'c-1', name: untrusted('ops'), type: 'webhook' as const, enabled: true },
  { id: 'c-2', name: untrusted('payments on-call'), type: 'slack' as const, enabled: true },
];

function renderPreview(request: Parameters<typeof RoutingPreview>[0]['request']) {
  return render(
    <I18nextProvider i18n={createI18n('en')}>
      <MemoryRouter>
        <RoutingPreview request={request} channels={CHANNELS} />
      </MemoryRouter>
    </I18nextProvider>,
  );
}

function rule() {
  const form = { ...emptyForm(1), name: 'p95', warn: '5', critical: '10' };
  return toRequest({ ...form, labels: [{ key: 'team', value: 'payments' }] });
}

beforeEach(() => {
  installDomStubs();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-080c routing preview of the rule editor', () => {
  it('sends the rule and shows per severity the policies, the channels with their source and the inhibition', async () => {
    stub.on(ROUTE, () =>
      envelope({
        results: [
          result(),
          result({
            severity: 'critical',
            matched_policies: [],
            channels: [],
            inhibited_by: {
              event_id: 'e-1',
              rule_id: 'r-9',
              rule_name: untrusted('instance down'),
              inhibition_id: 'i-1',
              inhibition_name: untrusted('instance down holds'),
            },
          }),
        ],
      }),
    );
    const request = rule();
    renderPreview(request);
    const results = await screen.findAllByTestId('alert-rule-routing-result', {}, FIND);
    expect(results).toHaveLength(2);
    expect(stub.calls(ROUTE)).toHaveLength(1);
    expect(stub.calls(ROUTE)[0]?.body).toEqual({ rule: request });
    expect((stub.calls(ROUTE)[0]?.body as { rule: { labels: unknown } }).rule.labels).toEqual({
      team: 'payments',
    });
    const warn = results[0];
    if (warn === undefined) {
      throw new Error('no result');
    }
    expect(warn).toHaveAttribute('data-severity', 'warn');
    expect(within(warn).getByTestId('alert-rule-routing-policy')).toHaveTextContent(
      'payments team',
    );
    const channels = within(warn).getAllByTestId('alert-rule-routing-channel');
    expect(channels.map((c) => c.getAttribute('data-source'))).toEqual(['rule', 'policy']);
    expect(channels[0]).toHaveTextContent('ops');
    expect(channels[1]).toHaveTextContent('payments on-call');
    expect(within(warn).getByTestId('alert-rule-routing-inhibition')).toHaveTextContent(
      'instance down',
    );
    const critical = results[1];
    if (critical === undefined) {
      throw new Error('no result');
    }
    expect(critical).toHaveAttribute('data-inhibited', 'true');
    expect(within(critical).getByTestId('alert-rule-routing-no-policy')).toBeInTheDocument();
    expect(within(critical).getByTestId('alert-rule-routing-no-channel')).toBeInTheDocument();
    expect(within(critical).getByTestId('alert-rule-routing-held')).toHaveTextContent(
      'Held now by instance down',
    );
  });

  it('a rule that is not valid sends nothing', async () => {
    renderPreview(null);
    expect(screen.getByTestId('alert-rule-routing-waiting')).toBeInTheDocument();
    await new Promise((resolve) => setTimeout(resolve, 700));
    expect(stub.calls(ROUTE)).toHaveLength(0);
  });

  it('renders policy, channel and label values as text (T-UI-005)', async () => {
    const payload = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
    stub.on(ROUTE, () =>
      envelope({
        results: [
          result({
            labels: { team: untrusted(payload) },
            matched_policies: [
              { policy_id: 'p-1', name: untrusted(payload), position: 0, continue: false },
            ],
          }),
        ],
      }),
    );
    renderPreview(rule());
    await screen.findByTestId('alert-rule-routing-result', {}, FIND);
    expect(findInjectedMarkup(screen.getByTestId('alert-rule-routing'))).toEqual([]);
  });
});

describe('T-UI-080c rule labels and label template variables', () => {
  it('sends the labels, checks them like the server and maps the server details', () => {
    const form = { ...emptyForm(1), name: 'r', warn: '5' };
    expect(toRequest(form).labels).toEqual({});
    expect(validateForm({ ...form, labels: [{ key: 'severity', value: 'x' }] }).labels).toBe(
      'labelReserved',
    );
    expect(validateForm({ ...form, labels: [{ key: 'Team', value: 'x' }] }).labels).toBe(
      'labelKey',
    );
    expect(
      validateForm({
        ...form,
        labels: Array.from({ length: 11 }, (_, i) => ({ key: `k${String(i)}`, value: 'v' })),
      }).labels,
    ).toBe('labelsTooMany');
    expect(validateForm({ ...form, labels: [{ key: 'team', value: 'payments' }] }).labels).toBe(
      undefined,
    );
    expect(fieldOfDetail('labels.severity')).toBe('labels');
    expect(fieldOfDetail('labels')).toBe('labels');
    expect(errorOfReason('reserved_key')).toBe('labelReserved');
    expect(errorOfReason('invalid_key')).toBe('labelKey');
  });

  it('labels.<key> is an allowed template reference; other dotted paths stay forbidden', () => {
    expect(forbiddenReferences('{{labels.team}} {{ labels.tier_2 }} {{app}}')).toEqual([]);
    expect(forbiddenReferences('{{labels.Team}} {{app.name}} {{labels.}} {{labels.a.b}}')).toEqual([
      '{{labels.Team}}',
      '{{app.name}}',
      '{{labels.}}',
      '{{labels.a.b}}',
    ]);
  });
});

function event(overrides: Partial<AlertEvent> = {}): AlertEvent {
  return {
    event_id: 'ev-1',
    ts: '2026-12-04T01:00:00.000Z',
    app: { id: 1, name: untrusted('shop') },
    env: untrusted('prod'),
    target: { type: 'app', id: null, name: null },
    rule: { id: 'r-1', name: untrusted('checkout errors'), metric: 'error_rate', unit: 'ratio' },
    severity: 'warn',
    from_state: 'PENDING',
    state: 'FIRING',
    reason: 'condition',
    value: 0.6,
    threshold: 0.5,
    duration_s: null,
    deliveries: [],
    inhibited_by: null,
    acked_by: null,
    acked_at: null,
    note: null,
    deeplink: '/apps/1/dashboard',
    held_by_maintenance: null,
    group: null,
    ack_expires_at: null,
    ...overrides,
  };
}

describe('T-UI-080d alert history: notifications held by an inhibition rule', () => {
  function deliveriesCell(row: AlertEvent): HTMLElement {
    const i18n = createI18n('en');
    const columns = eventColumns({
      t: i18n.t.bind(i18n),
      format: createFormatter('en'),
      channelNames: new Map(),
      timeLink: (_event, time) => time,
      sameDay: true,
    });
    const column = columns.find((c) => c.id === 'deliveries');
    if (column?.render === undefined) {
      throw new Error('no deliveries column');
    }
    const { container } = render(
      <I18nextProvider i18n={i18n}>
        <div data-testid="cell">{column.render(row)}</div>
      </I18nextProvider>,
    );
    return within(container).getByTestId('cell');
  }

  it('shows "Held by <source rule>" instead of "no notification"', () => {
    const cell = deliveriesCell(
      event({
        inhibited_by: {
          event_id: 'src-1',
          rule_id: 'r-9',
          rule_name: untrusted('db errors'),
        },
      }),
    );
    const held = within(cell).getByTestId('alerts-inhibited-by');
    expect(held).toHaveTextContent('Held by');
    expect(held).toHaveTextContent('db errors');
    expect(held).toHaveAttribute('data-source-event-id', 'src-1');
    expect(within(cell).queryByTestId('alerts-deliveries-none')).not.toBeInTheDocument();
  });

  it('a transition that was not held shows its deliveries as before', async () => {
    const cell = deliveriesCell(event());
    await waitFor(() => {
      expect(within(cell).getByTestId('alerts-deliveries-none')).toBeInTheDocument();
    });
    expect(within(cell).queryByTestId('alerts-inhibited-by')).not.toBeInTheDocument();
  });
});

describe('T-UI-099c routing preview: teams and people (ADR-0010 C-284 (5), (6))', () => {
  it('lists the receiving teams with their source and the people with theirs, never an address', async () => {
    stub.on(ROUTE, () =>
      envelope({
        results: [
          result({
            channels: [
              { channel_id: 'c-1', source: 'rule', policy_id: null, team_id: null },
              { channel_id: 'c-2', source: 'team', policy_id: null, team_id: 't-1' },
            ],
            teams: [
              {
                team_id: 't-1',
                name: untrusted('payments'),
                source: 'owner',
                policy_id: null,
                channels: ['c-2'],
                member_email: true,
                members: 4,
              },
            ],
            users: [
              {
                id: 'u-1',
                name: untrusted('kim'),
                source: 'policy',
                policy_id: 'p-1',
                team_id: null,
              },
              {
                id: 'u-2',
                name: untrusted('lee'),
                source: 'team',
                policy_id: null,
                team_id: 't-1',
              },
              {
                id: 'u-3',
                name: untrusted('park'),
                source: 'subscription',
                policy_id: null,
                team_id: null,
              },
            ],
            users_omitted: 2,
          }),
        ],
      }),
    );
    renderPreview(rule());
    const res = await screen.findByTestId('alert-rule-routing-result', {}, FIND);
    const channels = within(res).getAllByTestId('alert-rule-routing-channel');
    expect(channels.map((c) => c.getAttribute('data-source'))).toEqual(['rule', 'team']);
    const team = within(res).getByTestId('alert-rule-routing-team');
    expect(team).toHaveTextContent('payments');
    expect(team).toHaveTextContent('owns the application');
    expect(team).toHaveTextContent('e-mail to 4 members');
    const users = within(res).getAllByTestId('alert-rule-routing-user');
    expect(users.map((u) => u.getAttribute('data-source'))).toEqual([
      'policy',
      'team',
      'subscription',
    ]);
    expect(users[2]).toHaveTextContent('subscription');
    expect(res).toHaveTextContent('and 2 more people');
    expect(res.textContent).not.toContain('@');
  });

  it('says when no team and nobody receives it', async () => {
    stub.on(ROUTE, () => envelope({ results: [result()] }));
    renderPreview(rule());
    const res = await screen.findByTestId('alert-rule-routing-result', {}, FIND);
    expect(within(res).getByTestId('alert-rule-routing-no-team')).toBeInTheDocument();
    expect(within(res).getByTestId('alert-rule-routing-no-user')).toBeInTheDocument();
  });
});

describe('T-UI-099e alert history: deliveries to teams and people (ADR-0010 C-284 (7))', () => {
  it('names the target of each delivery without an address', () => {
    const i18n = createI18n('en');
    const columns = eventColumns({
      t: i18n.t.bind(i18n),
      format: createFormatter('en'),
      channelNames: new Map([['c-1', untrusted('ops')]]),
      teamNames: new Map([['t-1', untrusted('payments')]]),
      selfUserId: 'u-me',
      timeLink: (_event, time) => time,
      sameDay: true,
    });
    const column = columns.find((c) => c.id === 'deliveries');
    if (column?.render === undefined) {
      throw new Error('no deliveries column');
    }
    const delivery = (
      kind: 'channel' | 'team' | 'user',
      channel: string | null,
      target: string,
      user: string | null,
    ) => ({
      channel_id: channel,
      status: 'sent' as const,
      attempts: 1,
      last_error_code: null,
      policy_id: null,
      target_kind: kind,
      target_id: target,
      recipient_user_id: user,
      escalation_step: null,
    });
    const { container } = render(
      <I18nextProvider i18n={i18n}>
        <div data-testid="cell">
          {column.render(
            event({
              deliveries: [
                delivery('channel', 'c-1', 'c-1', null),
                delivery('team', 'c-1', 't-1', null),
                delivery('team', null, 't-1', 'u-2'),
                delivery('user', null, 'u-me', 'u-me'),
                delivery('user', null, 'u-3', 'u-3'),
              ],
            }),
          )}
        </div>
      </I18nextProvider>,
    );
    const items = within(container).getAllByTestId('alerts-delivery');
    expect(items.map((i) => i.getAttribute('data-target-kind'))).toEqual([
      'channel',
      'team',
      'team',
      'user',
      'user',
    ]);
    expect(items[1]).toHaveTextContent('ops');
    expect(items[1]).toHaveTextContent('team payments');
    expect(items[2]).toHaveTextContent('E-mail to a member');
    expect(items[3]).toHaveTextContent('E-mail to you');
    expect(items[4]).toHaveTextContent('E-mail to a person');
    expect(container.textContent).not.toContain('@');
  });
});
