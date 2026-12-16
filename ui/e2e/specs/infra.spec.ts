// SPDX-License-Identifier: Apache-2.0
//
// Hosts, Kafka and AWS accounts (docs/27 §4, ADR-0011 C-333~C-337, docs/18 A) end to end on the real
// stack, from the administration screens to the monitoring screens. The stack seeds no host agent,
// Kafka cluster or AWS account: the tests register their own and remove them at the end. No call
// leaves the stack: the Kafka cluster points at a closed port of the server itself, and the AWS
// clients of the stack server go to a closed local endpoint (stack.ts serverArguments,
// argos.testing.aws-endpoint).
//
// - T-E2E-infra-1: the empty states: /hosts and /kafka say so, and an administrator's empty state
//   links to the host agent and Kafka tabs of Administration > Integrations.
// - T-E2E-infra-2: a Kafka cluster at an unreachable address: the connection test names the reason
//   (unreachable or timed out) and the failing step; once saved the list of the tab shows the same
//   reason, the cluster entity is on /kafka at once (registration creates it, C-335) and its page
//   shows the reason; delete removes it from both.
// - T-E2E-infra-3: an AWS account test with fake keys fails with the reason of the server; nothing
//   is saved and the secret is not left in the page.
// - T-E2E-infra-4: a host token is shown once: after the drawer closes the page, the storage and
//   GET /admin/host-agents/tokens hold the prefix only; revoke marks it revoked.
// - T-E2E-infra-5: the install command and the collector configuration are the server's for the
//   chosen options (GET /admin/host-agents/config with the same query).
// - T-E2E-infra-6: a viewer has no integrations screen (403) and no install link on /hosts.
// - T-E2E-infra-7: remote settings (C-342): the profiles card lists the built-in Default, and the
//   remote install command and configuration are the server's for the same Argos address and
//   policy flags; the firewall note names the API port.
// - T-E2E-infra-8: one-command install (C-346, SEC-147): "Add hosts" creates a host enrollment code
//   in the UI; the code is copied from the command and exchanged as a host would (POST /enroll, no
//   cookie or CSRF, no-store); the drawer's counter and uses list follow without a reload; closed,
//   the code is gone from the page and its storage, and the codes table counts the use.
import type { Page } from '@playwright/test';

import type { EnrollmentCode, EnrollmentUse } from '../../src/api/admin/enrollment';
import type { HostToken } from '../../src/api/admin/hostAgents';
import type { KafkaClusterConfig } from '../../src/api/admin/kafkaClusters';
import type { KafkaClusterList } from '../../src/api/kafka';
import { t } from '../fixtures/i18n';
import { expect, test } from '../fixtures/stack';
import { expectShell } from '../fixtures/ui';
import { runSuffix, secretTraces } from '../required/adminChecks';
import { ApiSession } from '../stack/api';
import { waitFor } from '../stack/wait';

const REQ = { type: 'req', description: 'C-333' };
const REQ_KAFKA = { type: 'req', description: 'C-335' };
const REQ_HOST = { type: 'req', description: 'C-336' };
const REQ_REMOTE = { type: 'req', description: 'C-342' };
const REQ_ENROLL = { type: 'req', description: 'C-346' };
/** The enrollment code shown once, exchanged without a session (SEC-147). */
const SEC_ENROLL = { type: 'req', description: 'SEC-147' };
/** AWS and Kafka secrets write-only (SEC-141); the host token shown once (SEC-142). */
const SEC_SECRET = { type: 'req', description: 'SEC-141' };
const SEC_TOKEN = { type: 'req', description: 'SEC-142' };
const MINUTE = 60_000;
/** A closed port of the server's own loopback: the Kafka admin client cannot connect. */
const UNREACHABLE_BOOTSTRAP = '127.0.0.1:9';
const FAKE_KEY_ID = 'AKIAFAKEFAKEFAKEFAKE';
const FAKE_SECRET = 'fakeFAKEfakeFAKEfakeFAKEfakeFAKEfakeFAKE';

/** The translated texts of the reasons a Kafka cluster that cannot be reached may get. */
function unreachableTexts(): RegExp {
  const texts = [t('infra:reason.kafka_unreachable'), t('infra:reason.kafka_timeout')];
  return new RegExp(texts.map((s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')).join('|'));
}

async function openTab(page: Page, tab: 'aws' | 'kafka' | 'hosts', panel: string): Promise<void> {
  await page.goto(`/admin/integrations?tab=${tab}`);
  await expectShell(page);
  await expect(page.getByTestId(panel)).toBeVisible();
  await expect(page.getByTestId(`integrations-tab-${tab}`)).toHaveAttribute(
    'aria-selected',
    'true',
  );
}

test.describe('infrastructure screens (C-333~C-337)', () => {
  test.use({ role: 'admin' });

  test(
    'T-E2E-infra-1 empty host and Kafka lists link an administrator to the integration tabs',
    { annotation: [REQ, REQ_KAFKA, REQ_HOST] },
    async ({ page, apiAs }) => {
      const admin = await apiAs('admin');
      const hosts = await admin.data<{ hosts: unknown[] }>('/hosts');
      await page.goto('/hosts');
      await expectShell(page);
      const hostsPage = page.getByTestId('infra-hosts-page');
      if (hosts.hosts.length === 0) {
        await expect(hostsPage).toHaveAttribute('data-state', 'empty');
        await page.getByTestId('infra-hosts-empty-install').click();
        await expect(page).toHaveURL(/\/admin\/integrations\?(?:.*&)?tab=hosts(?:&|$)/);
        await expect(page.getByTestId('infra-host-tokens')).toBeVisible();
      } else {
        await expect(hostsPage).toHaveAttribute('data-state', 'ready');
      }
      const clusters = await admin.data<KafkaClusterList>('/kafka/clusters');
      await page.goto('/kafka');
      await expectShell(page);
      const kafkaPage = page.getByTestId('infra-kafka-page');
      if (clusters.clusters.length === 0) {
        await expect(kafkaPage).toHaveAttribute('data-state', 'empty');
        await page.getByTestId('infra-kafka-empty-register').click();
        await expect(page).toHaveURL(/\/admin\/integrations\?(?:.*&)?tab=kafka(?:&|$)/);
        await expect(page.getByTestId('infra-kafka-admin-tab')).toBeVisible();
      } else {
        await expect(kafkaPage).toHaveAttribute('data-state', 'ready');
      }
    },
  );

  test(
    'T-E2E-infra-2 a Kafka cluster at an unreachable address shows the reason in the test, the tab, the list and its page',
    { annotation: [REQ, REQ_KAFKA] },
    async ({ page, apiAs, session }) => {
      test.setTimeout(4 * MINUTE);
      const admin = await apiAs('admin');
      const name = `e2e-kafka-${runSuffix(session.run_id)}`;
      let created: KafkaClusterConfig | undefined;
      try {
        await openTab(page, 'kafka', 'infra-kafka-admin-tab');
        await page.getByTestId('infra-kafka-admin-add').click();
        const form = page.getByTestId('infra-kafka-admin-form');
        await form.getByTestId('infra-kafka-admin-name').fill(name);
        await form.getByTestId('infra-kafka-admin-bootstrap').fill(UNREACHABLE_BOOTSTRAP);
        await form.getByTestId('infra-kafka-admin-protocol').selectOption('plaintext');
        await form.getByTestId('infra-kafka-admin-interval').fill('15');
        await form.getByTestId('infra-kafka-admin-test').click();
        const result = form.getByTestId('infra-kafka-admin-test-result');
        await expect(result).toBeVisible({ timeout: MINUTE });
        await expect(result).toHaveAttribute('data-status', 'failed');
        await expect(result.getByTestId('infra-kafka-admin-test-reason')).toHaveText(
          unreachableTexts(),
        );
        await expect(
          result.locator('[data-testid="infra-kafka-admin-test-step"][data-status="failed"]'),
        ).toHaveCount(1);
        await form.getByTestId('infra-kafka-admin-save').click();
        await expect(form).toBeHidden({ timeout: 30_000 });
        created = (await admin.data<KafkaClusterConfig[]>('/admin/kafka-clusters')).find(
          (c) => String(c.name) === name,
        );
        expect(created, 'the saved cluster').toBeDefined();
        const id = created?.id ?? '';
        // The tab's list: the first poll fails with the same kind of reason.
        const row = page.locator(`tr[data-cluster-id="${id}"]`);
        await expect(row.getByTestId('infra-kafka-admin-reason')).toHaveText(unreachableTexts(), {
          timeout: 2 * MINUTE,
        });
        // The cluster entity exists from the registration on (C-335): on /kafka and its page.
        const entityId = await waitFor(
          async () =>
            (await admin.data<KafkaClusterConfig[]>('/admin/kafka-clusters')).find(
              (c) => c.id === id,
            )?.entity_id ?? undefined,
          { timeoutMs: MINUTE, intervalMs: 1000, what: 'the cluster entity of the registration' },
        );
        await page.goto('/kafka');
        await expectShell(page);
        const listRow = page.locator(`tr[data-entity-id="${entityId}"]`);
        await expect(listRow).toBeVisible({ timeout: MINUTE });
        await expect(listRow.getByTestId('infra-kafka-reason')).toHaveText(unreachableTexts(), {
          timeout: MINUTE,
        });
        await listRow.getByTestId('infra-kafka-link').click();
        await expect(page.getByTestId('infra-kafka-cluster-page')).toHaveAttribute(
          'data-state',
          'ready',
        );
        await expect(page.getByTestId('infra-kafka-cluster-reason')).toHaveText(unreachableTexts());
        // Delete from the tab: gone from the administration and from /kafka.
        await openTab(page, 'kafka', 'infra-kafka-admin-tab');
        await row.getByTestId('row-actions-more').click();
        await page.getByTestId('row-actions-menu').getByTestId('infra-kafka-admin-delete').click();
        await page.getByTestId('admin-confirm-ok').click();
        await expect(row).toHaveCount(0, { timeout: 30_000 });
        created = undefined;
        await page.goto('/kafka');
        await expectShell(page);
        await expect(page.locator(`tr[data-entity-id="${entityId}"]`)).toHaveCount(0, {
          timeout: MINUTE,
        });
      } finally {
        if (created !== undefined) {
          await admin.request('DELETE', `/admin/kafka-clusters/${created.id}`, {
            expect: [204, 404],
          });
        }
      }
    },
  );

  test(
    'T-E2E-infra-3 an AWS account test with fake keys shows the failure reason and saves nothing',
    { annotation: [REQ, SEC_SECRET] },
    async ({ page, apiAs, session }) => {
      test.setTimeout(3 * MINUTE);
      const admin = await apiAs('admin');
      const before = await admin.data<unknown[]>('/admin/aws-accounts');
      await openTab(page, 'aws', 'infra-aws-tab');
      await page.getByTestId('infra-aws-add').click();
      const form = page.getByTestId('infra-aws-form');
      await form.getByTestId('infra-aws-name').fill(`e2e-aws-${runSuffix(session.run_id)}`);
      await form.getByTestId('infra-aws-access-key-id').fill(FAKE_KEY_ID);
      await form.getByTestId('infra-aws-secret').fill(FAKE_SECRET);
      await form.getByTestId('infra-aws-regions').fill('ap-northeast-2');
      await form.getByTestId('infra-aws-test').click();
      const result = form.getByTestId('infra-aws-test-result');
      await expect(result).toBeVisible({ timeout: 2 * MINUTE });
      await expect(result).toHaveAttribute('data-ok', 'false');
      const reason = result.getByTestId('infra-aws-test-reason').first();
      await expect(reason).toBeVisible();
      // A reason code the screen translates, not the code itself.
      await expect(reason).not.toHaveText(/^aws_[a-z_]+$/);
      await page.getByRole('button', { name: t('infra:common.cancel') }).click();
      await expect(form).toBeHidden();
      expect(await secretTraces(page, FAKE_SECRET), 'the secret after the form closed').toEqual([]);
      expect(await admin.data<unknown[]>('/admin/aws-accounts')).toHaveLength(before.length);
    },
  );

  test(
    'T-E2E-infra-4 a host token is shown once, never again, and revoke marks it revoked',
    { annotation: [REQ_HOST, SEC_TOKEN] },
    async ({ page, apiAs, session }) => {
      test.setTimeout(3 * MINUTE);
      const admin = await apiAs('admin');
      const name = `e2e-host-${runSuffix(session.run_id)}`;
      let tokenId: string | null = null;
      try {
        await openTab(page, 'hosts', 'infra-host-tokens');
        await page.getByTestId('infra-host-token-issue').click();
        await page.getByTestId('infra-host-token-name').fill(name);
        await page.getByTestId('infra-host-token-submit').click();
        const issued = page.getByTestId('infra-host-token-issued');
        await expect(issued).toBeVisible({ timeout: 30_000 });
        await expect(issued.getByTestId('infra-host-token-once')).toBeVisible();
        const token = (await issued.getByTestId('infra-host-token-value').textContent()) ?? '';
        expect(token.length, 'the issued token').toBeGreaterThan(20);
        const listed = (await admin.data<HostToken[]>('/admin/host-agents/tokens')).find(
          (row) => String(row.name) === name,
        );
        expect(listed, 'the issued token in the list').toBeDefined();
        tokenId = listed?.token_id ?? null;
        expect(token.startsWith(listed?.prefix ?? '?'), 'the token starts with its prefix').toBe(
          true,
        );
        expect(JSON.stringify(listed)).not.toContain(token);
        await issued.getByTestId('infra-host-token-done').click();
        await expect(issued).toBeHidden();
        expect(await secretTraces(page, token), 'the token after the drawer closed').toEqual([]);
        await page.reload();
        await expect(page.getByTestId('infra-host-tokens')).toBeVisible();
        expect(await secretTraces(page, token), 'the token after a reload').toEqual([]);
        // Revoke from the list.
        const row = page.getByTestId('infra-host-tokens').locator('tr').filter({ hasText: name });
        await row.getByTestId('row-actions-more').click();
        await page.getByTestId('row-actions-menu').getByTestId('infra-host-token-revoke').click();
        await page.getByTestId('admin-confirm-ok').click();
        await expect(row.getByTestId('infra-host-token-state')).toHaveText(
          t('infra:hostAdmin.token.stateValue.revoked'),
          { timeout: 30_000 },
        );
        tokenId = null;
      } finally {
        if (tokenId !== null) {
          await admin.request('DELETE', `/admin/host-agents/tokens/${tokenId}`, {
            expect: [204, 404],
          });
        }
      }
    },
  );

  test(
    'T-E2E-infra-5 the install command and configuration are the server answer for the chosen options',
    { annotation: [REQ_HOST] },
    async ({ page, apiAs }) => {
      const admin = await apiAs('admin');
      await openTab(page, 'hosts', 'infra-host-install');
      const install = page.getByTestId('infra-host-install');
      await install.getByTestId('infra-host-install-server').fill('argos.example.test:9100');
      await install.getByTestId('infra-host-install-env').fill('prod');
      await install.getByTestId('infra-host-install-ec2').check();
      const command = install.getByTestId('infra-host-install-command');
      await expect(command).toContainText('argos.example.test:9100', { timeout: 30_000 });
      const answer = await admin.data<{ install_command: string; config: string }>(
        '/admin/host-agents/config',
        { server: 'argos.example.test:9100', env: 'prod', process: ['java'], ec2: 'true' },
      );
      await expect(command).toContainText(answer.install_command.split('\n')[0] ?? '');
      await expect(install.getByTestId('infra-host-install-config')).toContainText(
        answer.config.split('\n')[0] ?? '',
      );
    },
  );

  test(
    'T-E2E-infra-7 remote settings: Default in the profiles and the remote install command is the server answer',
    { annotation: [REQ_REMOTE] },
    async ({ page, apiAs }) => {
      const admin = await apiAs('admin');
      await openTab(page, 'hosts', 'infra-host-profiles');
      await expect(
        page.getByTestId('infra-host-profiles').locator('[data-built-in="true"]'),
      ).toHaveCount(1, { timeout: 30_000 });
      const install = page.getByTestId('infra-host-install');
      await install.getByTestId('infra-host-install-mode-remote').click();
      await install.getByTestId('infra-host-install-remote-server').fill('argos.example.test:9100');
      await install.getByTestId('infra-host-install-api-url').fill('https://argos.example.test');
      await install.getByTestId('infra-host-install-log-roots').fill('/srv/app');
      const command = install.getByTestId('infra-host-install-remote-command');
      await expect(command).toContainText('--api-url https://argos.example.test', {
        timeout: 30_000,
      });
      const answer = await admin.data<{ install_command: string; config: string }>(
        '/admin/host-agents/config',
        {
          server: 'argos.example.test:9100',
          api_url: 'https://argos.example.test',
          allow_log_root: ['/srv/app'],
        },
      );
      await expect(command).toContainText(answer.install_command.split('\n')[0] ?? '');
      await expect(install.getByTestId('infra-host-install-remote-config')).toContainText(
        answer.config.split('\n')[0] ?? '',
      );
      await expect(install.getByTestId('infra-host-install-firewall-api')).toBeVisible();
    },
  );
});

test.describe('one-command install (C-346)', () => {
  test.use({ role: 'admin', permissions: ['clipboard-read', 'clipboard-write'] });

  test(
    'T-E2E-infra-8 a host code made in the UI enrolls a host: the counter and the uses update live',
    { annotation: [REQ_ENROLL, SEC_ENROLL] },
    async ({ page, apiAs, session }) => {
      test.setTimeout(3 * MINUTE);
      const admin = await apiAs('admin');
      const suffix = runSuffix(session.run_id).toLowerCase();
      const name = `e2e-enroll-${suffix}`;
      // install.sh sends the lower-case host name; the server accepts [a-z0-9][a-z0-9._-]*.
      const hostName = `e2e-enroll-host-${suffix}`.replace(/[^a-z0-9._-]/g, '-');
      let codeId: string | null = null;
      let tokenId: string | null = null;
      try {
        await openTab(page, 'hosts', 'enroll-card');
        await page.getByTestId('enroll-add-hosts').click();
        const drawer = page.getByTestId('enroll-host-drawer');
        await drawer.getByTestId('enroll-form-name').fill(name);
        await drawer.getByTestId('enroll-form-max-uses').fill('2');
        await expect(drawer.getByTestId('enroll-form-api-url')).toHaveValue(
          new URL(page.url()).origin,
        );
        await drawer.getByTestId('enroll-form-submit').click();
        const created = drawer.getByTestId('enroll-created');
        await expect(created).toBeVisible({ timeout: 30_000 });
        await expect(created.getByTestId('enroll-once')).toBeVisible();
        // Copied as an administrator would, then read back from the clipboard.
        await created.getByTestId('enroll-command-copy').click();
        await expect(created.getByTestId('enroll-command-copy-status')).toHaveText(
          t('admin:enroll.command.copied'),
        );
        const command = (await page.evaluate(() => navigator.clipboard.readText())).trim();
        expect(command).toContain(`--url ${new URL(page.url()).origin}`);
        const code = /--code (argos_e_[A-Z2-7]{32})/.exec(command)?.[1] ?? '';
        expect(code, 'the code in the copied command').not.toBe('');
        const listed = (
          await admin.data<EnrollmentCode[]>('/admin/enrollment-codes', { kind: 'host' })
        ).find((row) => String(row.name) === name);
        expect(listed, 'the new code in the list').toBeDefined();
        codeId = listed?.id ?? null;
        expect(code.startsWith(listed?.code_prefix ?? '?'), 'the code starts with its prefix').toBe(
          true,
        );
        expect(JSON.stringify(listed)).not.toContain(code);
        const counter = drawer.getByTestId('enroll-counter-used');
        await expect(counter).toHaveAttribute('data-used', '0');
        // As a host would: no session cookie, no CSRF header.
        const host = new ApiSession(session.stack_url);
        const enrolled = await host.request<{ data?: { token?: string; kind?: string } }>(
          'POST',
          '/enroll',
          {
            body: {
              code,
              kind: 'host',
              host_name: hostName,
              os: 'rocky9.5',
              arch: 'amd64',
              package: 'rpm',
            },
          },
        );
        expect(enrolled.status).toBe(200);
        expect(enrolled.headers.get('cache-control') ?? '').toContain('no-store');
        expect(enrolled.body?.data?.kind).toBe('host');
        const token = enrolled.body?.data?.token ?? '';
        expect(token.length, 'the issued host token').toBeGreaterThan(20);
        // The drawer follows without a reload.
        await expect(counter).toHaveAttribute('data-used', '1', { timeout: 30_000 });
        await expect(counter).toHaveText(
          t('admin:enroll.live.hostUsed_other', 'en', { used: '1', count: '2' }),
        );
        const use = drawer.getByTestId('enroll-use').filter({ hasText: hostName });
        await expect(use).toBeVisible({ timeout: 30_000 });
        await expect(use.getByTestId('enroll-use-result')).toHaveAttribute('data-result', 'issued');
        const uses = await admin.data<EnrollmentUse[]>(
          `/admin/enrollment-codes/${String(codeId)}/uses`,
        );
        tokenId = uses.find((row) => String(row.host_name) === hostName)?.host_token_id ?? null;
        expect(tokenId, 'the host token of the use').not.toBeNull();
        // Closed: the code is gone from the page and its storage; the table counts the use.
        await page.getByTestId('enroll-done').click();
        await expect(drawer).toBeHidden();
        expect(await secretTraces(page, code), 'the code after the drawer closed').toEqual([]);
        expect(await secretTraces(page, token), 'the host token in the page').toEqual([]);
        const row = page.locator(
          `[data-table-id="enroll-codes"] [data-row-key="${String(codeId)}"]`,
        );
        await expect(row.getByTestId('enroll-code-used')).toHaveText('1 / 2', { timeout: 30_000 });
        await page.reload();
        await expect(page.getByTestId('enroll-card')).toBeVisible();
        expect(await secretTraces(page, code), 'the code after a reload').toEqual([]);
      } finally {
        if (codeId !== null) {
          await admin.request('DELETE', `/admin/enrollment-codes/${codeId}`, {
            expect: [200, 404, 409],
          });
        }
        if (tokenId !== null) {
          await admin.request('DELETE', `/admin/host-agents/tokens/${tokenId}`, {
            expect: [204, 404],
          });
        }
      }
    },
  );
});

test.describe('infrastructure screens for a viewer (C-336)', () => {
  test.use({ role: 'viewer' });

  test(
    'T-E2E-infra-6 a viewer has no integrations screen and no install link',
    { annotation: [REQ_HOST] },
    async ({ page }) => {
      await page.goto('/admin/integrations?tab=hosts');
      await expect(page.getByTestId('route-forbidden')).toBeVisible();
      await page.goto('/hosts');
      await expectShell(page);
      await expect(page.getByTestId('infra-hosts-page')).toBeVisible();
      await expect(page.getByTestId('infra-hosts-install-link')).toHaveCount(0);
      await expect(page.getByTestId('infra-hosts-empty-install')).toHaveCount(0);
    },
  );
});
