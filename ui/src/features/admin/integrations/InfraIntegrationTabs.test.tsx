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
// T-UI-669~674 (ADR-0011 C-339, C-340, C-341, LOGS-UI): a host token with its teams (at most 20)
// and an expiry or the explicit "Never expires" (an empty days field is refused); the token list
// with teams, hosts and expiry; each host's token and "Rebind" behind a confirmation that says what
// happens (unbind, or bind to another active token); the log options of the install form with the
// server's rules and the notes on CAP_DAC_READ_SEARCH and the disk queue.
// Requirements (test/README.md §5): { type: 'req', description: 'C-333' }, { type: 'req', description: 'C-334' }, { type: 'req', description: 'C-335' }, { type: 'req', description: 'C-336' }, { type: 'req', description: 'SEC-141' }, { type: 'req', description: 'SEC-142' }, { type: 'req', description: 'C-339' }, { type: 'req', description: 'C-340' }, { type: 'req', description: 'C-341' }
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
import {
  HOST_JOURNALD_UNITS_MAX,
  HOST_LOGS_MAX,
  HOST_NGINX_MAX,
  isLogLine,
  isLogPath,
  isNginxStatusUrl,
} from '../../../api/admin/hostAgents';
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

import { logProblems } from './HostAgentsTab';

let stub: ApiStub;
const FIND = { timeout: 5000 };
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';
const FAKE_KEY_ID = 'AKIAFAKEFAKEFAKEFAKE';
const FAKE_SECRET = 'fakeFAKEfakeFAKEfakeFAKEfakeFAKEfakeFAKE';
const ISSUED_TOKEN = 'argos_h_ab12_9f8e7d6c5b4a39281706f5e4d3c2b1a0'; // gitleaks:allow (fake test token)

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

  // Rule changed by LOGS-UI (ADR-0011 C-339 (3), "the no-expiry choice explicit"): no expiry is
  // the "Never expires" check box, no longer what an empty days field means (T-UI-670 checks that
  // an empty field is refused).
  it('T-UI-634 "Never expires" is the explicit choice of no expiry (the server default is 365 days)', async () => {
    stub.on('POST /api/v1/admin/host-agents/tokens', () =>
      envelope({
        token_id: '44444444-4444-4555-8666-777777777777',
        name: 'rocky-never',
        prefix: 'argos_h_ab12',
        token: ISSUED_TOKEN,
        expires_at: null,
        collector_address: null,
      }),
    );
    await openTab('hosts', 'infra-host-tokens');
    fireEvent.click(await screen.findByTestId('infra-host-token-issue', {}, FIND));
    await screen.findByTestId('infra-host-token-form', {}, FIND);
    type('infra-host-token-name', 'rocky-never');
    fireEvent.click(screen.getByTestId('infra-host-token-no-expiry'));
    expect(screen.getByTestId('infra-host-token-days')).toBeDisabled();
    expect(screen.getByTestId('infra-host-token-no-expiry-warning')).toHaveTextContent(
      enInfra.hostAdmin.token.noExpiryWarning,
    );
    fireEvent.click(screen.getByTestId('infra-host-token-submit'));
    await screen.findByTestId('infra-host-token-issued', {}, FIND);
    expect(lastBody('POST /api/v1/admin/host-agents/tokens')).toEqual({
      name: 'rocky-never',
      no_expiry: true,
    });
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

describe('T-UI-669~674 host tokens with teams and expiry, rebinding, log options', () => {
  const PAYMENTS = 'aaaaaaaa-0000-4000-8000-000000000001';
  const OTHER_TOKEN = '55555555-5555-4555-8555-555555555555';

  function issued(name: string): Response {
    return envelope({
      token_id: '44444444-4444-4555-8666-777777777777',
      name,
      prefix: 'argos_h_ab12',
      token: ISSUED_TOKEN,
      expires_at: '2027-12-14T00:00:00.000Z',
      collector_address: null,
    });
  }

  async function openIssueForm(): Promise<HTMLElement> {
    await openTab('hosts', 'infra-host-tokens');
    fireEvent.click(await screen.findByTestId('infra-host-token-issue', {}, FIND));
    return screen.findByTestId('infra-host-token-form', {}, FIND);
  }

  function lastConfigQuery(): URLSearchParams | undefined {
    return stub.calls('GET /api/v1/admin/host-agents/config').at(-1)?.query;
  }

  it('T-UI-669 a token is issued with the chosen teams (the default expiry stays 365 days)', async () => {
    stub.on('POST /api/v1/admin/host-agents/tokens', () => issued('rocky-pay'));
    const form = await openIssueForm();
    type('infra-host-token-name', 'rocky-pay');
    expect(within(form).getByTestId('infra-host-token-team-picker')).toHaveTextContent(
      enInfra.hostAdmin.token.teamsHelp.replace('{{max}}', '20'),
    );
    const teams = await within(form).findAllByTestId('infra-host-token-team', {}, FIND);
    expect(teams).toHaveLength(1);
    expect(teams[0]?.closest('label')).toHaveTextContent('Payments');
    fireEvent.click(teams[0] as HTMLElement);
    fireEvent.click(screen.getByTestId('infra-host-token-submit'));
    await screen.findByTestId('infra-host-token-issued', {}, FIND);
    expect(lastBody('POST /api/v1/admin/host-agents/tokens')).toEqual({
      name: 'rocky-pay',
      expires_in_days: 365,
      teams: [PAYMENTS],
    });
  });

  it('T-UI-669 at most 20 teams can be chosen: the others are disabled once 20 are ticked', async () => {
    stub.on('GET /api/v1/teams', () =>
      envelope(
        Array.from({ length: 21 }, (_, i) => ({
          id: `aaaaaaaa-0000-4000-8000-${String(i).padStart(12, '0')}`,
          name: `Team ${String(i)}`,
          description: null,
          member_count: 0,
          mine: false,
          app_ids: [],
        })),
      ),
    );
    const form = await openIssueForm();
    const boxes = await within(form).findAllByTestId('infra-host-token-team', {}, FIND);
    expect(boxes).toHaveLength(21);
    for (const box of boxes.slice(0, 20)) fireEvent.click(box);
    expect(boxes[20]).toBeDisabled();
    expect(boxes[0]).toBeEnabled();
  });

  it('T-UI-670 an empty expiry is refused: no expiry is only the explicit choice', async () => {
    stub.on('POST /api/v1/admin/host-agents/tokens', () => issued('rocky-x'));
    await openIssueForm();
    type('infra-host-token-name', 'rocky-x');
    type('infra-host-token-days', '');
    fireEvent.click(screen.getByTestId('infra-host-token-submit'));
    expect(await screen.findByTestId('infra-host-token-days-error', {}, FIND)).toHaveTextContent(
      enInfra.hostAdmin.token.daysError.replace('{{max}}', '3650'),
    );
    expect(stub.calls('POST /api/v1/admin/host-agents/tokens')).toHaveLength(0);
    type('infra-host-token-days', '30');
    fireEvent.click(screen.getByTestId('infra-host-token-submit'));
    await screen.findByTestId('infra-host-token-issued', {}, FIND);
    expect(lastBody('POST /api/v1/admin/host-agents/tokens')).toEqual({
      name: 'rocky-x',
      expires_in_days: 30,
    });
  });

  it('T-UI-671 the token list shows teams, bound hosts and the expiry, "Never" without one', async () => {
    stub.on('GET /api/v1/admin/host-agents/tokens', () =>
      envelope([
        hostToken({ teams: [{ id: PAYMENTS, name: 'Payments' }], hosts: 2 }),
        hostToken({
          token_id: OTHER_TOKEN,
          name: 'rocky-30d',
          prefix: 'argos_h_cd34',
          teams: [],
          hosts: 0,
          expires_at: '2027-01-13T00:00:00.000Z',
        }),
      ]),
    );
    const tokens = await openTab('hosts', 'infra-host-tokens');
    const rows = await within(tokens.panel).findAllByTestId('infra-host-token-state', {}, FIND);
    const first = rows[0]?.closest('tr') as HTMLElement;
    const second = rows[1]?.closest('tr') as HTMLElement;
    expect(within(first).getByTestId('infra-host-token-teams')).toHaveTextContent('Payments');
    expect(within(first).getByTestId('infra-host-token-expires')).toHaveTextContent(
      enInfra.hostAdmin.token.never,
    );
    expect(first).toHaveTextContent('2');
    expect(second).toHaveTextContent(enInfra.hostAdmin.token.noTeams);
    const expiry = within(second).getByTestId('infra-host-token-expires');
    expect(expiry.querySelector('time')).toHaveAttribute('datetime', '2027-01-13T00:00:00.000Z');
  });

  it('T-UI-672 each host shows its token; Rebind says what it does, Cancel sends nothing, OK unbinds', async () => {
    stub.on('GET /api/v1/admin/host-agents', () =>
      envelope([
        hostAgentRow(HOST_ROCKY, 'rocky-web-1'),
        hostAgentRow(HOST_DOWN, 'rocky-db-1', { up: false, token_id: null, bound_at: null }),
      ]),
    );
    stub.on(`POST /api/v1/admin/host-agents/${HOST_ROCKY}/rebind`, () =>
      envelope(hostAgentRow(HOST_ROCKY, 'rocky-web-1', { token_id: null, bound_at: null })),
    );
    await openTab('hosts', 'infra-host-tokens');
    const agents = await screen.findByTestId('infra-host-agents', {}, FIND);
    await waitFor(() => {
      expect(within(agents).getAllByTestId('infra-host-agent-token')[1]).toHaveTextContent(
        'argos_h_ab12',
      );
    }, FIND);
    const [down, rocky] = within(agents).getAllByTestId('infra-host-agent-link');
    expect(
      within(down?.closest('tr') as HTMLElement).getByTestId('infra-host-agent-token'),
    ).toHaveTextContent(enInfra.hostAdmin.agent.unbound);
    const row = rocky?.closest('tr') as HTMLElement;
    let menu = await openRowMenu(row);
    fireEvent.click(within(menu).getByTestId('infra-host-agent-rebind'));
    let dialog = await screen.findByTestId('admin-confirm', {}, FIND);
    expect(within(dialog).getByTestId('admin-confirm-impact')).toHaveTextContent(
      enInfra.hostAdmin.agent.rebindUnbindImpact,
    );
    expect(within(dialog).getByTestId('infra-host-rebind-host')).toHaveTextContent('rocky-web-1');
    fireEvent.click(within(dialog).getByTestId('admin-confirm-cancel'));
    await waitFor(() => {
      expect(screen.queryByTestId('admin-confirm')).toBeNull();
    }, FIND);
    expect(stub.calls(`POST /api/v1/admin/host-agents/${HOST_ROCKY}/rebind`)).toHaveLength(0);
    menu = await openRowMenu(row);
    fireEvent.click(within(menu).getByTestId('infra-host-agent-rebind'));
    dialog = await screen.findByTestId('admin-confirm', {}, FIND);
    fireEvent.click(within(dialog).getByTestId('admin-confirm-ok'));
    await waitFor(() => {
      expect(stub.calls(`POST /api/v1/admin/host-agents/${HOST_ROCKY}/rebind`)).toHaveLength(1);
    }, FIND);
    expect(lastBody(`POST /api/v1/admin/host-agents/${HOST_ROCKY}/rebind`)).toEqual({});
  });

  it('T-UI-672 Rebind to a chosen active token binds at once (other active tokens only)', async () => {
    stub.on('GET /api/v1/admin/host-agents/tokens', () =>
      envelope([
        hostToken(),
        hostToken({ token_id: OTHER_TOKEN, name: 'rocky-new', prefix: 'argos_h_cd34' }),
        hostToken({
          token_id: '66666666-6666-4666-8666-666666666666',
          name: 'old',
          prefix: 'argos_h_ef56',
          state: 'revoked',
        }),
      ]),
    );
    stub.on(`POST /api/v1/admin/host-agents/${HOST_ROCKY}/rebind`, () =>
      envelope(hostAgentRow(HOST_ROCKY, 'rocky-web-1', { token_id: OTHER_TOKEN })),
    );
    await openTab('hosts', 'infra-host-tokens');
    const agents = await screen.findByTestId('infra-host-agents', {}, FIND);
    const links = await within(agents).findAllByTestId('infra-host-agent-link', {}, FIND);
    const menu = await openRowMenu(links[1]?.closest('tr') as HTMLElement);
    fireEvent.click(within(menu).getByTestId('infra-host-agent-rebind'));
    const dialog = await screen.findByTestId('admin-confirm', {}, FIND);
    fireEvent.mouseDown(
      within(within(dialog).getByTestId('infra-host-rebind-choice')).getByRole('combobox'),
    );
    // The bound token and a revoked one are not offered.
    expect(screen.queryByTestId(`infra-host-rebind-token-${TOKEN_ID}`)).toBeNull();
    expect(
      screen.queryByTestId('infra-host-rebind-token-66666666-6666-4666-8666-666666666666'),
    ).toBeNull();
    fireEvent.click(await screen.findByTestId(`infra-host-rebind-token-${OTHER_TOKEN}`, {}, FIND));
    await waitFor(() => {
      expect(within(dialog).getByTestId('admin-confirm-impact')).toHaveTextContent(
        enInfra.hostAdmin.agent.rebindBindImpact,
      );
    }, FIND);
    fireEvent.click(within(dialog).getByTestId('admin-confirm-ok'));
    await waitFor(() => {
      expect(lastBody(`POST /api/v1/admin/host-agents/${HOST_ROCKY}/rebind`)).toEqual({
        token_id: OTHER_TOKEN,
      });
    }, FIND);
  });

  it('T-UI-676 team names, token names and host names in the token list and the rebind dialog are text', async () => {
    stub.on('GET /api/v1/teams', () =>
      envelope([
        { id: PAYMENTS, name: XSS, description: null, member_count: 1, mine: false, app_ids: [] },
      ]),
    );
    stub.on('GET /api/v1/admin/host-agents/tokens', () =>
      envelope([
        hostToken({ name: XSS, teams: [{ id: PAYMENTS, name: XSS }] }),
        hostToken({ token_id: OTHER_TOKEN, name: XSS, prefix: 'argos_h_cd34' }),
      ]),
    );
    stub.on('GET /api/v1/admin/host-agents', () => envelope([hostAgentRow(HOST_ROCKY, XSS)]));
    await openTab('hosts', 'infra-host-tokens');
    const agents = await screen.findByTestId('infra-host-agents', {}, FIND);
    const link = await within(agents).findByTestId('infra-host-agent-link', {}, FIND);
    await waitFor(() => {
      expect(within(agents).getByTestId('infra-host-agent-token')).toHaveTextContent(XSS);
    }, FIND);
    const menu = await openRowMenu(link.closest('tr') as HTMLElement);
    fireEvent.click(within(menu).getByTestId('infra-host-agent-rebind'));
    const dialog = await screen.findByTestId('admin-confirm', {}, FIND);
    expect(within(dialog).getByTestId('infra-host-rebind-host')).toHaveTextContent(XSS);
    fireEvent.mouseDown(
      within(within(dialog).getByTestId('infra-host-rebind-choice')).getByRole('combobox'),
    );
    expect(
      await screen.findByTestId(`infra-host-rebind-token-${OTHER_TOKEN}`, {}, FIND),
    ).toHaveTextContent(XSS);
    expect(findInjectedMarkup(dialog)).toEqual([]);
    expect(
      findInjectedMarkup(screen.getByTestId(`infra-host-rebind-token-${OTHER_TOKEN}`)),
    ).toEqual([]);
    fireEvent.click(within(dialog).getByTestId('admin-confirm-cancel'));
    fireEvent.click(await screen.findByTestId('infra-host-token-issue', {}, FIND));
    const form = await screen.findByTestId('infra-host-token-form', {}, FIND);
    await waitFor(() => {
      expect(within(form).getByTestId('infra-host-token-team-picker')).toHaveTextContent(XSS);
    }, FIND);
    expect(screen.getAllByTestId('infra-host-token-teams')[0]).toHaveTextContent(XSS);
    // The issue form is the screen's own <form>; inside it nothing else may be markup.
    expect(findInjectedMarkup(form).filter((f) => f !== 'element <form>')).toEqual([]);
    expect(findInjectedMarkup(screen.getByTestId('infra-host-tokens'))).toEqual([]);
    expect(findInjectedMarkup(agents)).toEqual([]);
    expect(xssFired()).toBe(false);
  });

  it('T-UI-673 the log options reach the configuration request, with the notes on permissions and the queue', async () => {
    await openTab('hosts', 'infra-host-tokens');
    const install = await screen.findByTestId('infra-host-install', {}, FIND);
    expect(within(install).queryByTestId('infra-host-install-logs-note')).toBeNull();
    type('infra-host-install-logs', '/var/log/myapp/*.log=myapp\n/opt/app/logs/**/*.log');
    type('infra-host-install-nginx-access', '/var/log/nginx/access.log');
    type('infra-host-install-nginx-error', '/var/log/nginx/error.log');
    fireEvent.click(within(install).getByTestId('infra-host-install-journald'));
    type('infra-host-install-journald-units', 'sshd.service, crond.service');
    await waitFor(
      () => {
        const query = lastConfigQuery();
        expect(query?.getAll('log')).toEqual([
          '/var/log/myapp/*.log=myapp',
          '/opt/app/logs/**/*.log',
        ]);
        expect(query?.getAll('nginx_access_log')).toEqual(['/var/log/nginx/access.log']);
        expect(query?.getAll('nginx_error_log')).toEqual(['/var/log/nginx/error.log']);
        expect(query?.get('journald')).toBe('true');
        expect(query?.getAll('journald_unit')).toEqual(['sshd.service', 'crond.service']);
      },
      { timeout: 5000 },
    );
    const note = within(install).getByTestId('infra-host-install-logs-note');
    expect(within(note).getByTestId('infra-host-install-logs-capability')).toHaveTextContent(
      'CAP_DAC_READ_SEARCH',
    );
    expect(note).toHaveTextContent('systemd-journal');
    expect(within(note).getByTestId('infra-host-install-logs-queue')).toHaveTextContent(
      '/var/lib/argos-host-agent',
    );
    // The journal alone needs no file permission: the note keeps only the journal and the queue.
    type('infra-host-install-logs', '');
    type('infra-host-install-nginx-access', '');
    type('infra-host-install-nginx-error', '');
    expect(within(install).queryByTestId('infra-host-install-logs-capability')).toBeNull();
    expect(within(install).getByTestId('infra-host-install-logs-queue')).toBeInTheDocument();
    // Units are sent only with the journal.
    fireEvent.click(within(install).getByTestId('infra-host-install-journald'));
    await waitFor(
      () => {
        const query = lastConfigQuery();
        expect(query?.get('journald')).toBeNull();
        expect(query?.getAll('journald_unit')).toEqual([]);
        expect(query?.getAll('log')).toEqual([]);
      },
      { timeout: 5000 },
    );
  });

  it('T-UI-674 the log options are checked with the server rules before any request', async () => {
    await openTab('hosts', 'infra-host-tokens');
    const install = await screen.findByTestId('infra-host-install', {}, FIND);
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/admin/host-agents/config').length).toBeGreaterThan(0);
    }, FIND);
    const before = stub.calls('GET /api/v1/admin/host-agents/config').length;
    // Every step below leaves at least one refused value, so no request may leave.
    type('infra-host-install-logs', '/var/log/app.log=nginx');
    expect(within(install).getByTestId('infra-host-install-log-error')).toHaveTextContent(
      enInfra.hostAdmin.install.logsError.replace('{{max}}', '20'),
    );
    type('infra-host-install-logs', '/proc/1/status');
    expect(within(install).getByTestId('infra-host-install-log-error')).toBeInTheDocument();
    type('infra-host-install-nginx-access', '/var/log/app.log');
    fireEvent.click(within(install).getByTestId('infra-host-install-journald'));
    type('infra-host-install-journald-units', 'bad unit/name');
    expect(within(install).getByTestId('infra-host-install-journald-error')).toBeInTheDocument();
    // The same path in two lists is refused at the later field.
    type('infra-host-install-logs', '/var/log/app.log');
    expect(within(install).queryByTestId('infra-host-install-log-error')).toBeNull();
    expect(within(install).getByTestId('infra-host-install-nginxAccess-error')).toBeInTheDocument();
    await new Promise((resolve) => setTimeout(resolve, 700));
    expect(stub.calls('GET /api/v1/admin/host-agents/config').length).toBe(before);
    // Fixing the last refusals sends the settled choices once they are all accepted.
    type('infra-host-install-nginx-access', '');
    type('infra-host-install-journald-units', 'sshd.service');
    await waitFor(
      () => {
        const query = lastConfigQuery();
        expect(query?.getAll('log')).toEqual(['/var/log/app.log']);
        expect(query?.getAll('journald_unit')).toEqual(['sshd.service']);
      },
      { timeout: 5000 },
    );
    for (const call of stub.calls('GET /api/v1/admin/host-agents/config').slice(before)) {
      expect(call.query.getAll('log')).not.toContain('/proc/1/status');
      expect(call.query.getAll('nginx_access_log')).toEqual([]);
    }
  });

  it('T-UI-674 a log option the server refuses is named at its field', async () => {
    stub.on('GET /api/v1/admin/host-agents/config', (request) =>
      request.query.getAll('log').length > 0
        ? errorBody(400, 'invalid_request', { details: [{ field: 'log', reason: 'invalid' }] })
        : envelope(hostAgentConfig()),
    );
    await openTab('hosts', 'infra-host-tokens');
    const install = await screen.findByTestId('infra-host-install', {}, FIND);
    type('infra-host-install-logs', '/var/log/app/*.log');
    expect(
      await within(install).findByTestId('infra-host-install-log-error', {}, FIND),
    ).toHaveTextContent(enInfra.hostAdmin.install.logServerError);
    expect(within(install).queryByTestId('infra-host-install-error')).toBeNull();
  });

  it('T-UI-674 the path, source and unit rules are the server rules (HostAgentConfigRenderer)', () => {
    for (const ok of [
      '/var/log/app.log',
      '/var/log/nginx/*.log',
      '/opt/app/logs/**/*.log',
      '/srv/app/log-[0-9].txt',
    ]) {
      expect(isLogPath(ok), ok).toBe(true);
    }
    for (const bad of [
      'var/log/app.log',
      '/app.log',
      '/*/log/app.log',
      '/var//log/app.log',
      '/var/log/../etc/shadow',
      '/var/log/',
      '/proc/1/status',
      '/run/app/x.log',
      '/etc/argos-host-agent/token',
      '/var/lib/argos-host-agent/queue',
      '/var/log/a b.log',
      `/var/${'a'.repeat(260)}`,
    ]) {
      expect(isLogPath(bad), bad).toBe(false);
    }
    expect(isLogLine('/var/log/app.log=myapp')).toBe(true);
    expect(isLogLine('/var/log/app.log=my-app.v2')).toBe(true);
    for (const reserved of ['java', 'nginx', 'nginx_error', 'journald']) {
      expect(isLogLine(`/var/log/app.log=${reserved}`), reserved).toBe(false);
    }
    expect(isLogLine('/var/log/app.log=MyApp')).toBe(false);
    expect(isLogLine('/var/log/app.log=')).toBe(false);
    expect(HOST_LOGS_MAX).toBe(20);
    expect(HOST_JOURNALD_UNITS_MAX).toBe(50);
    const problems = logProblems({
      logs: Array.from({ length: 21 }, (_, i) => `/var/log/a${String(i)}.log`),
      nginxAccessLogs: ['/var/log/n.log'],
      nginxErrorLogs: ['/var/log/n.log'],
      journald: true,
      journaldUnits: ['sshd.service', 'sshd.service'],
    });
    expect(problems).toEqual({
      log: 'infra:hostAdmin.install.logsError',
      nginxAccess: null,
      nginxError: 'infra:hostAdmin.install.nginxLogsError',
      journald: 'infra:hostAdmin.install.journaldError',
    });
  });
});
