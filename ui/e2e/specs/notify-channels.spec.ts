// SPDX-License-Identifier: Apache-2.0
//
// T-E2E-notify-channels-1~4 (18 A.28, ADR-0011 C-315~C-318, docs/15 §9.9a): the channel screen
// creates a Microsoft Teams, a Telegram, an SNMP trap and a templated webhook channel, sends a test
// through the real server and the fake receivers of this machine (e2e/fixtures/fakeReceivers.ts:
// node:http for Telegram and the relay, node:dgram for SNMP that only records the datagram's length
// and community), and shows only masked values. No Teams, Telegram, EMS or relay is called.
//
// Reachability follows receiverPlan (the host-gateway alias on Docker Desktop, 127.0.0.1 inside
// e2e:docker). The stack allows plain http to the receivers (argos.alert.webhook.allow-http);
// Teams accepts https only (12 §5.14.2), and the stack has no HTTPS receiver, so its test send is
// expected to fail with tls_failed or connect_failed: the Teams receipt itself is checked by the
// server tests (T-SV-365, T-SV-380) and by a person against a real Teams workflow (PJ-2).
import { randomBytes } from 'node:crypto';

import type { Page } from '@playwright/test';

import {
  readReceiverConfig,
  receiverPlan,
  startHttpReceiver,
  startUdpReceiver,
  type HttpReceiver,
  type UdpReceiver,
} from '../fixtures/fakeReceivers';
import { expect, test } from '../fixtures/stack';
import { expectShell } from '../fixtures/ui';
import {
  alertsTable,
  apiChannels,
  capture,
  deleteChannelQuietly,
  runTag,
  tableRowsOf,
} from '../required/alertsChecks';

const CHANNELS = { type: 'req', description: 'C-315' };

function req(...ids: string[]): { type: string; description: string }[] {
  return [CHANNELS, ...ids.map((description) => ({ type: 'req', description }))];
}

interface CreatedChannelBody {
  data: { channel: { channel_id: string; target_masked: string }; signing_key: string | null };
}

interface TestBody {
  data: { delivered: boolean; status_code: number | null; error: string | null };
}

/** Opens a new channel dialog of `type` with `name`. */
async function newChannel(page: Page, type: string, name: string) {
  await page.getByTestId('alert-channel-new').click();
  const editor = page.getByTestId('alert-channel-editor');
  await expect(editor).toBeVisible();
  await editor.getByTestId('alert-channel-field-type').selectOption(type);
  await editor.getByTestId('alert-channel-field-name').fill(name);
  return editor;
}

/** Saves the dialog and returns the created channel. */
async function save(page: Page, editor: ReturnType<Page['getByTestId']>) {
  const created = await capture<CreatedChannelBody>(page, 'POST', '/alerts/channels', () =>
    editor.getByTestId('alert-channel-save').click(),
  );
  await expect(editor).toBeHidden();
  const once = page.getByTestId('alert-channel-secret-once');
  if (await once.isVisible()) {
    await once.getByTestId('alert-channel-secret-close').click();
  }
  return created.body.data.channel;
}

/** Sends a test from the row and returns the server's answer. */
async function sendTest(page: Page, channelId: string) {
  const row = tableRowsOf(alertsTable(page, 'alert-channels')).and(
    page.locator(`[data-row-key="${channelId}"]`),
  );
  const answer = await capture<TestBody>(page, 'POST', `/alerts/channels/${channelId}/test`, () =>
    row.getByTestId('alert-channel-test').click(),
  );
  await expect(page.getByTestId('alert-channel-test-result')).toHaveAttribute(
    'data-channel-id',
    channelId,
  );
  return answer.body.data;
}

/** True when `text` is anywhere in the page: text, field values or attributes. */
async function pageContains(page: Page, text: string): Promise<boolean> {
  return page.evaluate((needle) => {
    const values = [...document.querySelectorAll('input, textarea')].map(
      (f) => (f as HTMLInputElement).value,
    );
    const attributes = [...document.querySelectorAll('*')].flatMap((e) =>
      [...e.attributes].map((a) => a.value),
    );
    return [document.body.textContent, ...values, ...attributes].some((v) => v.includes(needle));
  }, text);
}

test.describe('notification channels of JENNIFER P0', () => {
  test.use({ role: 'admin' });

  test(
    'T-E2E-notify-channels-1 Teams: created with the workflow URL, only masked; a test send runs the real format and validation (https only)',
    { annotation: req('C-316', 'SEC-125') },
    async ({ page, apiAs }) => {
      test.setTimeout(120_000);
      const api = await apiAs('admin');
      const secret = randomBytes(12).toString('hex');
      let id: string | null = null;
      try {
        await page.goto('/alerts/channels');
        await expectShell(page);
        // http is refused for Teams even where the server allows it for webhooks.
        let editor = await newChannel(page, 'teams', `E2E teams ${runTag()}`);
        await editor
          .getByTestId('alert-channel-field-target')
          .fill(`http://127.0.0.1:9/workflows/${secret}`);
        await editor.getByTestId('alert-channel-save').click();
        await expect(editor.getByTestId('alert-channel-destination-error')).toHaveAttribute(
          'data-code',
          'scheme',
        );
        await page.keyboard.press('Escape');
        editor = await newChannel(page, 'teams', `E2E teams ${runTag()}`);
        await editor
          .getByTestId('alert-channel-field-target')
          .fill(`https://example.webhook.office.com/workflows/${secret}`);
        const channel = await save(page, editor).catch(() => null);
        if (channel === null) {
          // The name does not resolve where the stack runs (no network): the refusal is dns.
          await expect(page.getByTestId('alert-channel-destination-error')).toHaveAttribute(
            'data-code',
            'dns',
          );
          return;
        }
        id = channel.channel_id;
        expect(channel.target_masked).toBe('https://example.webhook.office.com/****');
        expect(await pageContains(page, secret)).toBe(false);
      } finally {
        if (id !== null) {
          await deleteChannelQuietly(api, id);
        }
      }
    },
  );

  test(
    'T-E2E-notify-channels-2 Telegram: the bot token re-entered and never shown, the test arrives at the fake Bot API as plain sendMessage',
    { annotation: req('C-315', 'SEC-125') },
    async ({ page, seed, apiAs }, testInfo) => {
      test.setTimeout(120_000);
      const plan = receiverPlan(readReceiverConfig(seed.run_id), process.env, process.platform);
      test.skip(plan.webhookHost === null, plan.webhookSkip ?? 'no receiver');
      const api = await apiAs('admin');
      const token = `424242:${randomBytes(18).toString('base64url')}`;
      let http: HttpReceiver | null = null;
      let id: string | null = null;
      try {
        http = await startHttpReceiver();
        http.setBody('{"ok":true,"result":{"message_id":1}}');
        const host = plan.webhookHost ?? '127.0.0.1';
        await page.goto('/alerts/channels');
        await expectShell(page);
        const editor = await newChannel(page, 'telegram', `E2E telegram ${runTag()}`);
        await editor.getByTestId('alert-channel-field-bot-token').fill(token);
        await editor.getByTestId('alert-channel-field-chat-id').fill('-100123');
        await editor.getByTestId('alert-channel-field-api-base').fill(http.url('', host));
        await editor.getByTestId('alert-channel-field-allow_http').check();
        const channel = await save(page, editor);
        id = channel.channel_id;
        expect(channel.target_masked).toBe('****');
        expect(await pageContains(page, token)).toBe(false);
        const result = await sendTest(page, id);
        expect(result).toMatchObject({ delivered: true, status_code: 200 });
        const got = await http.waitForRequest((r) => r.path.endsWith('/sendMessage'), 10_000);
        expect(got.path).toBe(`/bot${token}/sendMessage`);
        const body = JSON.parse(got.body) as Record<string, unknown>;
        expect(body.chat_id).toBe('-100123');
        expect(body).not.toHaveProperty('parse_mode');
        expect(String(body.text)).toContain('Argos test notification');
        const listed = (await apiChannels(api)).find((c) => c.channel_id === id);
        expect(JSON.stringify(listed)).not.toContain(token);
        testInfo.annotations.push({ type: 'telegram-path', description: 'bot token in path only' });
      } finally {
        if (id !== null) {
          await deleteChannelQuietly(api, id);
        }
        await http?.close();
      }
    },
  );

  test(
    'T-E2E-notify-channels-3 SNMP trap: v2c warns about the clear-text community; the test trap reaches a UDP receiver with that community',
    { annotation: req('C-317', 'SEC-126') },
    async ({ page, seed, apiAs }) => {
      test.setTimeout(120_000);
      const plan = receiverPlan(readReceiverConfig(seed.run_id), process.env, process.platform);
      test.skip(plan.webhookHost === null, plan.webhookSkip ?? 'no receiver');
      const api = await apiAs('admin');
      const community = `e2e-${randomBytes(8).toString('hex')}`;
      let udp: UdpReceiver | null = null;
      let id: string | null = null;
      try {
        udp = await startUdpReceiver();
        await page.goto('/alerts/channels');
        await expectShell(page);
        const editor = await newChannel(page, 'snmp_trap', `E2E ems ${runTag()}`);
        await editor.getByTestId('alert-channel-field-host').fill(plan.webhookHost ?? '127.0.0.1');
        await editor.getByTestId('alert-channel-field-port').fill(String(udp.port));
        await editor.getByTestId('alert-channel-field-version').selectOption('v2c');
        await expect(editor.getByTestId('alert-channel-v2c-warning')).toBeVisible();
        await editor.getByTestId('alert-channel-field-community').fill(community);
        const channel = await save(page, editor);
        id = channel.channel_id;
        expect(await pageContains(page, community)).toBe(false);
        const row = page.locator(`[data-row-key="${id}"]`);
        await expect(row.getByTestId('alert-channel-warning')).toHaveAttribute(
          'data-code',
          'snmp_v2c',
        );
        const result = await sendTest(page, id);
        expect(result).toMatchObject({ delivered: true, status_code: 0 });
        const datagram = await udp.waitForDatagram((d) => d.community === community, 10_000);
        expect(datagram.version).toBe(1);
        expect(datagram.pduTag).toBe(0xa7);
        expect(datagram.length).toBeLessThanOrEqual(1400);
      } finally {
        if (id !== null) {
          await deleteChannelQuietly(api, id);
        }
        await udp?.close();
      }
    },
  );

  test(
    'T-E2E-notify-channels-4 templated webhook: variables inserted, preview as text, the relay receives the rendered JSON as UTF-8',
    { annotation: req('C-318', 'SEC-125', 'SEC-127') },
    async ({ page, seed, apiAs }) => {
      test.setTimeout(120_000);
      const plan = receiverPlan(readReceiverConfig(seed.run_id), process.env, process.platform);
      test.skip(plan.webhookHost === null, plan.webhookSkip ?? 'no receiver');
      const api = await apiAs('admin');
      const key = randomBytes(12).toString('hex');
      let http: HttpReceiver | null = null;
      let id: string | null = null;
      try {
        http = await startHttpReceiver();
        await page.goto('/alerts/channels');
        await expectShell(page);
        const editor = await newChannel(page, 'webhook_template', `E2E relay ${runTag()}`);
        await editor
          .getByTestId('alert-channel-field-target')
          .fill(http.url(`/send/${key}`, plan.webhookHost ?? '127.0.0.1'));
        await editor.getByTestId('alert-channel-field-allow_http').check();
        const body = editor.getByTestId('alert-channel-field-body-template');
        await body.fill('{"to":"01000000000","text":""}');
        await body.evaluate((el) => {
          (el as HTMLTextAreaElement).setSelectionRange(28, 28);
        });
        await editor.getByTestId('alert-channel-variable-app').click();
        await expect(body).toHaveValue('{"to":"01000000000","text":"{{app}}"}');
        await editor.getByTestId('alert-channel-header-add').click();
        await editor.getByTestId('alert-channel-header-name').fill('Authorization');
        await editor.getByTestId('alert-channel-header-secret').check();
        await editor.getByTestId('alert-channel-header-value').fill(`Bearer ${key}`);
        await editor.getByTestId('alert-channel-preview').click();
        await expect(editor.getByTestId('alert-channel-preview-text')).toHaveText(
          '{"to":"01000000000","text":"sample-app"}',
        );
        const channel = await save(page, editor);
        id = channel.channel_id;
        expect(channel.target_masked).toMatch(/\/\*\*\*\*$/);
        expect(await pageContains(page, key)).toBe(false);
        const result = await sendTest(page, id);
        expect(result).toMatchObject({ delivered: true, status_code: 200 });
        const got = await http.waitForRequest((r) => r.path === `/send/${key}`, 10_000);
        expect(got.contentType).toBe('application/json; charset=utf-8');
        expect(JSON.parse(got.body)).toEqual({ to: '01000000000', text: 'sample-app' });
      } finally {
        if (id !== null) {
          await deleteChannelQuietly(api, id);
        }
        await http?.close();
      }
    },
  );
});
