// SPDX-License-Identifier: Apache-2.0
//
// T-UI-099a: the Notifications tab of a team (docs/15 §9.10a, ADR-0010 C-284 (5)): the stored
// settings, the member e-mail hint (members with an address), the SMTP warning, choosing channels
// by name, the severity and resolved switches, one PUT with every field, and channel names
// rendered as text (T-UI-005).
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
import type { TeamNotifications } from '../../../api/alertAudience';
import type { AlertChannel } from '../../../api/alerts';
import { untrusted } from '../../../api/untrusted';
import { installDomStubs } from '../../../components/testing/dom';
import { findInjectedMarkup, XSS_PAYLOADS } from '../../../components/testing/xssPayloads';
import { createI18n } from '../../../i18n';

import { TeamNotificationsTab } from './TeamNotificationsTab';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-S27' };
export const REQ_SEC = { type: 'req', description: 'SEC-96' };

const FIND = { timeout: 5000 };
const PATH = '/api/v1/admin/teams/t-1/notifications';

let stub: ApiStub;
let stored: TeamNotifications;

function channel(id: string, name: string): AlertChannel {
  return {
    channel_id: id,
    type: 'slack',
    name: untrusted(name),
    target_masked: 'https://hooks.slack.com/****',
    allow_http: false,
    enabled: true,
    signing_enabled: false,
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

function settings(overrides: Partial<TeamNotifications> = {}): TeamNotifications {
  return {
    team_id: 't-1',
    team_name: untrusted('payments'),
    channels: [],
    member_email: false,
    min_severity: 'warn',
    include_resolved: true,
    updated_at: null,
    updated_by_name: null,
    members: 3,
    members_with_email: 2,
    smtp_configured: true,
    escalation: [],
    ...overrides,
  };
}

function renderTab() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const wrapper = ({ children }: { readonly children: ReactNode }) => (
    <QueryClientProvider client={queryClient}>
      <I18nextProvider i18n={createI18n('en')}>{children}</I18nextProvider>
    </QueryClientProvider>
  );
  return render(<TeamNotificationsTab teamId="t-1" />, { wrapper });
}

beforeEach(() => {
  installDomStubs();
  stub = installApiStub();
  stored = settings();
  stub.on(`GET ${PATH}`, () => envelope(stored));
  stub.on('GET /api/v1/alerts/channels', () =>
    envelope([channel('c-1', 'payments on-call'), channel('c-2', XSS_PAYLOADS[0] ?? '<b>x</b>')]),
  );
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-099a team notification settings (docs/15 §9.10a)', () => {
  it('shows the stored settings, the member hint and says when the team reaches nobody', async () => {
    renderTab();
    const tab = await screen.findByTestId('admin-team-notifications-tab', {}, FIND);
    expect(screen.getByTestId('team-notifications-member-email')).toHaveAttribute(
      'aria-checked',
      'false',
    );
    expect(screen.getByTestId('team-notifications-member-hint')).toHaveTextContent(
      '2 of 3 members have an e-mail address',
    );
    expect(screen.getByTestId('team-notifications-nobody')).toBeInTheDocument();
    await screen.findByTestId('team-notifications-channel-c-1', {}, FIND);
    expect(tab).toHaveTextContent('payments on-call');
    expect(findInjectedMarkup(tab)).toEqual([]);
    expect(screen.getByTestId('team-notifications-save')).toBeDisabled();
  });

  it('saves channels, member e-mail and resolved notices in one PUT', async () => {
    stub.on(`PUT ${PATH}`, (request) => {
      const body = request.body as {
        channels: string[];
        member_email: boolean;
        min_severity: 'warn' | 'critical';
        include_resolved: boolean;
      };
      stored = settings({
        channels: body.channels,
        member_email: body.member_email,
        min_severity: body.min_severity,
        include_resolved: body.include_resolved,
      });
      return envelope(stored);
    });
    renderTab();
    fireEvent.click(await screen.findByTestId('team-notifications-channel-c-1', {}, FIND));
    fireEvent.click(screen.getByTestId('team-notifications-member-email'));
    fireEvent.click(screen.getByTestId('team-notifications-include-resolved'));
    expect(screen.getByTestId('team-notifications-member-hint')).toHaveTextContent(
      '1 member has no address and gets nothing.',
    );
    fireEvent.click(screen.getByTestId('team-notifications-save'));
    await waitFor(() => {
      expect(stub.calls(`PUT ${PATH}`)).toHaveLength(1);
    }, FIND);
    expect(stub.calls(`PUT ${PATH}`)[0]?.body).toEqual({
      channels: ['c-1'],
      member_email: true,
      min_severity: 'warn',
      include_resolved: false,
      // No escalation steps (ADR-0010 C-285 (3)).
      escalation: [],
    });
    expect(await screen.findByTestId('team-notifications-saved', {}, FIND)).toBeInTheDocument();
    expect(JSON.stringify(stub.requests.map((r) => r.body))).not.toContain('@');
  });

  it('warns that member e-mail sends nothing without an SMTP server', async () => {
    stored = settings({ smtp_configured: false, member_email: true });
    renderTab();
    expect(await screen.findByTestId('team-notifications-no-smtp', {}, FIND)).toHaveTextContent(
      'no SMTP server',
    );
  });

  it('a channel deleted meanwhile answers with its own message', async () => {
    stub.on(`PUT ${PATH}`, () =>
      errorBody(400, 'invalid_request', {
        details: [{ field: 'channels', reason: 'channel_not_found' }],
      }),
    );
    renderTab();
    fireEvent.click(await screen.findByTestId('team-notifications-channel-c-1', {}, FIND));
    fireEvent.click(screen.getByTestId('team-notifications-save'));
    expect(await screen.findByTestId('team-notifications-field-error', {}, FIND)).toHaveTextContent(
      'no longer exists',
    );
  });
});
