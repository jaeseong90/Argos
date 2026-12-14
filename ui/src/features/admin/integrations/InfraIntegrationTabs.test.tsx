// SPDX-License-Identifier: Apache-2.0
//
// T-UI-620~639: Administration > Integrations, the tabs AWS accounts, Kafka clusters and host
// agents (docs/27 §4.6, ADR-0011 C-333, C-334, C-335, C-336, SEC-141, SEC-142): the tab kept in the URL;
// AWS accounts with status, what was found, the run-time cost (pending, within the cap, capped with
// what was dropped), the region health with the IAM action that failed, the form (validation, the
// connection test with fake keys failing with the translated reason, the estimate against the cap,
// the 422 cost_limit refusal, the secret write-only: never shown, never sent again empty), delete
// after confirmation; Kafka clusters with their state and the reason of an unreachable
// cluster, the form (bootstrap and SASL validation, IAM only with SASL_SSL, watched topics, teams)
// and its connection test naming the failing step; host agents: a token shown once at issue and
// never again, revoke with confirmation, retire and reactivate a host, the install command and the
// collector configuration from the server for the chosen options. Collected strings are text.
// Requirements (test/README.md §5): { type: 'req', description: 'C-333' }, { type: 'req', description: 'C-334' }, { type: 'req', description: 'C-335' }, { type: 'req', description: 'C-336' }, { type: 'req', description: 'SEC-141' }, { type: 'req', description: 'SEC-142' }
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  noContent,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../../../test/renderApp';
import { HOST_NGINX_MAX, isNginxStatusUrl } from '../../../api/admin/hostAgents';
import {
  findInjectedMarkup,
  XSS_PAYLOADS,
  xssFired,
} from '../../../components/testing/xssPayloads';
import enInfra from '../../../locales/en/infra.json';
import enIntegrations from '../../../locales/en/integrations.json';
import {
  AWS_ACCOUNT_ID,
  awsAccount,
  awsTestResult,
  costView,
  HOST_DOWN,
  HOST_ROCKY,
  hostAgentConfig,
  hostAgentRow,
  hostToken,
  inventory,
  KAFKA_CONFIG_ID,
  kafkaConfig,
  kafkaHealth,
  kafkaTestResult,
  TOKEN_ID,
} from '../../infra/testing/fixtures';

let stub: ApiStub;
const FIND = { timeout: 5000 };
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
const FAKE_KEY_ID = 'AKIAFAKEFAKEFAKEFAKE';
const FAKE_SECRET = 'fakeFAKEfakeFAKEfakeFAKEfakeFAKEfakeFAKE';
const ISSUED_TOKEN = 'argos_h_ab12_9f8e7d6c5b4a39281706f5e4d3c2b1a0';

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on('GET /api/v1/teams', () =>
    envelope([
      {
        id: 'aaaaaaaa-0000-4000-8000-000000000001',
        name: 'Payments',
        description: null,
        member_count: 3,
        mine: false,
        app_ids: [],
      },
    ]),
  );
  stub.on('GET /api/v1/admin/aws-accounts', () => envelope([awsAccount()]));
  stub.on('GET /api/v1/admin/kafka-clusters', () => envelope([kafkaConfig()]));
  stub.on('GET /api/v1/admin/host-agents/tokens', () => envelope([hostToken()]));
  stub.on('GET /api/v1/admin/host-agents', () =>
    envelope([
      hostAgentRow(HOST_ROCKY, 'rocky-web-1'),
      hostAgentRow(HOST_DOWN, 'rocky-db-1', { up: false }),
    ]),
  );
  stub.on('GET /api/v1/admin/host-agents/config', () => envelope(hostAgentConfig()));
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(window, '__xss');
});

async function openTab(tab: 'aws' | 'kafka' | 'hosts', testId: string) {
  signedIn(stub, { roles: ['admin'] });
  const app = renderApp(`/admin/integrations?tab=${tab}`);
  const panel = await screen.findByTestId(testId, {}, FIND);
  return { app, panel };
}

function lastBody(route: string): Record<string, unknown> {
  const calls = stub.calls(route);
  const last = calls[calls.length - 1];
  if (last === undefined) throw new Error(`no ${route}`);
  return last.body as Record<string, unknown>;
}

function type(testId: string, value: string): void {
  fireEvent.change(screen.getByTestId(testId), { target: { value } });
}

/** Every value a storage holds, joined. */
function storedValues(storage: Storage): string {
  const out: string[] = [];
  for (let i = 0; i < storage.length; i += 1) {
    const key = storage.key(i);
    if (key !== null) out.push(key, storage.getItem(key) ?? '');
  }
  return out.join('\n');
}

async function openRowMenu(row: HTMLElement): Promise<HTMLElement> {
  fireEvent.click(within(row).getByTestId('row-actions-more'));
  return screen.findByTestId('row-actions-menu', {}, FIND);
}

describe('T-UI-620 integration tabs', () => {
  it('T-UI-620 the tabs keep the kind in the URL and only the chosen panel is rendered', async () => {
    const { app } = await openTab('aws', 'infra-aws-tab');
    expect(screen.getByTestId('integrations-tab-aws')).toHaveAttribute('aria-selected', 'true');
    expect(screen.queryByTestId('infra-kafka-admin-tab')).toBeNull();
    fireEvent.click(screen.getByTestId('integrations-tab-kafka'));
    await screen.findByTestId('infra-kafka-admin-tab', {}, FIND);
    expect(app.url()).toBe('/admin/integrations?tab=kafka');
    expect(screen.queryByTestId('infra-aws-tab')).toBeNull();
    fireEvent.click(screen.getByTestId('integrations-tab-hosts'));
    await screen.findByTestId('infra-host-tokens', {}, FIND);
    expect(app.url()).toBe('/admin/integrations?tab=hosts');
    for (const id of ['databases', 'aws', 'kafka', 'hosts']) {
      expect(screen.getByTestId(`integrations-tab-${id}`)).toHaveTextContent(
        enInfra.integrationTabs[id as 'databases'],
      );
    }
  });
});

describe('T-UI-621~628 AWS accounts', () => {
  function accountRow(): HTMLElement {
    const row = document.querySelector<HTMLElement>(`tr[data-account-id="${AWS_ACCOUNT_ID}"]`);
    if (row === null) throw new Error('account row not shown');
    return row;
  }

  it('T-UI-621 lists the account with status, what was found and the cost within the cap; the region health names the IAM action', async () => {
    const { panel } = await openTab('aws', 'infra-aws-tab');
    await waitFor(() => {
      expect(panel).toHaveAttribute('data-state', 'ready');
    }, FIND);
    const row = accountRow();
    expect(row).toHaveTextContent('prod-aws');
    expect(within(row).getByTestId('infra-aws-found')).toHaveTextContent('12');
    const cost = within(row).getByTestId('infra-aws-cost');
    expect(cost).toHaveAttribute('data-status', 'ok');
    expect(cost).toHaveTextContent('$12.5 of $50');
    expect(within(row).queryByTestId('infra-aws-cost-limited')).toBeNull();
    fireEvent.click(within(row).getByTestId('infra-aws-status'));
    const health = await screen.findByTestId('infra-aws-health', {}, FIND);
    const items = within(health).getAllByTestId('infra-aws-item');
    expect(items.length).toBe(2);
    expect(within(health).getByTestId('infra-aws-permission')).toHaveTextContent(
      'cloudwatch:GetMetricData',
    );
    expect(health).toHaveTextContent(enIntegrations.reason.aws_access_denied);
    // The secret is never part of a response the screen shows.
    expect(document.body).not.toHaveTextContent(FAKE_SECRET);
  });

  it('T-UI-622 a capped account says what it wanted and what was left out; a new one says it is not measured yet', async () => {
    stub.on('GET /api/v1/admin/aws-accounts', () =>
      envelope([
        awsAccount({
          cost: costView({
            status: 'cost_limited',
            estimate_usd: 49.5,
            requested_usd: 80,
            dropped_per_poll: 120,
            dropped_targets: 6,
          }),
        }),
        awsAccount({
          id: '99999999-2222-4333-8444-555555555555',
          name: 'staging-aws',
          cost: costView({ status: 'pending', checked_at: null }),
          inventory: inventory({ instances: 0, metrics_per_poll: 0 }),
          region_status: [],
        }),
      ]),
    );
    const { panel } = await openTab('aws', 'infra-aws-tab');
    await waitFor(() => {
      expect(panel).toHaveAttribute('data-state', 'ready');
    }, FIND);
    const capped = within(accountRow()).getByTestId('infra-aws-cost');
    expect(capped).toHaveAttribute('data-status', 'cost_limited');
    const limited = within(capped).getByTestId('infra-aws-cost-limited');
    expect(limited).toHaveTextContent('$80');
    expect(limited).toHaveTextContent('120');
    expect(limited).toHaveTextContent('6');
    const pending = document
      .querySelector('tr[data-account-id="99999999-2222-4333-8444-555555555555"]')
      ?.querySelector('[data-testid="infra-aws-cost"]');
    expect(pending).toHaveAttribute('data-status', 'pending');
  });

  it('T-UI-623 the form checks its fields before a request; fake keys fail the test with the translated reason and detail', async () => {
    stub.on('POST /api/v1/admin/aws-accounts/test', () => envelope(awsTestResult()));
    await openTab('aws', 'infra-aws-tab');
    fireEvent.click(await screen.findByTestId('infra-aws-add', {}, FIND));
    const form = await screen.findByTestId('infra-aws-form', {}, FIND);
    fireEvent.click(within(form).getByTestId('infra-aws-test'));
    await waitFor(() => {
      expect(form).toHaveTextContent(enInfra.aws.form.error.name);
    }, FIND);
    expect(stub.calls('POST /api/v1/admin/aws-accounts/test')).toHaveLength(0);
    type('infra-aws-name', 'prod-aws');
    type('infra-aws-access-key-id', 'not-a-key');
    type('infra-aws-regions', 'ap-northeast-2, nowhere');
    expect(form).toHaveTextContent(enInfra.aws.form.error.accessKeyFormat);
    expect(form).toHaveTextContent(enInfra.aws.form.error.regionFormat);
    type('infra-aws-access-key-id', FAKE_KEY_ID);
    type('infra-aws-secret', FAKE_SECRET);
    type('infra-aws-regions', 'ap-northeast-2');
    fireEvent.click(within(form).getByTestId('infra-aws-test'));
    const result = await screen.findByTestId('infra-aws-test-result', {}, FIND);
    expect(result).toHaveAttribute('data-ok', 'false');
    expect(within(result).getByTestId('infra-aws-test-reason')).toHaveTextContent(
      enIntegrations.reason.aws_auth_failed,
    );
    expect(result).toHaveTextContent('The security token included in the request is invalid.');
    const body = lastBody('POST /api/v1/admin/aws-accounts/test');
    expect(body.access_key_id).toBe(FAKE_KEY_ID);
    expect(body.secret_access_key).toBe(FAKE_SECRET);
    expect(body.regions).toEqual(['ap-northeast-2']);
    expect(body.services).toEqual(['ec2', 'msk']);
  });

  it('T-UI-624 the estimate follows the CloudWatch interval against the cap; a 422 cost_limit says by how much', async () => {
    stub.on('POST /api/v1/admin/aws-accounts/test', () =>
      envelope(
        awsTestResult({
          ok: true,
          aws_account: '123456789012',
          estimate_usd: 12.5,
          inventory: inventory({ metrics_per_poll: 2000 }),
          steps: [],
        }),
      ),
    );
    stub.on('POST /api/v1/admin/aws-accounts', () =>
      errorBody(422, 'cost_limit', {
        details: [
          { field: 'monthly_cost_limit_usd', reason: 'estimate_usd:120.00>limit_usd:50.00' },
        ],
      }),
    );
    await openTab('aws', 'infra-aws-tab');
    fireEvent.click(await screen.findByTestId('infra-aws-add', {}, FIND));
    const form = await screen.findByTestId('infra-aws-form', {}, FIND);
    expect(within(form).getByTestId('infra-aws-estimate')).toHaveTextContent(
      enInfra.aws.form.estimateUnknown,
    );
    type('infra-aws-name', 'prod-aws');
    type('infra-aws-access-key-id', FAKE_KEY_ID);
    type('infra-aws-secret', FAKE_SECRET);
    type('infra-aws-regions', 'ap-northeast-2');
    type('infra-aws-cost-limit', '50');
    fireEvent.click(within(form).getByTestId('infra-aws-test'));
    await screen.findByTestId('infra-aws-test-result', {}, FIND);
    // 2000 metrics every 60 s cost more than the cap of $50; every 3600 s much less.
    type('infra-aws-cloudwatch-interval', '60');
    await waitFor(() => {
      expect(within(form).getByTestId('infra-aws-estimate')).toHaveClass('infra-bad');
    }, FIND);
    type('infra-aws-cloudwatch-interval', '3600');
    await waitFor(() => {
      expect(within(form).getByTestId('infra-aws-estimate')).not.toHaveClass('infra-bad');
    }, FIND);
    type('infra-aws-cloudwatch-interval', '60');
    fireEvent.click(within(form).getByTestId('infra-aws-save'));
    const refused = await screen.findByTestId('infra-aws-cost-refused', {}, FIND);
    expect(refused).toHaveTextContent('$120');
    expect(refused).toHaveTextContent('$50');
  });

  it('T-UI-625 editing keeps the stored secret: never shown, not sent when left empty, and the saved connection is tested as it is', async () => {
    stub.on(`PUT /api/v1/admin/aws-accounts/${AWS_ACCOUNT_ID}`, () => envelope(awsAccount()));
    stub.on(`POST /api/v1/admin/aws-accounts/${AWS_ACCOUNT_ID}/test`, () =>
      envelope(awsTestResult({ ok: true, aws_account: '123456789012', steps: [] })),
    );
    const { panel } = await openTab('aws', 'infra-aws-tab');
    await waitFor(() => {
      expect(panel).toHaveAttribute('data-state', 'ready');
    }, FIND);
    fireEvent.click(within(accountRow()).getByTestId('infra-aws-edit'));
    const form = await screen.findByTestId('infra-aws-form', {}, FIND);
    expect(screen.getByTestId('infra-aws-secret')).toHaveValue('');
    expect(screen.getByTestId('infra-aws-access-key-id')).toHaveValue('');
    expect(screen.getByTestId('infra-aws-name')).toHaveValue('prod-aws');
    fireEvent.click(within(form).getByTestId('infra-aws-test'));
    await screen.findByTestId('infra-aws-test-result', {}, FIND);
    expect(stub.calls(`POST /api/v1/admin/aws-accounts/${AWS_ACCOUNT_ID}/test`)).toHaveLength(1);
    expect(screen.getByTestId('infra-aws-tested-saved')).toBeInTheDocument();
    type('infra-aws-cost-limit', '80');
    fireEvent.click(within(form).getByTestId('infra-aws-save'));
    await waitFor(() => {
      expect(stub.calls(`PUT /api/v1/admin/aws-accounts/${AWS_ACCOUNT_ID}`)).toHaveLength(1);
    }, FIND);
    const body = lastBody(`PUT /api/v1/admin/aws-accounts/${AWS_ACCOUNT_ID}`);
    expect(body).not.toHaveProperty('secret_access_key');
    expect(body).not.toHaveProperty('access_key_id');
    expect(body.monthly_cost_limit_usd).toBe(80);
    expect(body.ec2_tag_filters).toEqual({ Environment: 'prod' });
  });

  it('T-UI-626 delete names the account and asks first', async () => {
    stub.on(`DELETE /api/v1/admin/aws-accounts/${AWS_ACCOUNT_ID}`, () => noContent());
    const { panel } = await openTab('aws', 'infra-aws-tab');
    await waitFor(() => {
      expect(panel).toHaveAttribute('data-state', 'ready');
    }, FIND);
    const menu = await openRowMenu(accountRow());
    fireEvent.click(within(menu).getByTestId('infra-aws-delete'));
    const ok = await screen.findByTestId('admin-confirm-ok', {}, FIND);
    expect(screen.getByTestId('infra-aws-delete-name')).toHaveTextContent('prod-aws');
    expect(stub.calls(`DELETE /api/v1/admin/aws-accounts/${AWS_ACCOUNT_ID}`)).toHaveLength(0);
    fireEvent.click(ok);
    await waitFor(() => {
      expect(stub.calls(`DELETE /api/v1/admin/aws-accounts/${AWS_ACCOUNT_ID}`)).toHaveLength(1);
    }, FIND);
  });

  it('T-UI-627 the empty list explains AWS and offers to add an account', async () => {
    stub.on('GET /api/v1/admin/aws-accounts', () => envelope([]));
    const { panel } = await openTab('aws', 'infra-aws-tab');
    await waitFor(() => {
      expect(panel).toHaveAttribute('data-state', 'empty');
    }, FIND);
    expect(screen.getByTestId('infra-aws-empty')).toBeInTheDocument();
  });

  it('T-UI-628 collected names, tags and test details render as text', async () => {
    stub.on('GET /api/v1/admin/aws-accounts', () =>
      envelope([
        awsAccount({
          name: XSS,
          ec2_tag_filters: { Environment: XSS },
          flow_watch_clusters: [XSS],
        }),
      ]),
    );
    const { panel } = await openTab('aws', 'infra-aws-tab');
    await waitFor(() => {
      expect(panel).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(accountRow()).toHaveTextContent(XSS);
    expect(findInjectedMarkup(accountRow())).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

describe('T-UI-629~633 Kafka clusters', () => {
  function clusterRow(): HTMLElement {
    const row = document.querySelector<HTMLElement>(`tr[data-cluster-id="${KAFKA_CONFIG_ID}"]`);
    if (row === null) throw new Error('cluster row not shown');
    return row;
  }

  it('T-UI-629 lists the clusters with their state; an unreachable one says why', async () => {
    stub.on('GET /api/v1/admin/kafka-clusters', () =>
      envelope([
        kafkaConfig({
          health: kafkaHealth({
            state: 'critical',
            reason: 'kafka_unreachable',
            hint: 'Check the bootstrap servers and the firewall.',
            last_ok_at: null,
          }),
        }),
      ]),
    );
    const { panel } = await openTab('kafka', 'infra-kafka-admin-tab');
    await waitFor(() => {
      expect(panel).toHaveAttribute('data-state', 'ready');
    }, FIND);
    const row = clusterRow();
    expect(row).toHaveTextContent('orders-kafka');
    expect(within(row).getByTestId('infra-kafka-admin-status')).toHaveAttribute(
      'data-state',
      'critical',
    );
    expect(within(row).getByTestId('infra-kafka-admin-reason')).toHaveTextContent(
      enInfra.reason.kafka_unreachable,
    );
    expect(document.body).not.toHaveTextContent('argos-monitor-password');
  });

  it('T-UI-630 the form checks bootstrap servers, the SASL user and IAM only with SASL_SSL before a request', async () => {
    await openTab('kafka', 'infra-kafka-admin-tab');
    fireEvent.click(await screen.findByTestId('infra-kafka-admin-add', {}, FIND));
    const form = await screen.findByTestId('infra-kafka-admin-form', {}, FIND);
    type('infra-kafka-admin-name', 'orders-kafka');
    type('infra-kafka-admin-bootstrap', 'b-1.kafka.internal');
    fireEvent.click(within(form).getByTestId('infra-kafka-admin-test'));
    await waitFor(() => {
      expect(form).toHaveTextContent(enInfra.kafkaAdmin.error.bootstrapFormat);
    }, FIND);
    expect(form).toHaveTextContent(enInfra.kafkaAdmin.error.username);
    expect(form).toHaveTextContent(enInfra.kafkaAdmin.error.password);
    fireEvent.change(screen.getByTestId('infra-kafka-admin-mechanism'), {
      target: { value: 'aws_msk_iam' },
    });
    fireEvent.change(screen.getByTestId('infra-kafka-admin-protocol'), {
      target: { value: 'sasl_plaintext' },
    });
    expect(form).toHaveTextContent(enInfra.kafkaAdmin.error.iamNeedsSsl);
    expect(stub.calls('POST /api/v1/admin/kafka-clusters/test')).toHaveLength(0);
  });

  it('T-UI-631 the connection test names the step that failed and the translated reason', async () => {
    stub.on('POST /api/v1/admin/kafka-clusters/test', () => envelope(kafkaTestResult()));
    await openTab('kafka', 'infra-kafka-admin-tab');
    fireEvent.click(await screen.findByTestId('infra-kafka-admin-add', {}, FIND));
    const form = await screen.findByTestId('infra-kafka-admin-form', {}, FIND);
    type('infra-kafka-admin-name', 'orders-kafka');
    type('infra-kafka-admin-bootstrap', 'b-1.kafka.internal:9096, b-2.kafka.internal:9096');
    type('infra-kafka-admin-username', 'argos-monitor');
    type('infra-kafka-admin-password', 'argos-monitor-password');
    fireEvent.click(within(form).getByTestId('infra-kafka-admin-test'));
    const result = await screen.findByTestId('infra-kafka-admin-test-result', {}, FIND);
    expect(result).toHaveAttribute('data-status', 'failed');
    expect(within(result).getByTestId('infra-kafka-admin-test-reason')).toHaveTextContent(
      enInfra.reason.kafka_unreachable,
    );
    const steps = within(result).getAllByTestId('infra-kafka-admin-test-step');
    expect(steps[0]).toHaveAttribute('data-status', 'failed');
    expect(steps[0]).toHaveTextContent('Connection to node -1 could not be established');
    const body = lastBody('POST /api/v1/admin/kafka-clusters/test').cluster as Record<
      string,
      unknown
    >;
    expect(body.bootstrap_servers).toEqual(['b-1.kafka.internal:9096', 'b-2.kafka.internal:9096']);
    expect(body.security_protocol).toBe('sasl_ssl');
    expect(body.sasl_mechanism).toBe('scram_sha_512');
    expect(body.password).toBe('argos-monitor-password');
  });

  it('T-UI-632 watched topics and teams go to the request; the stored password is not sent again', async () => {
    stub.on(`PUT /api/v1/admin/kafka-clusters/${KAFKA_CONFIG_ID}`, () => envelope(kafkaConfig()));
    const { panel } = await openTab('kafka', 'infra-kafka-admin-tab');
    await waitFor(() => {
      expect(panel).toHaveAttribute('data-state', 'ready');
    }, FIND);
    fireEvent.click(within(clusterRow()).getByTestId('infra-kafka-admin-edit'));
    const form = await screen.findByTestId('infra-kafka-admin-form', {}, FIND);
    expect(screen.getByTestId('infra-kafka-admin-password')).toHaveValue('');
    fireEvent.click(within(form).getByTestId('infra-kafka-admin-watched-add'));
    const rows = within(form).getAllByTestId('infra-kafka-admin-watched-row');
    expect(rows).toHaveLength(2);
    fireEvent.change(
      within(rows[1] as HTMLElement).getByTestId('infra-kafka-admin-watched-topic'),
      {
        target: { value: 'payments' },
      },
    );
    fireEvent.change(within(rows[1] as HTMLElement).getByTestId('infra-kafka-admin-watched-idle'), {
      target: { value: '900' },
    });
    fireEvent.click(within(form).getByRole('checkbox', { name: 'Payments' }));
    fireEvent.click(within(form).getByTestId('infra-kafka-admin-save'));
    await waitFor(() => {
      expect(stub.calls(`PUT /api/v1/admin/kafka-clusters/${KAFKA_CONFIG_ID}`)).toHaveLength(1);
    }, FIND);
    const body = lastBody(`PUT /api/v1/admin/kafka-clusters/${KAFKA_CONFIG_ID}`);
    expect(body).not.toHaveProperty('password');
    expect(body.watched_topics).toEqual([
      { topic: 'orders', max_idle_seconds: 600 },
      { topic: 'payments', max_idle_seconds: 900 },
    ]);
    expect(body.team_ids).toEqual(['aaaaaaaa-0000-4000-8000-000000000001']);
  });

  it('T-UI-633 collected names, servers and test details render as text', async () => {
    stub.on('GET /api/v1/admin/kafka-clusters', () =>
      envelope([
        kafkaConfig({
          name: XSS,
          bootstrap_servers: [XSS],
          health: kafkaHealth({ state: 'critical', detail: XSS, reason: 'kafka_error' }),
        }),
      ]),
    );
    const { panel } = await openTab('kafka', 'infra-kafka-admin-tab');
    await waitFor(() => {
      expect(panel).toHaveAttribute('data-state', 'ready');
    }, FIND);
    expect(clusterRow()).toHaveTextContent(XSS);
    expect(findInjectedMarkup(clusterRow())).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

describe('T-UI-634~639 host agents', () => {
  it('T-UI-634 a token is shown once at issue and never again after closing', async () => {
    stub.on('POST /api/v1/admin/host-agents/tokens', () =>
      envelope({
        token_id: '44444444-4444-4555-8666-777777777777',
        name: 'rocky-new',
        prefix: 'argos_h_ab12',
        token: ISSUED_TOKEN,
        expires_at: '2027-12-13T00:00:00.000Z',
        collector_address: 'argos.internal:9100',
      }),
    );
    await openTab('hosts', 'infra-host-tokens');
    fireEvent.click(await screen.findByTestId('infra-host-token-issue', {}, FIND));
    await screen.findByTestId('infra-host-token-form', {}, FIND);
    fireEvent.click(screen.getByTestId('infra-host-token-submit'));
    expect(stub.calls('POST /api/v1/admin/host-agents/tokens')).toHaveLength(0);
    type('infra-host-token-name', 'rocky-new');
    fireEvent.click(screen.getByTestId('infra-host-token-submit'));
    const issued = await screen.findByTestId('infra-host-token-issued', {}, FIND);
    expect(within(issued).getByTestId('infra-host-token-value')).toHaveTextContent(ISSUED_TOKEN);
    expect(within(issued).getByTestId('infra-host-token-once')).toHaveTextContent(
      enInfra.hostAdmin.token.once,
    );
    expect(lastBody('POST /api/v1/admin/host-agents/tokens')).toEqual({
      name: 'rocky-new',
      expires_in_days: 365,
    });
    // Nothing keeps the token outside the drawer's state.
    expect(storedValues(window.localStorage)).not.toContain(ISSUED_TOKEN);
    expect(storedValues(window.sessionStorage)).not.toContain(ISSUED_TOKEN);
    expect(window.location.href).not.toContain(ISSUED_TOKEN);
    fireEvent.click(within(issued).getByTestId('infra-host-token-done'));
    await waitFor(() => {
      expect(screen.queryByTestId('infra-host-token-issued')).toBeNull();
    }, FIND);
    expect(document.body).not.toHaveTextContent(ISSUED_TOKEN);
  });

  it('T-UI-635 revoking a token asks first and then calls the server', async () => {
    stub.on(`DELETE /api/v1/admin/host-agents/tokens/${TOKEN_ID}`, () => noContent());
    const tokens = await openTab('hosts', 'infra-host-tokens');
    const state = await within(tokens.panel).findByTestId('infra-host-token-state', {}, FIND);
    const row = state.closest('tr') as HTMLElement;
    const menu = await openRowMenu(row);
    fireEvent.click(within(menu).getByTestId('infra-host-token-revoke'));
    const ok = await screen.findByTestId('admin-confirm-ok', {}, FIND);
    expect(screen.getByTestId('admin-confirm')).toHaveTextContent('argos_h_ab12');
    expect(stub.calls(`DELETE /api/v1/admin/host-agents/tokens/${TOKEN_ID}`)).toHaveLength(0);
    fireEvent.click(ok);
    await waitFor(() => {
      expect(stub.calls(`DELETE /api/v1/admin/host-agents/tokens/${TOKEN_ID}`)).toHaveLength(1);
    }, FIND);
  });

  it('T-UI-636 lists the hosts reporting through an agent, down first, and retires one after confirmation', async () => {
    stub.on(`PUT /api/v1/admin/host-agents/${HOST_DOWN}`, () =>
      envelope(hostAgentRow(HOST_DOWN, 'rocky-db-1', { up: false, state: 'retired' })),
    );
    await openTab('hosts', 'infra-host-tokens');
    const agents = await screen.findByTestId('infra-host-agents', {}, FIND);
    const links = await within(agents).findAllByTestId('infra-host-agent-link', {}, FIND);
    expect(links[0]).toHaveAttribute('href', `/hosts/${HOST_DOWN}`);
    const row = links[0]?.closest('tr') as HTMLElement;
    expect(within(row).getByTestId('infra-host-agent-status')).toHaveTextContent(
      enInfra.host.health.down,
    );
    const menu = await openRowMenu(row);
    fireEvent.click(within(menu).getByTestId('infra-host-agent-retire'));
    fireEvent.click(await screen.findByTestId('admin-confirm-ok', {}, FIND));
    await waitFor(() => {
      expect(stub.calls(`PUT /api/v1/admin/host-agents/${HOST_DOWN}`)).toHaveLength(1);
    }, FIND);
    expect(lastBody(`PUT /api/v1/admin/host-agents/${HOST_DOWN}`)).toEqual({ state: 'retired' });
  });

  it('T-UI-637 a retired host can be made active again', async () => {
    stub.on('GET /api/v1/admin/host-agents', () =>
      envelope([
        hostAgentRow(HOST_DOWN, 'rocky-db-1', {
          up: false,
          state: 'retired',
          retired_at: '2026-12-12T00:00:00.000Z',
        }),
      ]),
    );
    stub.on(`PUT /api/v1/admin/host-agents/${HOST_DOWN}`, () =>
      envelope(hostAgentRow(HOST_DOWN, 'rocky-db-1')),
    );
    await openTab('hosts', 'infra-host-tokens');
    const agents = await screen.findByTestId('infra-host-agents', {}, FIND);
    const link = await within(agents).findByTestId('infra-host-agent-link', {}, FIND);
    const menu = await openRowMenu(link.closest('tr') as HTMLElement);
    fireEvent.click(within(menu).getByTestId('infra-host-agent-reactivate'));
    await waitFor(() => {
      expect(lastBody(`PUT /api/v1/admin/host-agents/${HOST_DOWN}`)).toEqual({ state: 'active' });
    }, FIND);
  });

  it('T-UI-638 the install command and configuration come from the server for the chosen options', async () => {
    await openTab('hosts', 'infra-host-tokens');
    const install = await screen.findByTestId('infra-host-install', {}, FIND);
    type('infra-host-install-server', 'argos.internal:9100');
    type('infra-host-install-env', 'prod');
    type('infra-host-install-nginx', 'http://127.0.0.1:8080/nginx_status');
    fireEvent.click(within(install).getByTestId('infra-host-install-ec2'));
    await waitFor(
      () => {
        const query = stub.calls('GET /api/v1/admin/host-agents/config').at(-1)?.query;
        expect(query?.get('server')).toBe('argos.internal:9100');
        expect(query?.get('env')).toBe('prod');
        expect(query?.getAll('process')).toEqual(['java']);
        expect(query?.getAll('nginx_status_url')).toEqual(['http://127.0.0.1:8080/nginx_status']);
        expect(query?.get('ec2')).toBe('true');
      },
      { timeout: 5000 },
    );
    const command = await within(install).findByTestId('infra-host-install-command', {}, FIND);
    expect(command).toHaveTextContent('--token-file /root/argos-host-token');
    expect(within(install).getByTestId('infra-host-install-config')).toHaveTextContent(
      'hostmetrics',
    );
    // An nginx address off the host itself is named before any request.
    const before = stub.calls('GET /api/v1/admin/host-agents/config').length;
    type('infra-host-install-nginx', 'http://10.0.0.5/nginx_status');
    expect(install).toHaveTextContent(
      enInfra.hostAdmin.install.nginxError.replace('{{max}}', String(HOST_NGINX_MAX)),
    );
    await new Promise((resolve) => setTimeout(resolve, 600));
    expect(stub.calls('GET /api/v1/admin/host-agents/config').length).toBe(before);
  });

  it('T-UI-638 the nginx status URL check is the server rule (HostAgentConfigRenderer.NGINX_URL)', () => {
    // Up to HostAgentTracker.MAX_NGINX pages per install.
    expect(HOST_NGINX_MAX).toBe(8);
    for (const ok of [
      'http://127.0.0.1',
      'http://localhost:8080',
      'http://[::1]:8080/nginx_status',
      'http://127.0.0.1/basic_status/v1~x',
    ]) {
      expect(isNginxStatusUrl(ok), ok).toBe(true);
    }
    for (const bad of [
      'https://127.0.0.1/nginx_status',
      'http://10.0.0.5/nginx_status',
      'http://user@127.0.0.1/',
      'http://127.0.0.1/status?full',
      'http://127.0.0.1:123456/',
      'HTTP://127.0.0.1/',
      'http:/127.0.0.1/',
      '127.0.0.1:8080/nginx_status',
    ]) {
      expect(isNginxStatusUrl(bad), bad).toBe(false);
    }
  });

  it('T-UI-638 plaintext transport warns and leaves out the TLS options', async () => {
    await openTab('hosts', 'infra-host-tokens');
    const install = await screen.findByTestId('infra-host-install', {}, FIND);
    type('infra-host-install-ca', '/etc/pki/argos-ca.pem');
    fireEvent.click(within(install).getByTestId('infra-host-install-plaintext'));
    expect(within(install).getByTestId('infra-host-install-plaintext-warning')).toBeInTheDocument();
    await waitFor(
      () => {
        const query = stub.calls('GET /api/v1/admin/host-agents/config').at(-1)?.query;
        expect(query?.get('plaintext')).toBe('true');
        expect(query?.get('ca_file')).toBeNull();
      },
      { timeout: 5000 },
    );
  });

  it('T-UI-639 collected host names, versions and OS render as text', async () => {
    stub.on('GET /api/v1/admin/host-agents', () =>
      envelope([hostAgentRow(HOST_ROCKY, XSS, { os: XSS, agent_version: XSS })]),
    );
    stub.on('GET /api/v1/admin/host-agents/tokens', () =>
      envelope([hostToken({ name: XSS, created_by: XSS })]),
    );
    await openTab('hosts', 'infra-host-tokens');
    const agents = await screen.findByTestId('infra-host-agents', {}, FIND);
    await within(agents).findByTestId('infra-host-agent-link', {}, FIND);
    expect(agents).toHaveTextContent(XSS);
    const tokens = screen.getByTestId('infra-host-tokens');
    await waitFor(() => {
      expect(tokens).toHaveTextContent(XSS);
    }, FIND);
    expect(findInjectedMarkup(agents)).toEqual([]);
    expect(findInjectedMarkup(tokens)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
