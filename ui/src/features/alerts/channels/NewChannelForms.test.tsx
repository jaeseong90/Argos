// SPDX-License-Identifier: Apache-2.0
//
// T-UI-376~380 (docs/15 §9.9a, ADR-0011 C-315~C-318, SEC-125): the channel forms of Microsoft
// Teams, Telegram (bot token re-entered and never shown), SNMP trap (engine ID with a copy button,
// the v2c warning, weak protocols not offered) and the templated webhook (variable insertion, the
// preview shown as text), and no secret in the DOM after a save.
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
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
import type { AlertChannel } from '../../../api/alerts';
import { untrusted } from '../../../api/untrusted';
import { installDomStubs } from '../../../components/testing/dom';
import { findInjectedMarkup, xssFired } from '../../../components/testing/xssPayloads';
import { createI18n } from '../../../i18n';
import { useAuthStore } from '../../../state/authStore';

import { AlertChannelsPage } from './AlertChannelsPage';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-315' };
export const REQ_SECRETS = { type: 'req', description: 'SEC-125' };
export const REQ_TEMPLATE = { type: 'req', description: 'SEC-127' };

const FIND = { timeout: 5000 };
const LIST = 'GET /api/v1/alerts/channels';
const BOT_TOKEN = '123456789:AAH-ui_test_token_value_secret_0001';
const COMMUNITY = 'ui-community-secret-0002';
const AUTH_PASS = 'ui-auth-pass-0003';
const PRIV_PASS = 'ui-priv-pass-0004';
const HEADER_SECRET = 'Bearer ui-relay-secret-0005';
const ENGINE = '80007ed90500112233445566778899aabbccddeeff';

let stub: ApiStub;
let channels: AlertChannel[];

function channel(id: string, overrides: Partial<AlertChannel>): AlertChannel {
  return {
    channel_id: id,
    type: 'teams',
    name: untrusted('ops'),
    target_masked: 'https://example.webhook.office.com/****',
    allow_http: false,
    enabled: true,
    signing_enabled: false,
    status: 'ok',
    consecutive_failures: 0,
    last_success_at: null,
    last_failure_at: null,
    created_at: '2026-12-01T00:00:00.000Z',
    updated_at: '2026-12-01T00:00:00.000Z',
    settings: null,
    warnings: [],
    ...overrides,
  };
}

function renderPage() {
  useAuthStore.setState({ status: 'authenticated', role: 'admin', permissions: [] });
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const i18n = createI18n('en');
  const wrapper = ({ children }: { readonly children: ReactNode }) => (
    <QueryClientProvider client={queryClient}>
      <I18nextProvider i18n={i18n}>{children}</I18nextProvider>
    </QueryClientProvider>
  );
  return render(<AlertChannelsPage />, { wrapper });
}

async function openNew(type: string): Promise<HTMLElement> {
  const page = await screen.findByTestId('alert-channels', {}, FIND);
  await waitFor(() => {
    expect(page.getAttribute('data-state')).not.toBe('loading');
  }, FIND);
  const button =
    screen.queryByTestId('alert-channel-new') ?? screen.getByTestId('alert-channel-new-empty');
  fireEvent.click(button);
  const editor = await screen.findByTestId('alert-channel-editor', {}, FIND);
  fireEvent.change(within(editor).getByTestId('alert-channel-field-type'), {
    target: { value: type },
  });
  fireEvent.change(within(editor).getByTestId('alert-channel-field-name'), {
    target: { value: `${type}-channel` },
  });
  return editor;
}

function type(editor: HTMLElement, testId: string, value: string): void {
  fireEvent.change(within(editor).getByTestId(testId), { target: { value } });
}

async function saveAndClose(editor: HTMLElement): Promise<void> {
  fireEvent.click(within(editor).getByTestId('alert-channel-save'));
  await waitFor(() => {
    expect(screen.queryByTestId('alert-channel-editor')).not.toBeInTheDocument();
  }, FIND);
}

/** True when the text is anywhere in the document: text, field values or attributes. */
function domContains(text: string): boolean {
  const values = [...document.querySelectorAll<HTMLInputElement>('input, textarea')].map(
    (field) => field.value,
  );
  const attributes = [...document.querySelectorAll('*')].flatMap((element) =>
    [...element.attributes].map((attribute) => attribute.value),
  );
  return [document.body.textContent, ...values, ...attributes].some((value) =>
    value.includes(text),
  );
}

beforeEach(() => {
  installDomStubs();
  stub = installApiStub();
  channels = [];
  stub.on(LIST, () => envelope(channels));
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-376 Microsoft Teams', () => {
  it('asks for the workflow URL only and sends type teams with the target', async () => {
    const created = channel('t-1', { type: 'teams' });
    stub.on('POST /api/v1/alerts/channels', () => {
      channels = [created];
      return envelope({ channel: created, signing_key: null }, {}, 201);
    });
    renderPage();
    const editor = await openNew('teams');
    expect(within(editor).queryByTestId('alert-channel-field-allow_http')).toBeNull();
    expect(within(editor).queryByTestId('alert-channel-field-secret')).toBeNull();
    expect(editor).toHaveTextContent('Teams workflow');
    type(editor, 'alert-channel-field-target', 'https://example.webhook.office.com/w/abc?sig=x');
    await saveAndClose(editor);
    expect(stub.calls('POST /api/v1/alerts/channels')[0]?.body).toEqual({
      type: 'teams',
      name: 'teams-channel',
      target: 'https://example.webhook.office.com/w/abc?sig=x',
    });
  });
});

describe('T-UI-377 Telegram', () => {
  it('the bot token is a password field, sent once; editing leaves it empty to keep it', async () => {
    const created = channel('g-1', {
      type: 'telegram',
      target_masked: '****',
      settings: {
        chat_id: untrusted('-1001'),
        api_base_host: 'api.telegram.org',
        silent_warn: true,
      },
    });
    stub.on('POST /api/v1/alerts/channels', () => {
      channels = [created];
      return envelope({ channel: created, signing_key: null }, {}, 201);
    });
    renderPage();
    const editor = await openNew('telegram');
    expect(within(editor).queryByTestId('alert-channel-field-target')).toBeNull();
    expect(within(editor).getByTestId('alert-channel-field-bot-token')).toHaveAttribute(
      'type',
      'password',
    );
    expect(within(editor).getByTestId('alert-channel-save')).toBeDisabled();
    type(editor, 'alert-channel-field-bot-token', BOT_TOKEN);
    type(editor, 'alert-channel-field-chat-id', '-1001');
    await saveAndClose(editor);
    expect(stub.calls('POST /api/v1/alerts/channels')[0]?.body).toEqual({
      type: 'telegram',
      name: 'telegram-channel',
      secret: BOT_TOKEN,
      chat_id: '-1001',
      silent_warn: true,
    });
    expect(domContains(BOT_TOKEN)).toBe(false);

    stub.on('PUT /api/v1/alerts/channels/g-1', () => envelope(created));
    fireEvent.click(
      within(
        document.querySelector<HTMLElement>('[data-row-key="g-1"]') ?? document.body,
      ).getByTestId('row-actions-more'),
    );
    fireEvent.click(
      within(screen.getByTestId('row-actions-menu')).getByTestId('alert-channel-edit'),
    );
    const edit = await screen.findByTestId('alert-channel-editor', {}, FIND);
    expect(within(edit).getByTestId('alert-channel-field-bot-token')).toHaveValue('');
    expect(within(edit).getByTestId('alert-channel-field-chat-id')).toHaveValue('-1001');
    type(edit, 'alert-channel-field-chat-id', '@ops_alerts');
    await saveAndClose(edit);
    expect(stub.calls('PUT /api/v1/alerts/channels/g-1')[0]?.body).toEqual({
      chat_id: '@ops_alerts',
    });
  });

  it('a refused API address is shown under its field', async () => {
    stub.on('POST /api/v1/alerts/channels', () =>
      errorBody(422, 'webhook_destination_blocked', {
        details: [{ field: 'api_base', reason: 'private' }],
      }),
    );
    renderPage();
    const editor = await openNew('telegram');
    type(editor, 'alert-channel-field-bot-token', BOT_TOKEN);
    type(editor, 'alert-channel-field-chat-id', '-1001');
    type(editor, 'alert-channel-field-api-base', 'https://10.0.0.5');
    fireEvent.click(within(editor).getByTestId('alert-channel-save'));
    expect(
      await within(editor).findByTestId('alert-channel-field-api-base-error', {}, FIND),
    ).toHaveTextContent('private network');
  });
});

describe('T-UI-378 SNMP trap', () => {
  it('v3 by default with SHA-256 and AES-128; MD5 and DES are not offered', async () => {
    const created = channel('s-1', { type: 'snmp_trap', target_masked: 'udp://ems:162' });
    stub.on('POST /api/v1/alerts/channels', () => {
      channels = [created];
      return envelope({ channel: created, signing_key: null }, {}, 201);
    });
    renderPage();
    const editor = await openNew('snmp_trap');
    const auth = within(editor).getByTestId<HTMLSelectElement>('alert-channel-field-auth-protocol');
    const priv = within(editor).getByTestId<HTMLSelectElement>('alert-channel-field-priv-protocol');
    const authOptions = [...auth.options].map((o) => o.value);
    const privOptions = [...priv.options].map((o) => o.value);
    expect(auth.value).toBe('sha256');
    expect(priv.value).toBe('aes128');
    expect(authOptions).not.toContain('md5');
    expect(privOptions).not.toContain('des');
    expect(
      within(editor).getByTestId<HTMLSelectElement>('alert-channel-field-security-level'),
    ).toHaveValue('authPriv');
    expect(
      [
        ...within(editor).getByTestId<HTMLSelectElement>('alert-channel-field-security-level')
          .options,
      ].map((o) => o.value),
    ).not.toContain('noAuthNoPriv');
    type(editor, 'alert-channel-field-host', 'ems.example.test');
    type(editor, 'alert-channel-field-user', 'argos');
    type(editor, 'alert-channel-field-auth-passphrase', AUTH_PASS);
    type(editor, 'alert-channel-field-priv-passphrase', PRIV_PASS);
    expect(within(editor).getByTestId('alert-channel-engine-id')).toHaveTextContent(
      'Shown after the channel is saved',
    );
    await saveAndClose(editor);
    expect(stub.calls('POST /api/v1/alerts/channels')[0]?.body).toEqual({
      type: 'snmp_trap',
      name: 'snmp_trap-channel',
      host: 'ems.example.test',
      port: 162,
      version: 'v3',
      pdu: 'trap',
      base_oid: '1.3.6.1.4.1.32473.1',
      user: 'argos',
      security_level: 'authPriv',
      auth_protocol: 'sha256',
      auth_passphrase: AUTH_PASS,
      priv_protocol: 'aes128',
      priv_passphrase: PRIV_PASS,
    });
    expect(domContains(AUTH_PASS)).toBe(false);
    expect(domContains(PRIV_PASS)).toBe(false);
  });

  it('v2c warns that the community is sent in clear text; the list marks the warning', async () => {
    channels = [
      channel('s-2', {
        type: 'snmp_trap',
        target_masked: 'udp://ems:162',
        warnings: ['snmp_v2c'],
        settings: {
          host: untrusted('ems'),
          port: 162,
          version: 'v2c',
          pdu: 'trap',
          base_oid: '1.3.6.1.4.1.32473.1',
          local_engine_id: ENGINE,
        },
      }),
    ];
    renderPage();
    const editor = await openNew('snmp_trap');
    fireEvent.change(within(editor).getByTestId('alert-channel-field-version'), {
      target: { value: 'v2c' },
    });
    expect(within(editor).getByTestId('alert-channel-v2c-warning')).toHaveTextContent('clear text');
    expect(within(editor).getByTestId('alert-channel-field-community')).toHaveAttribute(
      'type',
      'password',
    );
    type(editor, 'alert-channel-field-community', COMMUNITY);
    fireEvent.click(within(editor).getByText('Cancel'));
    expect(domContains(COMMUNITY)).toBe(false);
    const warning = document.querySelector(
      '[data-row-key="s-2"] [data-testid="alert-channel-warning"]',
    );
    expect(warning).toHaveAttribute('data-code', 'snmp_v2c');
  });

  it('editing shows this server engine ID with a copy button and offers the MIB', async () => {
    channels = [
      channel('s-3', {
        type: 'snmp_trap',
        target_masked: 'udp://ems:162',
        settings: {
          host: untrusted('ems'),
          port: 162,
          version: 'v3',
          pdu: 'inform',
          security_level: 'authPriv',
          auth_protocol: 'sha256',
          priv_protocol: 'aes128',
          user: untrusted('argos'),
          base_oid: '1.3.6.1.4.1.32473.1',
          local_engine_id: ENGINE,
        },
      }),
    ];
    renderPage();
    await screen.findByTestId('alert-channels', {}, FIND);
    await waitFor(() => {
      expect(document.querySelector('[data-row-key="s-3"]')).not.toBeNull();
    }, FIND);
    fireEvent.click(
      within(
        document.querySelector<HTMLElement>('[data-row-key="s-3"]') ?? document.body,
      ).getByTestId('row-actions-more'),
    );
    fireEvent.click(
      within(screen.getByTestId('row-actions-menu')).getByTestId('alert-channel-edit'),
    );
    const edit = await screen.findByTestId('alert-channel-editor', {}, FIND);
    expect(within(edit).getByTestId('alert-channel-engine-id-value')).toHaveTextContent(ENGINE);
    expect(within(edit).getByTestId('alert-channel-engine-id-copy')).toBeInTheDocument();
    expect(within(edit).getByTestId('alert-channel-mib-download')).toBeInTheDocument();
    expect(within(edit).getByTestId('alert-channel-field-auth-passphrase')).toHaveValue('');
    expect(within(edit).getByTestId('alert-channel-save')).toBeEnabled();
  });
});

describe('T-UI-379 templated webhook', () => {
  it('inserts a variable at the cursor and shows the preview as text', async () => {
    stub.on('POST /api/v1/alerts/channels/template-preview', () =>
      envelope({
        rendered: '{"text":"<img src=x onerror=window.__xss=1> sample-app"}',
        content_type: 'json',
        bytes: 52,
      }),
    );
    renderPage();
    const editor = await openNew('webhook_template');
    const body = within(editor).getByTestId<HTMLTextAreaElement>(
      'alert-channel-field-body-template',
    );
    fireEvent.change(body, { target: { value: '{"text":""}' } });
    body.setSelectionRange(9, 9);
    fireEvent.click(within(editor).getByTestId('alert-channel-variable-app'));
    expect(body.value).toBe('{"text":"{{app}}"}');
    fireEvent.click(within(editor).getByTestId('alert-channel-preview'));
    const preview = await within(editor).findByTestId('alert-channel-preview-text', {}, FIND);
    expect(preview.textContent).toContain('<img src=x');
    expect(findInjectedMarkup(editor)).toEqual([]);
    expect(xssFired()).toBe(false);
    expect(stub.calls('POST /api/v1/alerts/channels/template-preview')[0]?.body).toEqual({
      content_type: 'json',
      body_template: '{"text":"{{app}}"}',
      per_item: false,
    });
  });

  it('a template the server refuses shows the reason under the body template', async () => {
    stub.on('POST /api/v1/alerts/channels', () =>
      errorBody(422, 'invalid_request', {
        details: [{ field: 'body_template', reason: 'variable_outside_string' }],
      }),
    );
    renderPage();
    const editor = await openNew('webhook_template');
    type(editor, 'alert-channel-field-target', 'https://relay.example.test/send');
    type(editor, 'alert-channel-field-body-template', '{"n": {{value}} }');
    fireEvent.click(within(editor).getByTestId('alert-channel-save'));
    expect(
      await within(editor).findByTestId('alert-channel-body-template-error', {}, FIND),
    ).toHaveTextContent('inside a string');
  });

  it('sends headers with their secret mark and at most 10 headers can be added', async () => {
    const created = channel('w-1', {
      type: 'webhook_template',
      target_masked: 'https://relay.example.test/****',
    });
    stub.on('POST /api/v1/alerts/channels', () => {
      channels = [created];
      return envelope({ channel: created, signing_key: null }, {}, 201);
    });
    renderPage();
    const editor = await openNew('webhook_template');
    type(editor, 'alert-channel-field-target', 'https://relay.example.test/send');
    fireEvent.click(within(editor).getByTestId('alert-channel-header-add'));
    const row = within(editor).getAllByTestId('alert-channel-header-row')[0] ?? editor;
    fireEvent.change(within(row).getByTestId('alert-channel-header-name'), {
      target: { value: 'Authorization' },
    });
    fireEvent.click(within(row).getByTestId('alert-channel-header-secret'));
    fireEvent.change(within(row).getByTestId('alert-channel-header-value'), {
      target: { value: HEADER_SECRET },
    });
    expect(within(row).getByTestId('alert-channel-header-value')).toHaveAttribute(
      'type',
      'password',
    );
    type(editor, 'alert-channel-field-body-template', 'ALERT {{title}}');
    fireEvent.change(within(editor).getByTestId('alert-channel-field-content-type'), {
      target: { value: 'text' },
    });
    for (let i = 0; i < 12; i += 1) {
      fireEvent.click(within(editor).getByTestId('alert-channel-header-add'));
    }
    expect(within(editor).getAllByTestId('alert-channel-header-row')).toHaveLength(10);
    expect(within(editor).getByTestId('alert-channel-header-add')).toBeDisabled();
    await saveAndClose(editor);
    const sent = stub.calls('POST /api/v1/alerts/channels')[0]?.body as {
      headers: unknown[];
      content_type: string;
    };
    expect(sent.headers).toEqual([{ name: 'Authorization', value: HEADER_SECRET, secret: true }]);
    expect(sent.content_type).toBe('text');
    expect(domContains(HEADER_SECRET)).toBe(false);
  });
});

describe('T-UI-380 no secret in the DOM after a save', () => {
  it('bot token, community, passphrases and secret header leave the DOM with the dialog', async () => {
    channels = [
      channel('a', { type: 'telegram', target_masked: '****' }),
      channel('b', { type: 'snmp_trap', target_masked: 'udp://ems:162' }),
    ];
    const secrets = [BOT_TOKEN, COMMUNITY, AUTH_PASS, PRIV_PASS, HEADER_SECRET];
    renderPage();
    await screen.findByTestId('alert-channels', {}, FIND);
    // The list is loaded: both rows show their masked target.
    const masked = await screen.findAllByTestId('alert-channel-target-masked', {}, FIND);
    expect(masked.length).toBeGreaterThanOrEqual(2);
    for (const secret of secrets) {
      expect(domContains(secret)).toBe(false);
    }
    expect(document.body.textContent).toContain('****');
  });
});

async function openEdit(id: string): Promise<HTMLElement> {
  await screen.findByTestId('alert-channels', {}, FIND);
  await waitFor(() => {
    expect(document.querySelector(`[data-row-key="${id}"]`)).not.toBeNull();
  }, FIND);
  fireEvent.click(
    within(
      document.querySelector<HTMLElement>(`[data-row-key="${id}"]`) ?? document.body,
    ).getByTestId('row-actions-more'),
  );
  fireEvent.click(within(screen.getByTestId('row-actions-menu')).getByTestId('alert-channel-edit'));
  return screen.findByTestId('alert-channel-editor', {}, FIND);
}

export const REQ_C339 = { type: 'req', description: 'C-339' };

describe('T-UI-650 a new destination needs the secrets again (C-339 (4))', () => {
  it('Telegram: a typed API address shows the note and needs the bot token before saving', async () => {
    channels = [
      channel('g-2', {
        type: 'telegram',
        target_masked: '****',
        settings: {
          chat_id: untrusted('-1001'),
          api_base_host: 'api.telegram.org',
          silent_warn: true,
        },
      }),
    ];
    stub.on('PUT /api/v1/alerts/channels/g-2', () => envelope(channels[0]));
    renderPage();
    const edit = await openEdit('g-2');
    expect(within(edit).queryByTestId('alert-channel-secret-reenter')).toBeNull();
    type(edit, 'alert-channel-field-api-base', 'https://bot-relay.example.test');
    expect(within(edit).getByTestId('alert-channel-secret-reenter')).toHaveTextContent(
      'enter them again',
    );
    expect(within(edit).getByTestId('alert-channel-save')).toBeDisabled();
    type(edit, 'alert-channel-field-bot-token', BOT_TOKEN);
    expect(within(edit).getByTestId('alert-channel-save')).toBeEnabled();
    await saveAndClose(edit);
    expect(stub.calls('PUT /api/v1/alerts/channels/g-2')[0]?.body).toEqual({
      secret: BOT_TOKEN,
      api_base: 'https://bot-relay.example.test',
    });
  });

  it('SNMP: another port needs the passphrases; a PDU change alone keeps them', async () => {
    channels = [
      channel('s-4', {
        type: 'snmp_trap',
        target_masked: 'udp://ems:162',
        settings: {
          host: untrusted('ems'),
          port: 162,
          version: 'v3',
          pdu: 'trap',
          security_level: 'authPriv',
          auth_protocol: 'sha256',
          priv_protocol: 'aes128',
          user: untrusted('argos'),
          base_oid: '1.3.6.1.4.1.32473.1',
          local_engine_id: ENGINE,
        },
      }),
    ];
    renderPage();
    const edit = await openEdit('s-4');
    fireEvent.change(within(edit).getByTestId('alert-channel-field-pdu'), {
      target: { value: 'inform' },
    });
    expect(within(edit).queryByTestId('alert-channel-secret-reenter')).toBeNull();
    expect(within(edit).getByTestId('alert-channel-save')).toBeEnabled();
    type(edit, 'alert-channel-field-port', '1162');
    expect(within(edit).getByTestId('alert-channel-secret-reenter')).toBeInTheDocument();
    expect(within(edit).getByTestId('alert-channel-save')).toBeDisabled();
    type(edit, 'alert-channel-field-auth-passphrase', AUTH_PASS);
    expect(within(edit).getByTestId('alert-channel-save')).toBeDisabled();
    type(edit, 'alert-channel-field-priv-passphrase', PRIV_PASS);
    expect(within(edit).getByTestId('alert-channel-save')).toBeEnabled();
    type(edit, 'alert-channel-field-port', '162');
    expect(within(edit).queryByTestId('alert-channel-secret-reenter')).toBeNull();
  });

  it('templated webhook: a new URL needs the secret header value; the stored placeholder goes', async () => {
    channels = [
      channel('w-2', {
        type: 'webhook_template',
        target_masked: 'https://relay.example.test/****',
        settings: {
          method: 'POST',
          content_type: 'json',
          header_names: [untrusted('Authorization'), untrusted('X-Team')],
          secret_header_names: [untrusted('Authorization')],
          body_template: untrusted('{"m":"{{title}}"}'),
          per_item: false,
          sign: false,
        },
      }),
    ];
    stub.on('PUT /api/v1/alerts/channels/w-2', () => envelope(channels[0]));
    renderPage();
    const edit = await openEdit('w-2');
    const values = within(edit).getAllByTestId('alert-channel-header-value');
    expect(values[0]).toHaveAttribute('placeholder', 'Stored (leave empty to keep)');
    type(edit, 'alert-channel-field-target', 'https://relay2.example.test/send');
    expect(within(edit).getByTestId('alert-channel-secret-reenter')).toBeInTheDocument();
    expect(within(edit).getAllByTestId('alert-channel-header-value')[0]).toHaveAttribute(
      'placeholder',
      '',
    );
    expect(within(edit).getByTestId('alert-channel-save')).toBeDisabled();
    const secretValue = within(edit).getAllByTestId('alert-channel-header-value')[0];
    if (secretValue === undefined) throw new Error('no header value field');
    fireEvent.change(secretValue, { target: { value: HEADER_SECRET } });
    expect(within(edit).getByTestId('alert-channel-save')).toBeEnabled();
    await saveAndClose(edit);
    const body = stub.calls('PUT /api/v1/alerts/channels/w-2')[0]?.body as Record<string, unknown>;
    expect(body.target).toBe('https://relay2.example.test/send');
    expect(body.headers).toEqual([
      { name: 'Authorization', value: HEADER_SECRET, secret: true },
      { name: 'X-Team', value: '', secret: false },
    ]);
  });
});

describe('T-UI-651 the server refusal secret_required is shown under the secret field', () => {
  it('names the field to type again, also for a secret header', async () => {
    channels = [
      channel('g-3', {
        type: 'telegram',
        target_masked: '****',
        settings: {
          chat_id: untrusted('-1001'),
          api_base_host: 'api.telegram.org',
          silent_warn: true,
        },
      }),
    ];
    stub.on('PUT /api/v1/alerts/channels/g-3', () =>
      errorBody(422, 'invalid_request', {
        details: [{ field: 'secret', reason: 'secret_required' }],
      }),
    );
    renderPage();
    const edit = await openEdit('g-3');
    type(edit, 'alert-channel-field-chat-id', '-1002');
    fireEvent.click(within(edit).getByTestId('alert-channel-save'));
    expect(
      await within(edit).findByTestId('alert-channel-field-bot-token-error', {}, FIND),
    ).toHaveTextContent('Enter the secret again');
  });
});
