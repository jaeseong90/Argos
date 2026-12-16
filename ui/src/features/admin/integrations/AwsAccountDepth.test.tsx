// SPDX-License-Identifier: Apache-2.0
//
// T-UI-740~749, T-UI-758, T-UI-759: the AWS account form at CloudWatch API depth (docs/27 §3.1.8
// item 10, ADR-0011 C-347). The form round-trips every depth field into the request body (period,
// settle minutes, CloudWatch agent namespace, extra metric entries with dimensions, per second,
// period and name, tag import with exclude globs, teams, endpoint overrides, the external ID); a
// saved connection loads them and sends them back unchanged; a preset adds its metrics as entries
// (duplicates and entries past 50 left out); the browser checks each entry and endpoint with the
// server's rules before any request, and a server 400 detail lands under its field; the external
// ID copies, regenerates only after a confirmation (saved at once) and goes into the role's deploy
// command next to the CloudFormation template and the guide pointer; the collection section
// explains the period, the settle time and the cost of the poll interval, and an empty CloudWatch
// agent namespace reads as off; the account health shows each item's last success, the C-347
// reasons with the permission hint, and the discovery counts with the capped entry. Pure rules:
// the endpoint host rule, the derived stored name, the statistic pattern, preset merging, and the
// alert template group of the AWS collection template.
// Requirements (test/README.md §5): { type: 'req', description: 'C-347' }, { type: 'req', description: 'SEC-141' }, { type: 'req', description: 'SEC-60' }
import { fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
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
  AWS_EXTRA_METRICS_MAX,
  AWS_STAT_PATTERN,
  derivedExtraName,
  endpointUrlProblem,
  roleDeployCommand,
  type AwsExtraMetricPreset,
} from '../../../api/admin/awsAccounts';
import {
  findInjectedMarkup,
  XSS_PAYLOADS,
  xssFired,
} from '../../../components/testing/xssPayloads';
import enInfra from '../../../locales/en/infra.json';
import enIntegrations from '../../../locales/en/integrations.json';
import { templateGroup } from '../../alerts/rules/TemplateDrawer';
import { AWS_ACCOUNT_ID, awsAccount, awsTestResult, inventory } from '../../infra/testing/fixtures';

import {
  depthProblems,
  depthServerKey,
  emptyExtraMetric,
  initialDepth,
  presetEntries,
} from './AwsDepthSections';

let stub: ApiStub;
const FIND = { timeout: 5000 };
const FAKE_KEY_ID = 'AKIAFAKEFAKEFAKEFAKE';
const FAKE_SECRET = 'fakeFAKEfakeFAKEfakeFAKEfakeFAKEfakeFAKE'; // gitleaks:allow (fake test secret)
const TEAM_ID = 'aaaaaaaa-0000-4000-8000-000000000001';
const VPCE = 'https://vpce-0abc123-def4.monitoring.ap-northeast-2.vpce.amazonaws.com';
const DEPTH = enInfra.aws.depth;
const XSS = XSS_PAYLOADS[0] ?? '<img src=x onerror=alert(1)>';

const ALB: AwsExtraMetricPreset = {
  key: 'alb',
  name: 'Application Load Balancer',
  namespace: 'AWS/ApplicationELB',
  resource_dimension: 'LoadBalancer',
  metrics: [
    { metric: 'RequestCount', stat: 'Sum', dimensions: { LoadBalancer: '*' } },
    { metric: 'TargetResponseTime', stat: 'p99', dimensions: { LoadBalancer: '*' } },
    { metric: 'HTTPCode_ELB_5XX_Count', stat: 'Sum', dimensions: { LoadBalancer: '*' } },
  ],
} as unknown as AwsExtraMetricPreset;

/** A saved connection with every depth field set (as GET /admin/aws-accounts answers it). */
function deepAccount(patch: Record<string, unknown> = {}): Record<string, unknown> {
  return awsAccount({
    auth: 'role',
    access_key_id: null,
    secret_set: false,
    role_arn: 'arn:aws:iam::123456789012:role/ArgosReadOnly',
    external_id: 'argos-ext-7f3a',
    period: '60',
    settle_minutes: 5,
    cwagent_namespace: 'Custom/CWAgent',
    extra_metrics: [
      {
        namespace: 'AWS/ApplicationELB',
        metric: 'RequestCount',
        stat: 'Sum',
        dimensions: { LoadBalancer: '*' },
        resource_dimension: 'LoadBalancer',
        per_second: true,
        period: 60,
        name: null,
        stored_name: 'aws_cw_applicationelb_requestcount',
      },
      {
        namespace: 'AWS/SQS',
        metric: 'ApproximateAgeOfOldestMessage',
        stat: 'Maximum',
        dimensions: { QueueName: 'orders' },
        resource_dimension: 'QueueName',
        per_second: false,
        period: 300,
        name: 'aws_cw_orders_queue_age',
        stored_name: 'aws_cw_orders_queue_age',
      },
    ],
    import_tags: true,
    exclude_tag_keys: ['aws:*', 'kubernetes.io/*'],
    endpoints: [{ service: 'monitoring', region: 'ap-northeast-2', url: VPCE }],
    teams: [TEAM_ID],
    ...patch,
  });
}

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
  stub.on('GET /api/v1/teams', () =>
    envelope([
      {
        id: TEAM_ID,
        name: 'Payments',
        description: null,
        member_count: 3,
        mine: false,
        app_ids: [],
      },
    ]),
  );
  stub.on('GET /api/v1/admin/aws-accounts', () => envelope([awsAccount()]));
  stub.on('GET /api/v1/admin/aws-accounts/presets', () => envelope([ALB]));
});

afterEach(() => {
  uninstallApiStub();
  Reflect.deleteProperty(navigator, 'clipboard');
  Reflect.deleteProperty(window, '__xss');
});

async function openTab() {
  signedIn(stub, { roles: ['admin'] });
  const app = renderApp('/admin/integrations?tab=aws');
  const panel = await screen.findByTestId('infra-aws-tab', {}, FIND);
  await waitFor(() => {
    expect(panel).toHaveAttribute('data-state', 'ready');
  }, FIND);
  return { app, panel };
}

async function openNewForm(): Promise<HTMLElement> {
  await openTab();
  fireEvent.click(screen.getByTestId('infra-aws-add'));
  return screen.findByTestId('infra-aws-form', {}, FIND);
}

async function openEditForm(): Promise<HTMLElement> {
  await openTab();
  const row = document.querySelector<HTMLElement>(`tr[data-account-id="${AWS_ACCOUNT_ID}"]`);
  if (row === null) throw new Error('account row not shown');
  fireEvent.click(within(row).getByTestId('infra-aws-edit'));
  return screen.findByTestId('infra-aws-form', {}, FIND);
}

function lastBody(route: string): Record<string, unknown> {
  const last = stub.calls(route).at(-1);
  if (last === undefined) throw new Error(`no ${route}`);
  return last.body as Record<string, unknown>;
}

function change(el: Element, value: string): void {
  fireEvent.change(el, { target: { value } });
}

function type(testId: string, value: string): void {
  change(screen.getByTestId(testId), value);
}

/** The required fields of a new access key connection. */
function fillBasics(): void {
  type('infra-aws-name', 'prod-aws');
  type('infra-aws-access-key-id', FAKE_KEY_ID);
  type('infra-aws-secret', FAKE_SECRET);
  type('infra-aws-regions', 'ap-northeast-2');
}

/** Row `index` of the extra metric table. */
function extraRow(index: number): HTMLElement {
  const row = screen.getAllByTestId('infra-aws-extra-row')[index];
  if (row === undefined) throw new Error(`no extra metric row ${String(index)}`);
  return row;
}

describe('T-UI-740~741 the depth fields round-trip to the request', () => {
  it('T-UI-740 a new connection sends every depth field as entered', async () => {
    stub.on('POST /api/v1/admin/aws-accounts', () => envelope(deepAccount(), {}, 201));
    const form = await openNewForm();
    fillBasics();
    // Collection: a fixed 60 s period and a settle time of 5 minutes.
    type('infra-aws-period', '60');
    type('infra-aws-settle', '5');
    // The CloudWatch agent namespace.
    type('infra-aws-cwagent-namespace', 'Custom/CWAgent');
    // One extra metric entry, typed in the table.
    fireEvent.click(within(form).getByTestId('infra-aws-extra-add'));
    const row = extraRow(0);
    change(within(row).getByTestId('infra-aws-extra-namespace'), 'AWS/SQS');
    change(within(row).getByTestId('infra-aws-extra-metric'), 'NumberOfMessagesSent');
    change(within(row).getByTestId('infra-aws-extra-stat'), 'Sum');
    change(within(row).getByTestId('infra-aws-extra-dimensions'), 'QueueName=orders\nRegion=*');
    change(within(row).getByTestId('infra-aws-extra-resource'), 'QueueName');
    fireEvent.click(within(row).getByTestId('infra-aws-extra-per-second'));
    change(within(row).getByTestId('infra-aws-extra-period'), '60');
    change(within(row).getByTestId('infra-aws-extra-name'), 'aws_cw_orders_sent');
    // Tags: kept on, two exclude globs.
    type('infra-aws-exclude-tags', 'aws:*\n  kubernetes.io/*  \n');
    // Teams.
    fireEvent.click(await within(form).findByTestId('infra-aws-team', {}, FIND));
    // An endpoint override for CloudWatch in the region.
    fireEvent.click(within(form).getByTestId('infra-aws-endpoint-add'));
    const endpoint = within(form).getByTestId('infra-aws-endpoint');
    change(within(endpoint).getByTestId('infra-aws-endpoint-region'), 'ap-northeast-2');
    change(within(endpoint).getByTestId('infra-aws-endpoint-url'), VPCE);
    // An external ID the role trusts.
    type('infra-aws-external-id', 'argos-ext-7f3a');
    fireEvent.click(within(form).getByTestId('infra-aws-save'));
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/admin/aws-accounts')).toHaveLength(1);
    }, FIND);
    const body = lastBody('POST /api/v1/admin/aws-accounts');
    expect(body.period).toBe('60');
    expect(body.settle_minutes).toBe(5);
    expect(body.cwagent_namespace).toBe('Custom/CWAgent');
    expect(body.extra_metrics).toEqual([
      {
        namespace: 'AWS/SQS',
        metric: 'NumberOfMessagesSent',
        stat: 'Sum',
        dimensions: { QueueName: 'orders', Region: '*' },
        resource_dimension: 'QueueName',
        per_second: true,
        period: 60,
        name: 'aws_cw_orders_sent',
      },
    ]);
    expect(body.import_tags).toBe(true);
    expect(body.exclude_tag_keys).toEqual(['aws:*', 'kubernetes.io/*']);
    expect(body.teams).toEqual([TEAM_ID]);
    expect(body.endpoints).toEqual([
      { service: 'monitoring', region: 'ap-northeast-2', url: VPCE },
    ]);
    expect(body.external_id).toBe('argos-ext-7f3a');
    expect(body).not.toHaveProperty('regenerate_external_id');
  });

  it('T-UI-740 an empty external ID is not sent (the server makes one) and the defaults are auto, 3 and CWAgent', async () => {
    stub.on('POST /api/v1/admin/aws-accounts', () => envelope(awsAccount(), {}, 201));
    const form = await openNewForm();
    expect(screen.getByTestId('infra-aws-period')).toHaveValue('auto');
    expect(screen.getByTestId('infra-aws-settle')).toHaveValue('3');
    expect(screen.getByTestId('infra-aws-cwagent-namespace')).toHaveValue('CWAgent');
    expect(screen.getByTestId('infra-aws-external-id')).toHaveAttribute(
      'placeholder',
      DEPTH.role.externalIdAuto,
    );
    // A new connection has no external ID to regenerate yet.
    expect(screen.queryByTestId('infra-aws-external-id-regenerate')).toBeNull();
    fillBasics();
    fireEvent.click(within(form).getByTestId('infra-aws-save'));
    await waitFor(() => {
      expect(stub.calls('POST /api/v1/admin/aws-accounts')).toHaveLength(1);
    }, FIND);
    const body = lastBody('POST /api/v1/admin/aws-accounts');
    expect(body).not.toHaveProperty('external_id');
    expect(body.period).toBe('auto');
    expect(body.settle_minutes).toBe(3);
    expect(body.cwagent_namespace).toBe('CWAgent');
    expect(body.extra_metrics).toEqual([]);
    expect(body.endpoints).toEqual([]);
    expect(body.teams).toEqual([]);
  });

  it('T-UI-741 a saved connection loads its depth fields and a save sends them back unchanged', async () => {
    stub.on('GET /api/v1/admin/aws-accounts', () => envelope([deepAccount()]));
    stub.on(`PUT /api/v1/admin/aws-accounts/${AWS_ACCOUNT_ID}`, () => envelope(deepAccount()));
    const form = await openEditForm();
    expect(screen.getByTestId('infra-aws-period')).toHaveValue('60');
    expect(screen.getByTestId('infra-aws-settle')).toHaveValue('5');
    expect(screen.getByTestId('infra-aws-cwagent-namespace')).toHaveValue('Custom/CWAgent');
    expect(screen.getAllByTestId('infra-aws-extra-row')).toHaveLength(2);
    expect(within(extraRow(0)).getByTestId('infra-aws-extra-dimensions')).toHaveValue(
      'LoadBalancer=*',
    );
    expect(within(extraRow(0)).getByTestId('infra-aws-extra-per-second')).toBeChecked();
    // Without its own name the entry shows the name its series are stored under.
    expect(within(extraRow(0)).getByTestId('infra-aws-extra-name')).toHaveAttribute(
      'placeholder',
      'aws_cw_applicationelb_requestcount',
    );
    expect(within(extraRow(1)).getByTestId('infra-aws-extra-name')).toHaveValue(
      'aws_cw_orders_queue_age',
    );
    expect(screen.getByTestId('infra-aws-exclude-tags')).toHaveValue('aws:*\nkubernetes.io/*');
    expect(screen.getByTestId('infra-aws-external-id')).toHaveValue('argos-ext-7f3a');
    await waitFor(() => {
      expect(within(form).getByTestId('infra-aws-team')).toBeChecked();
    }, FIND);
    fireEvent.click(within(form).getByTestId('infra-aws-save'));
    await waitFor(() => {
      expect(stub.calls(`PUT /api/v1/admin/aws-accounts/${AWS_ACCOUNT_ID}`)).toHaveLength(1);
    }, FIND);
    const body = lastBody(`PUT /api/v1/admin/aws-accounts/${AWS_ACCOUNT_ID}`);
    expect(body.period).toBe('60');
    expect(body.settle_minutes).toBe(5);
    expect(body.cwagent_namespace).toBe('Custom/CWAgent');
    expect(body.extra_metrics).toEqual([
      {
        namespace: 'AWS/ApplicationELB',
        metric: 'RequestCount',
        stat: 'Sum',
        dimensions: { LoadBalancer: '*' },
        resource_dimension: 'LoadBalancer',
        per_second: true,
        period: 60,
      },
      {
        namespace: 'AWS/SQS',
        metric: 'ApproximateAgeOfOldestMessage',
        stat: 'Maximum',
        dimensions: { QueueName: 'orders' },
        resource_dimension: 'QueueName',
        per_second: false,
        period: 300,
        name: 'aws_cw_orders_queue_age',
      },
    ]);
    expect(body.exclude_tag_keys).toEqual(['aws:*', 'kubernetes.io/*']);
    expect(body.endpoints).toEqual([
      { service: 'monitoring', region: 'ap-northeast-2', url: VPCE },
    ]);
    expect(body.teams).toEqual([TEAM_ID]);
    expect(body.external_id).toBe('argos-ext-7f3a');
    expect(body).not.toHaveProperty('regenerate_external_id');
  });
});

describe('T-UI-742 presets', () => {
  it('T-UI-742 a preset adds its metrics as entries; adding it again leaves the duplicates out', async () => {
    const form = await openNewForm();
    const picker = await within(form).findByTestId('infra-aws-preset', {}, FIND);
    await waitFor(() => {
      expect(picker).not.toBeDisabled();
    }, FIND);
    expect(within(form).getByTestId('infra-aws-preset-add')).toBeDisabled();
    change(picker, 'alb');
    fireEvent.click(within(form).getByTestId('infra-aws-preset-add'));
    const rows = screen.getAllByTestId('infra-aws-extra-row');
    expect(rows).toHaveLength(3);
    expect(within(extraRow(0)).getByTestId('infra-aws-extra-namespace')).toHaveValue(
      'AWS/ApplicationELB',
    );
    expect(within(extraRow(1)).getByTestId('infra-aws-extra-metric')).toHaveValue(
      'TargetResponseTime',
    );
    expect(within(extraRow(1)).getByTestId('infra-aws-extra-stat')).toHaveValue('p99');
    expect(within(extraRow(2)).getByTestId('infra-aws-extra-resource')).toHaveValue('LoadBalancer');
    expect(within(extraRow(0)).getByTestId('infra-aws-extra-dimensions')).toHaveValue(
      'LoadBalancer=*',
    );
    expect(within(form).getByTestId('infra-aws-preset-note')).toHaveTextContent(
      DEPTH.extra.presetAdded_other.replace('{{count}}', '3'),
    );
    expect(within(form).getByTestId('infra-aws-extra-count')).toHaveTextContent(
      DEPTH.extra.count_other.replace('{{count}}', '3').replace('{{max}}', '50'),
    );
    // The same preset again adds nothing: every stored name is already there.
    fireEvent.click(within(form).getByTestId('infra-aws-preset-add'));
    expect(screen.getAllByTestId('infra-aws-extra-row')).toHaveLength(3);
    expect(within(form).getByTestId('infra-aws-preset-note')).toHaveTextContent(
      DEPTH.extra.presetSkipped_other.replace('{{count}}', '3'),
    );
    // The section says extra metrics are trimmed first under the cost cap.
    expect(within(form).getByTestId('infra-aws-extra-trim')).toHaveTextContent(
      DEPTH.extra.trimFirst,
    );
  });

  it('T-UI-742 a list of 50 entries takes no more: the buttons are disabled and the count says so', async () => {
    const full = Array.from({ length: AWS_EXTRA_METRICS_MAX }, (_, i) => ({
      namespace: 'AWS/SQS',
      metric: `Metric${String(i)}`,
      stat: 'Average',
      dimensions: { QueueName: '*' },
      resource_dimension: 'QueueName',
      per_second: false,
      period: 300,
      name: null,
      stored_name: `aws_cw_sqs_metric${String(i)}`,
    }));
    stub.on('GET /api/v1/admin/aws-accounts', () =>
      envelope([deepAccount({ extra_metrics: full })]),
    );
    const form = await openEditForm();
    expect(screen.getAllByTestId('infra-aws-extra-row')).toHaveLength(AWS_EXTRA_METRICS_MAX);
    expect(within(form).getByTestId('infra-aws-extra-count')).toHaveAttribute('data-full', 'true');
    expect(within(form).getByTestId('infra-aws-extra-add')).toBeDisabled();
    expect(within(form).getByTestId('infra-aws-preset-add')).toBeDisabled();
  });
});

describe('T-UI-743~745 validation in the browser and from the server', () => {
  it('T-UI-743 each entry is checked with the server rules before any request; the problem shows under its field', async () => {
    const form = await openNewForm();
    fillBasics();
    fireEvent.click(within(form).getByTestId('infra-aws-extra-add'));
    const row = extraRow(0);
    change(within(row).getByTestId('infra-aws-extra-namespace'), ':bad namespace');
    change(within(row).getByTestId('infra-aws-extra-metric'), 'RequestCount');
    change(within(row).getByTestId('infra-aws-extra-stat'), 'Median');
    change(within(row).getByTestId('infra-aws-extra-dimensions'), 'LoadBalancer');
    change(within(row).getByTestId('infra-aws-extra-name'), 'requests');
    fireEvent.click(within(row).getByTestId('infra-aws-extra-per-second'));
    type('infra-aws-settle', '20');
    type('infra-aws-cwagent-namespace', 'has space');
    fireEvent.click(within(form).getByTestId('infra-aws-save'));
    await waitFor(() => {
      expect(row).toHaveTextContent(DEPTH.extra.error.namespace);
    }, FIND);
    expect(row).toHaveTextContent(DEPTH.extra.error.stat);
    expect(row).toHaveTextContent(DEPTH.extra.error.dimensions);
    expect(row).toHaveTextContent(DEPTH.extra.error.name);
    expect(row).toHaveTextContent(DEPTH.error.sum_only);
    expect(form).toHaveTextContent(DEPTH.collection.settleError);
    expect(form).toHaveTextContent(DEPTH.cwagent.error);
    expect(stub.calls('POST /api/v1/admin/aws-accounts')).toHaveLength(0);
    // Fixed one by one, the messages go; the resource dimension must be one of the dimensions.
    change(within(row).getByTestId('infra-aws-extra-namespace'), 'AWS/ApplicationELB');
    change(within(row).getByTestId('infra-aws-extra-stat'), 'Sum');
    change(within(row).getByTestId('infra-aws-extra-dimensions'), 'LoadBalancer=*');
    change(within(row).getByTestId('infra-aws-extra-resource'), 'TargetGroup');
    change(within(row).getByTestId('infra-aws-extra-name'), '');
    expect(row).not.toHaveTextContent(DEPTH.extra.error.namespace);
    expect(row).not.toHaveTextContent(DEPTH.error.sum_only);
    expect(row).toHaveTextContent(DEPTH.error.not_in_dimensions);
    // Two entries storing the same name: the later one is refused.
    fireEvent.click(within(form).getByTestId('infra-aws-extra-add'));
    const second = extraRow(1);
    change(within(second).getByTestId('infra-aws-extra-namespace'), 'AWS/ApplicationELB');
    change(within(second).getByTestId('infra-aws-extra-metric'), 'RequestCount');
    expect(second).toHaveTextContent(DEPTH.error.name_conflict);
    expect(row).not.toHaveTextContent(DEPTH.error.name_conflict);
    fireEvent.click(within(form).getByTestId('infra-aws-save'));
    expect(stub.calls('POST /api/v1/admin/aws-accounts')).toHaveLength(0);
  });

  it("T-UI-744 an endpoint override must be the service's own https host on 443 without a path; a server refusal lands under the URL", async () => {
    stub.on('POST /api/v1/admin/aws-accounts', () =>
      errorBody(400, 'invalid_request', {
        details: [{ field: 'endpoints[0].url', reason: 'host_not_allowed' }],
      }),
    );
    const form = await openNewForm();
    fillBasics();
    expect(within(form).getByTestId('infra-aws-endpoints-rule')).toHaveTextContent(
      DEPTH.endpoints.rule,
    );
    fireEvent.click(within(form).getByTestId('infra-aws-endpoint-add'));
    const endpoint = within(form).getByTestId('infra-aws-endpoint');
    const url = within(endpoint).getByTestId('infra-aws-endpoint-url');
    change(url, 'http://monitoring.ap-northeast-2.amazonaws.com');
    fireEvent.click(within(form).getByTestId('infra-aws-save'));
    await waitFor(() => {
      expect(within(endpoint).getByTestId('infra-aws-endpoint-url-error')).toHaveTextContent(
        DEPTH.error.https_required,
      );
    }, FIND);
    change(url, 'https://evil.example.com');
    expect(within(endpoint).getByTestId('infra-aws-endpoint-url-error')).toHaveTextContent(
      DEPTH.error.host_not_allowed,
    );
    change(url, 'https://monitoring.ap-northeast-2.amazonaws.com:8443');
    expect(within(endpoint).getByTestId('infra-aws-endpoint-url-error')).toHaveTextContent(
      DEPTH.error.port_not_allowed,
    );
    change(url, 'https://monitoring.ap-northeast-2.amazonaws.com/v1');
    expect(within(endpoint).getByTestId('infra-aws-endpoint-url-error')).toHaveTextContent(
      DEPTH.error.path_not_allowed,
    );
    // A region the connection does not read.
    change(within(endpoint).getByTestId('infra-aws-endpoint-region'), 'ap-northeast-2');
    type('infra-aws-regions', 'us-east-1');
    expect(endpoint).toHaveTextContent(DEPTH.error.not_in_regions);
    type('infra-aws-regions', 'ap-northeast-2');
    expect(stub.calls('POST /api/v1/admin/aws-accounts')).toHaveLength(0);
    // A host the browser accepts, refused by the server: its reason lands under the same field.
    change(url, 'https://monitoring.ap-northeast-2.amazonaws.com');
    expect(within(endpoint).queryByTestId('infra-aws-endpoint-url-error')).toBeNull();
    fireEvent.click(within(form).getByTestId('infra-aws-save'));
    await waitFor(() => {
      expect(within(endpoint).getByTestId('infra-aws-endpoint-url-error')).toHaveTextContent(
        DEPTH.error.host_not_allowed,
      );
    }, FIND);
    expect(stub.calls('POST /api/v1/admin/aws-accounts')).toHaveLength(1);
  });

  it('T-UI-745 a server 400 on an extra metric field shows its own text under that field', async () => {
    stub.on('POST /api/v1/admin/aws-accounts', () =>
      errorBody(400, 'invalid_request', {
        details: [
          { field: 'extra_metrics[0].resource_dimension', reason: 'not_in_dimensions' },
          { field: 'teams', reason: 'not_found' },
        ],
      }),
    );
    const form = await openNewForm();
    fillBasics();
    fireEvent.click(within(form).getByTestId('infra-aws-extra-add'));
    const row = extraRow(0);
    change(within(row).getByTestId('infra-aws-extra-namespace'), 'AWS/ApplicationELB');
    change(within(row).getByTestId('infra-aws-extra-metric'), 'RequestCount');
    fireEvent.click(within(form).getByTestId('infra-aws-save'));
    await waitFor(() => {
      expect(row).toHaveTextContent(DEPTH.error.not_in_dimensions);
    }, FIND);
    expect(within(form).getByTestId('infra-aws-teams-error')).toHaveTextContent(
      DEPTH.error.not_found,
    );
    expect(depthServerKey('extra_metrics[0].name', 'name_conflict')).toBe(
      'infra:aws.depth.error.name_conflict',
    );
    // Other fields and unknown codes keep the generic text.
    expect(depthServerKey('name', 'invalid')).toBeNull();
    expect(depthServerKey('endpoints[0].url', 'something_new')).toBeNull();
  });
});

describe('T-UI-746~747 the cross-account role', () => {
  it('T-UI-746 the external ID copies; regenerate asks first, then saves a new ID at once', async () => {
    const writeText = vi.fn(() => Promise.resolve());
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true });
    stub.on('GET /api/v1/admin/aws-accounts', () => envelope([deepAccount()]));
    stub.on(`PUT /api/v1/admin/aws-accounts/${AWS_ACCOUNT_ID}`, () =>
      envelope(deepAccount({ external_id: 'argos-ext-new-9b1c' })),
    );
    const form = await openEditForm();
    const copy = within(form).getByTestId('infra-aws-external-id-copy');
    fireEvent.click(copy);
    await waitFor(() => {
      expect(copy).toHaveAttribute('data-copy-state', 'copied');
    }, FIND);
    expect(writeText).toHaveBeenCalledWith('argos-ext-7f3a');
    // An unsaved edit elsewhere in the form.
    type('infra-aws-settle', '7');
    fireEvent.click(within(form).getByTestId('infra-aws-external-id-regenerate'));
    const cancel = await screen.findByTestId('admin-confirm-cancel', {}, FIND);
    expect(screen.getByTestId('admin-confirm-impact')).toHaveTextContent(
      DEPTH.role.regenerateImpact,
    );
    expect(screen.getByTestId('infra-aws-regenerate-warning')).toHaveTextContent(
      DEPTH.role.regenerateWarning,
    );
    fireEvent.click(cancel);
    expect(stub.calls(`PUT /api/v1/admin/aws-accounts/${AWS_ACCOUNT_ID}`)).toHaveLength(0);
    expect(screen.getByTestId('infra-aws-external-id')).toHaveValue('argos-ext-7f3a');
    fireEvent.click(within(form).getByTestId('infra-aws-external-id-regenerate'));
    fireEvent.click(await screen.findByTestId('admin-confirm-ok', {}, FIND));
    await waitFor(() => {
      expect(stub.calls(`PUT /api/v1/admin/aws-accounts/${AWS_ACCOUNT_ID}`)).toHaveLength(1);
    }, FIND);
    const body = lastBody(`PUT /api/v1/admin/aws-accounts/${AWS_ACCOUNT_ID}`);
    expect(body.regenerate_external_id).toBe(true);
    expect(body).not.toHaveProperty('external_id');
    // The save is the stored connection, not the unsaved edit.
    expect(body.settle_minutes).toBe(5);
    await waitFor(() => {
      expect(screen.getByTestId('infra-aws-external-id')).toHaveValue('argos-ext-new-9b1c');
    }, FIND);
    expect(screen.getByTestId('infra-aws-settle')).toHaveValue('7');
    expect(screen.queryByTestId('admin-confirm-ok')).toBeNull();
  });

  it('T-UI-747 the CloudFormation template, the deploy command with the external ID and the guide pointer', async () => {
    const form = await openNewForm();
    const template = within(form).getByTestId('infra-aws-role-template');
    expect(within(template).getByTestId('infra-aws-role-template-yaml')).toHaveTextContent(
      'sts:ExternalId',
    );
    const deploy = within(template).getByTestId('infra-aws-role-deploy');
    expect(deploy).toHaveTextContent('ExternalId=<external ID>');
    type('infra-aws-external-id', 'argos-ext-7f3a');
    expect(deploy).toHaveTextContent('ExternalId=argos-ext-7f3a');
    // An ID the server would refuse never goes into the command (and is named on save).
    type('infra-aws-external-id', 'bad id; rm -rf');
    fireEvent.click(within(form).getByTestId('infra-aws-save'));
    await waitFor(() => {
      expect(form).toHaveTextContent(DEPTH.role.externalIdError);
    }, FIND);
    expect(stub.calls('POST /api/v1/admin/aws-accounts')).toHaveLength(0);
    expect(deploy).toHaveTextContent('ExternalId=<external ID>');
    expect(deploy).not.toHaveTextContent('rm -rf');
    expect(within(template).getByTestId('infra-aws-role-guide')).toHaveTextContent(
      /docs\/install\/compose\.md/,
    );
    expect(roleDeployCommand('  x-1  ')).toContain('ExternalId=x-1');
  });
});

describe('T-UI-748 collection and the CloudWatch agent', () => {
  it('T-UI-748 the period explains itself, the poll interval names its cost and an empty agent namespace reads as off', async () => {
    const form = await openNewForm();
    expect(within(form).getByTestId('infra-aws-period-help')).toHaveTextContent(
      DEPTH.collection.periodHelp.auto,
    );
    type('infra-aws-period', '60');
    expect(within(form).getByTestId('infra-aws-period-help')).toHaveTextContent(
      DEPTH.collection.periodHelp['60'],
    );
    type('infra-aws-period', '300');
    expect(within(form).getByTestId('infra-aws-period-help')).toHaveTextContent(
      DEPTH.collection.periodHelp['300'],
    );
    type('infra-aws-cloudwatch-interval', '120');
    expect(within(form).getByTestId('infra-aws-poll-hint')).toHaveTextContent(
      DEPTH.collection.pollHint.replace('{{interval}}', '120'),
    );
    expect(within(form).getByTestId('infra-aws-cwagent-state')).toHaveTextContent(DEPTH.cwagent.on);
    type('infra-aws-cwagent-namespace', '');
    expect(within(form).getByTestId('infra-aws-cwagent-state')).toHaveTextContent(
      DEPTH.cwagent.off,
    );
    // Tag import off: the exclude list does not apply.
    fireEvent.click(within(form).getByTestId('infra-aws-import-tags'));
    expect(within(form).getByTestId('infra-aws-exclude-tags')).toBeDisabled();
  });
});

describe('T-UI-749 account health', () => {
  it('T-UI-749 each item has its last success; the C-347 reasons, the permission hint and the discovery counts with the capped entry', async () => {
    stub.on('GET /api/v1/admin/aws-accounts', () =>
      envelope([
        deepAccount({
          region_status: [
            {
              region: 'ap-northeast-2',
              aws_account: '123456789012',
              inventory: inventory({ cwagent_series: 24, extra_series: 7, metrics_per_poll: 180 }),
              serverless_clusters: 0,
              extra_metrics: [
                { index: 0, found: 600, polled: 500 },
                { index: 1, found: 1, polled: 1 },
              ],
              items: [
                {
                  item: 'cwagent',
                  status: 'warning',
                  reason: 'cwagent_no_instance_id',
                  hint: 'Add append_dimensions InstanceId to the agent configuration',
                  permission: null,
                  detail: null,
                  checked_at: '2026-12-13T09:55:00.000Z',
                  last_ok_at: null,
                },
                {
                  item: 'extra_metrics',
                  status: 'warning',
                  reason: 'extra_metrics_capped',
                  hint: null,
                  permission: null,
                  detail: null,
                  checked_at: '2026-12-13T09:55:00.000Z',
                  last_ok_at: '2026-12-13T09:50:00.000Z',
                },
                {
                  item: 'cloudwatch',
                  status: 'critical',
                  reason: 'aws_cost_limit',
                  hint: null,
                  permission: null,
                  detail: null,
                  checked_at: '2026-12-13T09:55:00.000Z',
                  last_ok_at: '2026-12-13T09:40:00.000Z',
                },
                {
                  item: 'ec2',
                  status: 'critical',
                  reason: 'aws_access_denied',
                  hint: 'Grant ec2:DescribeInstances',
                  permission: 'ec2:DescribeInstances',
                  detail: null,
                  checked_at: '2026-12-13T09:55:00.000Z',
                  last_ok_at: null,
                },
              ],
            },
          ],
        }),
      ]),
    );
    await openTab();
    fireEvent.click(screen.getByTestId('infra-aws-status'));
    const health = await screen.findByTestId('infra-aws-health', {}, FIND);
    const items = within(health).getAllByTestId('infra-aws-item');
    expect(items).toHaveLength(4);
    const [cwagent, extra, cloudwatch, ec2] = items as [
      HTMLElement,
      HTMLElement,
      HTMLElement,
      HTMLElement,
    ];
    expect(cwagent).toHaveTextContent(enIntegrations.reason.cwagent_no_instance_id);
    expect(cwagent).toHaveTextContent('append_dimensions');
    expect(within(cwagent).getByTestId('infra-aws-item-last-ok')).toHaveTextContent(
      enInfra.aws.health.neverOk,
    );
    expect(extra).toHaveTextContent(enIntegrations.reason.extra_metrics_capped);
    expect(within(extra).getByTestId('infra-aws-item-last-ok')).toHaveTextContent(
      enInfra.aws.health.lastOk,
    );
    // In the account's health the cost cap is the monthly one.
    expect(cloudwatch).toHaveTextContent(enInfra.aws.health.costLimitReason);
    expect(within(ec2).getByTestId('infra-aws-permission')).toHaveTextContent(
      'ec2:DescribeInstances',
    );
    const found = within(health).getByTestId('infra-aws-region-found');
    expect(found).toHaveTextContent('24 CloudWatch agent series');
    expect(found).toHaveTextContent('7 extra series');
    expect(found).toHaveTextContent('180 metrics per poll');
    const entries = within(health).getAllByTestId('infra-aws-region-extra-entry');
    expect(entries[0]).toHaveAttribute('data-capped', 'true');
    expect(entries[0]).toHaveTextContent('aws_cw_applicationelb_requestcount');
    expect(entries[0]).toHaveTextContent('600 found, 500 read');
    expect(entries[1]).toHaveAttribute('data-capped', 'false');
    expect(entries[1]).toHaveTextContent('aws_cw_orders_queue_age');
  });

  it("T-UI-749 the form shows the series each saved entry found and the account's discovered series and cost", async () => {
    stub.on('GET /api/v1/admin/aws-accounts', () =>
      envelope([
        deepAccount({
          inventory: inventory({ cwagent_series: 24, extra_series: 7 }),
          region_status: [
            {
              region: 'ap-northeast-2',
              aws_account: '123456789012',
              inventory: inventory(),
              serverless_clusters: 0,
              extra_metrics: [{ index: 0, found: 600, polled: 500 }],
              items: [],
            },
          ],
        }),
      ]),
    );
    stub.on(`POST /api/v1/admin/aws-accounts/${AWS_ACCOUNT_ID}/test`, () =>
      envelope(awsTestResult({ ok: true, aws_account: '123456789012', steps: [] })),
    );
    const form = await openEditForm();
    expect(within(extraRow(0)).getByTestId('infra-aws-extra-series')).toHaveTextContent(
      '600 found, 500 read',
    );
    const discovered = within(form).getByTestId('infra-aws-extra-discovered');
    expect(discovered).toHaveTextContent('7 extra series');
    expect(discovered).toHaveTextContent('24 CloudWatch agent series');
    expect(discovered).toHaveTextContent('Monthly CloudWatch cost: $12.5 of $50');
  });
});

describe('T-UI-755 collected strings in the account form are text', () => {
  it('T-UI-755 dimension values, tag globs, namespaces, external IDs and team names never become markup', async () => {
    stub.on('GET /api/v1/teams', () =>
      envelope([
        { id: TEAM_ID, name: XSS, description: null, member_count: 1, mine: false, app_ids: [] },
      ]),
    );
    stub.on('GET /api/v1/admin/aws-accounts', () =>
      envelope([
        deepAccount({
          cwagent_namespace: XSS,
          external_id: XSS,
          exclude_tag_keys: [XSS],
          extra_metrics: [
            {
              namespace: XSS,
              metric: XSS,
              stat: 'Sum',
              dimensions: { [XSS]: XSS },
              resource_dimension: XSS,
              per_second: false,
              period: 300,
              name: null,
              stored_name: XSS,
            },
          ],
          region_status: [
            {
              region: 'ap-northeast-2',
              aws_account: '123456789012',
              inventory: inventory(),
              serverless_clusters: 0,
              extra_metrics: [{ index: 0, found: 2, polled: 2 }],
              items: [
                {
                  item: 'extra_metrics',
                  status: 'warning',
                  reason: 'extra_metrics_capped',
                  hint: null,
                  permission: null,
                  detail: XSS,
                  checked_at: '2026-12-13T09:55:00.000Z',
                  last_ok_at: null,
                },
              ],
            },
          ],
        }),
      ]),
    );
    const form = await openEditForm();
    await waitFor(() => {
      expect(form).toHaveTextContent(XSS);
    }, FIND);
    expect(within(extraRow(0)).getByTestId('infra-aws-extra-dimensions')).toHaveValue(
      `${XSS}=${XSS}`,
    );
    expect(findInjectedMarkup(form)).toEqual([]);
    fireEvent.keyDown(document, { key: 'Escape' });
    await waitFor(() => {
      expect(screen.queryByTestId('infra-aws-form')).toBeNull();
    }, FIND);
    fireEvent.click(screen.getByTestId('infra-aws-status'));
    const health = await screen.findByTestId('infra-aws-health', {}, FIND);
    expect(health).toHaveTextContent(XSS);
    expect(findInjectedMarkup(health)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});

describe('T-UI-758~759 the rules mirrored from the server', () => {
  it('T-UI-758 endpoint hosts, statistics, derived names, preset merging and the entry checks', () => {
    expect(endpointUrlProblem('monitoring', VPCE)).toBeNull();
    expect(
      endpointUrlProblem('monitoring', 'https://monitoring-fips.us-east-1.amazonaws.com/'),
    ).toBeNull();
    expect(endpointUrlProblem('kafka', 'https://kafka.cn-north-1.amazonaws.com.cn')).toBeNull();
    expect(endpointUrlProblem('sts', 'https://sts.amazonaws.com')).toBeNull();
    expect(endpointUrlProblem('ec2', 'http://ec2.us-east-1.amazonaws.com')).toBe('https_required');
    expect(endpointUrlProblem('ec2', 'https://monitoring.us-east-1.amazonaws.com')).toBe(
      'host_not_allowed',
    );
    expect(endpointUrlProblem('ec2', 'https://user@ec2.us-east-1.amazonaws.com')).toBe(
      'host_not_allowed',
    );
    expect(endpointUrlProblem('ec2', 'https://ec2.us-east-1.amazonaws.com:444')).toBe(
      'port_not_allowed',
    );
    expect(endpointUrlProblem('ec2', 'https://ec2.us-east-1.amazonaws.com?x=1')).toBe(
      'path_not_allowed',
    );
    expect(endpointUrlProblem('ec2', 'https://ec2.us-east-1.amazonaws.com#')).toBe(
      'path_not_allowed',
    );
    expect(endpointUrlProblem('ec2', 'ec2.us-east-1.amazonaws.com')).toBe('invalid');
    expect(endpointUrlProblem('ec2', 'https://ec2.us-east-1.amazonaws.com /')).toBe('invalid');
    for (const stat of ['Average', 'Sum', 'Minimum', 'Maximum', 'SampleCount', 'p50', 'p99.9']) {
      expect(AWS_STAT_PATTERN.test(stat), stat).toBe(true);
    }
    for (const stat of ['p100', 'p4', 'p99.99', 'avg', 'tm99']) {
      expect(AWS_STAT_PATTERN.test(stat), stat).toBe(false);
    }
    expect(derivedExtraName('AWS/ApplicationELB', 'HTTPCode_ELB_5XX_Count')).toBe(
      'aws_cw_applicationelb_httpcode_elb_5xx_count',
    );
    expect(derivedExtraName('Custom/App', 'p99 latency')).toBe('aws_cw_custom_app_p99_latency');
    expect(derivedExtraName('AWS/X', 'm'.repeat(200))).toHaveLength(128);
    // Presets: the ones already there are left out, and nothing past 50.
    const first = presetEntries(ALB, []);
    expect(first.added.map((e) => e.metric)).toEqual([
      'RequestCount',
      'TargetResponseTime',
      'HTTPCode_ELB_5XX_Count',
    ]);
    expect(presetEntries(ALB, first.added)).toMatchObject({ added: [], skipped: 3 });
    const nearlyFull = Array.from({ length: AWS_EXTRA_METRICS_MAX - 1 }, (_, i) => ({
      ...emptyExtraMetric(),
      namespace: 'AWS/SQS',
      metric: `M${String(i)}`,
    }));
    expect(presetEntries(ALB, nearlyFull)).toMatchObject({ skipped: 2 });
    // The entry checks name the server's fields.
    const s = {
      ...initialDepth(null),
      settleMinutes: '0',
      extraMetrics: [{ ...emptyExtraMetric(), namespace: 'AWS/SQS', metric: 'M', stat: 'p100' }],
      endpoints: [{ key: 'e', service: 'ec2' as const, region: 'eu-west-1', url: 'https://x' }],
      excludeTagKeys: 'a'.repeat(129),
    };
    expect(depthProblems(s, ['ap-northeast-2'])).toEqual({
      settle_minutes: 'infra:aws.depth.collection.settleError',
      'extra_metrics[0].stat': 'infra:aws.depth.extra.error.stat',
      exclude_tag_keys: 'infra:aws.depth.tags.excludeError',
      'endpoints[0].url': 'infra:aws.depth.error.host_not_allowed',
      'endpoints[0].region': 'infra:aws.depth.error.not_in_regions',
    });
  });

  it('T-UI-759 the AWS collection alert template has a group of its own', () => {
    expect(templateGroup('aws_collection_failing')).toBe('aws');
    expect(templateGroup('ec2_status_check_failed')).toBe('ec2');
  });
});
