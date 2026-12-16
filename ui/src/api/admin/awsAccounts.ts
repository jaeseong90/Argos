// SPDX-License-Identifier: Apache-2.0
//
// Server calls of Administration > Integrations > AWS accounts (docs/27 §3.1, §4, ADR-0011 C-333,
// C-334): the AWS connections (list, create, update, delete), the connection test with unsaved
// values or a saved connection's, and their per-region health and cost (the monthly CloudWatch
// estimate, the cap and what the cap left out). Generated types only (03 §3.3).
// ADR-0011 C-347 (docs/27 §3.1.8): the CloudWatch depth settings (period, settle time, agent
// namespace, extra metrics, tag import, teams, endpoint overrides, external ID), the extra metric
// presets (`GET .../presets`) and the server's rules the form checks before a request.
//
// Secrets (SEC-52): the secret access key is sent once and never comes back (`secret_set` only);
// the form keeps it in component state and nothing here caches or stores it.
import { useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, expectNoContent, unwrap, type Enveloped, type EnvelopeOf } from '../client';
import { isApiError } from '../errors';
import type { components } from '../generated/schema';

type Schemas = components['schemas'];

export type AwsAccount = Schemas['AccountView'];
export type AwsAccountRequest = Schemas['AccountRequest'];
export type AwsAccountTestRequest = Schemas['AwsAccountTestRequest'];
export type AwsAccountTestResult = Schemas['AwsAccountTestResult'];
export type AwsAccountTestStep = Schemas['AwsAccountTestStep'];
export type AwsAccountItemHealth = Schemas['AwsAccountItemHealth'];
export type AwsRegionStatus = Schemas['RegionView'];
export type AwsInventory = Schemas['InventoryView'];
export type AwsAccountCost = Schemas['CostView'];
export type AwsExtraMetric = Schemas['AwsExtraMetric'];
export type AwsExtraMetricRequest = Schemas['AwsExtraMetricRequest'];
export type AwsExtraMetricCount = Schemas['AwsExtraMetricCount'];
export type AwsExtraMetricPreset = Schemas['AwsExtraMetricPreset'];
export type AwsEndpoint = Schemas['AwsEndpoint'];
export type AwsEndpointRequest = Schemas['AwsEndpointRequest'];

// ADR-0011 C-347 (docs/27 §3.1.8): the CloudWatch depth settings of a connection.

/** The CloudWatch period of the EC2 and agent metrics: auto (60 s with detailed monitoring). */
export const AWS_PERIODS = ['auto', '60', '300'] as const;
export type AwsPeriod = (typeof AWS_PERIODS)[number];
/** The settle time before a CloudWatch point is written, minutes (AwsAccountRules). */
export const AWS_SETTLE_MIN = 1;
export const AWS_SETTLE_MAX = 15;
export const AWS_DEFAULT_SETTLE_MINUTES = 3;
/** The CloudWatch agent's default namespace; an empty namespace turns the agent metrics off. */
export const AWS_DEFAULT_CWAGENT_NAMESPACE = 'CWAgent';
/** Extra metric entries of one connection (AwsExtraMetrics.MAX_ENTRIES). */
export const AWS_EXTRA_METRICS_MAX = 50;
/** Dimension conditions of one entry. */
export const AWS_EXTRA_DIMENSIONS_MAX = 10;
/** Series one entry reads per region, and every entry of a connection. */
export const AWS_EXTRA_SERIES_PER_ENTRY = 500;
export const AWS_EXTRA_SERIES_PER_ACCOUNT = 5_000;
/** The prefix of every extra metric's stored name. */
export const AWS_EXTRA_NAME_PREFIX = 'aws_cw_';
/** Excluded tag key globs (AwsTagImport.MAX_EXCLUDES) and their length. */
export const AWS_EXCLUDE_TAG_KEYS_MAX = 50;
export const AWS_EXCLUDE_TAG_KEY_LENGTH = 128;
/** Teams that see the connection's AWS resources. */
export const AWS_TEAMS_MAX = 20;
/** The services an endpoint override can name. */
export const AWS_ENDPOINT_SERVICES = ['monitoring', 'ec2', 'sts', 'kafka'] as const;
export type AwsEndpointService = (typeof AWS_ENDPOINT_SERVICES)[number];
/** The statistics an extra metric entry takes (the five plain ones or p50 to p99.9). */
export const AWS_EXTRA_STATS = ['Average', 'Sum', 'Minimum', 'Maximum', 'SampleCount'] as const;

/** A statistic of GetMetricData (AwsExtraMetrics.STAT). */
export const AWS_STAT_PATTERN =
  /^(?:Average|Sum|Minimum|Maximum|SampleCount|p[5-9][0-9](?:\.[0-9])?)$/;
/** A CloudWatch namespace (AwsExtraMetrics.NAMESPACE, also the agent's namespace). */
export const AWS_NAMESPACE_PATTERN = /^[0-9A-Za-z.\-_/#:]{1,255}$/;
/** A stored metric name (MetricTags.NAME). */
export const METRIC_NAME_PATTERN = /^[a-z_][a-z0-9_]{0,127}$/;
/** An external ID the role trusts (AwsRules.EXTERNAL_ID). */
export const EXTERNAL_ID_PATTERN = /^[A-Za-z0-9+=,.@:/_-]{2,1224}$/;

/** A DNS host name (AwsRules.DNS_HOST). */
const DNS_HOST = /^(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}$/;

/**
 * The AWS endpoint names of one service (AwsRules.serviceHost): `[vpce-<id>.]<service>[-fips]
 * [.<region>][.vpce]` under amazonaws.com, amazonaws.com.cn or api.aws. Another name under those
 * domains (an API Gateway or a load balancer anyone can create) is refused.
 */
function serviceHost(service: AwsEndpointService): RegExp {
  return new RegExp(
    `^(?:vpce-[a-z0-9]+(?:-[a-z0-9]+)*\\.)?${service}(?:-fips)?(?:\\.[a-z]{2}(?:-[a-z]+)+-[0-9]{1,2})?` +
      '(?:\\.vpce)?\\.(?:amazonaws\\.com|amazonaws\\.com\\.cn|api\\.aws)$',
  );
}

/** The server's codes of a refused endpoint URL (AwsRules.endpointOverride). */
export type EndpointUrlProblem =
  'invalid' | 'https_required' | 'host_not_allowed' | 'port_not_allowed' | 'path_not_allowed';

/** True if the text holds a space, a C0 control character or DEL. */
function hasControlOrSpace(text: string): boolean {
  for (let i = 0; i < text.length; i += 1) {
    const code = text.charCodeAt(i);
    if (code <= 0x20 || code === 0x7f) {
      return true;
    }
  }
  return false;
}

/**
 * What the server would say about an endpoint override URL of `service`, or null when it takes it
 * (AwsRules.endpointOverride): https, the service's own AWS endpoint name, port 443, no path, query,
 * fragment or user info.
 */
export function endpointUrlProblem(
  service: AwsEndpointService,
  value: string,
): EndpointUrlProblem | null {
  const v = value.trim();
  if (v === '' || v.length > 300 || hasControlOrSpace(v)) {
    return 'invalid';
  }
  const scheme = /^([A-Za-z][A-Za-z0-9+.-]*):/.exec(v);
  if (scheme === null) {
    return 'invalid';
  }
  if (scheme[1]?.toLowerCase() !== 'https') {
    return 'https_required';
  }
  let url: URL;
  try {
    url = new URL(v);
  } catch {
    return 'invalid';
  }
  // User info the URL parser leaves out (a bare "@") still reaches the server's parser.
  const rest = v.slice(scheme[0].length);
  const userInfo = rest.startsWith('//') && (rest.slice(2).split('/')[0] ?? '').includes('@');
  if (url.username !== '' || url.password !== '' || userInfo) {
    return 'host_not_allowed';
  }
  const host = url.hostname.toLowerCase();
  if (!DNS_HOST.test(host) || !serviceHost(service).test(host)) {
    return 'host_not_allowed';
  }
  if (url.port !== '' && url.port !== '443') {
    return 'port_not_allowed';
  }
  if ((url.pathname !== '' && url.pathname !== '/') || url.search !== '' || url.hash !== '') {
    return 'path_not_allowed';
  }
  // A bare "?" or "#" leaves URL.search and URL.hash empty; the server still sees them.
  if (/[?#]/.test(v)) {
    return 'path_not_allowed';
  }
  return null;
}

function slug(text: string): string {
  return text.toLowerCase().replace(/[^a-z0-9]/g, '_');
}

/**
 * The stored name an extra metric entry gets without a name of its own
 * (AwsExtraMetrics.derivedName): `aws_cw_<namespace>_<metric>`, lower case, every other character
 * an underscore, the `AWS/` prefix dropped, at most 128 characters.
 */
export function derivedExtraName(namespace: string, metric: string): string {
  const ns = namespace.slice(0, 4).toLowerCase() === 'aws/' ? namespace.slice(4) : namespace;
  return `${AWS_EXTRA_NAME_PREFIX}${slug(ns)}_${slug(metric)}`.slice(0, 128);
}

/**
 * The CloudFormation template that creates the read-only role in a member account (docs/install/
 * compose.md ch.16 "A role per AWS account"): the read-only policy and a trust policy that requires
 * the connection's external ID.
 */
export const AWS_ROLE_TEMPLATE = `AWSTemplateFormatVersion: "2010-09-09"
Description: Read-only role for Argos (EC2, MSK and CloudWatch metrics)
Parameters:
  ArgosPrincipalArn:
    Type: String
    Description: ARN of the IAM user or role the Argos server runs as
  ExternalId:
    Type: String
    Description: The external ID shown on the Argos connection
    MinLength: 2
Resources:
  ArgosReadOnlyRole:
    Type: AWS::IAM::Role
    Properties:
      RoleName: ArgosReadOnly
      MaxSessionDuration: 3600
      AssumeRolePolicyDocument:
        Version: "2012-10-17"
        Statement:
          - Effect: Allow
            Principal:
              AWS: !Ref ArgosPrincipalArn
            Action: sts:AssumeRole
            Condition:
              StringEquals:
                sts:ExternalId: !Ref ExternalId
      Policies:
        - PolicyName: ArgosAwsAccountRead
          PolicyDocument:
            Version: "2012-10-17"
            Statement:
              - Effect: Allow
                Action:
                  - ec2:DescribeInstances
                  - ec2:DescribeInstanceStatus
                  - kafka:ListClustersV2
                  - kafka:DescribeClusterV2
                  - kafka:ListNodes
                  - cloudwatch:ListMetrics
                  - cloudwatch:GetMetricData
                Resource: "*"
Outputs:
  RoleArn:
    Value: !GetAtt ArgosReadOnlyRole.Arn
`;

/** The deploy command of the role template with the connection's external ID filled in. */
export function roleDeployCommand(externalId: string): string {
  const id = externalId.trim() === '' ? '<external ID>' : externalId.trim();
  return [
    'aws cloudformation deploy --template-file argos-role.yaml \\',
    '  --stack-name argos-read-only --capabilities CAPABILITY_NAMED_IAM \\',
    `  --parameter-overrides ArgosPrincipalArn=<principal ARN> ExternalId=${id}`,
  ].join('\n');
}

/** Most AWS connections (AwsAccountRules). */
export const AWS_ACCOUNTS_MAX = 20;
export const AWS_SERVICES = ['ec2', 'msk'] as const;
export type AwsService = (typeof AWS_SERVICES)[number];
export const AWS_AUTH_MODES = ['access_key', 'instance_role'] as const;
export type AwsAuthMode = (typeof AWS_AUTH_MODES)[number];
/** Most regions of one connection. */
export const AWS_REGIONS_MAX = 10;
/** Most EC2 tag filters. */
export const AWS_TAG_FILTERS_MAX = 10;
/** Most flow-watched MSK clusters. */
export const AWS_FLOW_WATCH_MAX = 50;
export const AWS_DEFAULT_STATUS_INTERVAL = 60;
export const AWS_DEFAULT_CLOUDWATCH_INTERVAL = 300;
export const AWS_DEFAULT_COST_LIMIT_USD = 50;
export const AWS_INTERVAL_MIN = 60;
export const AWS_INTERVAL_MAX = 3600;
export const AWS_COST_LIMIT_MIN = 1;
export const AWS_COST_LIMIT_MAX = 10_000;
/** CloudWatch GetMetricData price per metric requested (docs/27 §3.1.5). */
export const AWS_USD_PER_METRIC = 0.01 / 1000;
/** Seconds of a month in the estimate (30 days). */
const MONTH_SECONDS = 30 * 24 * 3600;

export const ACCESS_KEY_ID_PATTERN = /^AKIA[A-Z0-9]{16}$/;
export const SECRET_ACCESS_KEY_PATTERN = /^[A-Za-z0-9/+=]{40}$/;
export const ROLE_ARN_PATTERN = /^arn:aws[a-z-]*:iam::\d{12}:role\/[\w+=,.@/-]{1,512}$/;
export const REGION_PATTERN = /^[a-z]{2}(-gov|-iso[a-z]?)?-[a-z]+-\d$/;

/**
 * The read-only IAM policy the connection needs (docs/27 §3.1.1, docs/install/compose.md ch.16):
 * EC2 inventory and status, MSK discovery, CloudWatch metrics and the caller identity.
 */
export const AWS_IAM_POLICY = JSON.stringify(
  {
    Version: '2012-10-17',
    Statement: [
      {
        Sid: 'ArgosReadOnly',
        Effect: 'Allow',
        Action: [
          'ec2:DescribeInstances',
          'ec2:DescribeInstanceStatus',
          'kafka:ListClustersV2',
          'kafka:DescribeClusterV2',
          'kafka:ListNodes',
          'cloudwatch:GetMetricData',
          'cloudwatch:ListMetrics',
          'sts:GetCallerIdentity',
        ],
        Resource: '*',
      },
    ],
  },
  null,
  2,
);

/**
 * The monthly CloudWatch estimate of `metricsPerPoll` metrics polled every `intervalSeconds`
 * (USD 0.01 per 1,000 metrics requested, 30 days): the form recomputes it as the interval changes.
 */
export function monthlyEstimateUsd(metricsPerPoll: number, intervalSeconds: number): number {
  if (!(intervalSeconds > 0) || !(metricsPerPoll > 0)) {
    return 0;
  }
  return metricsPerPoll * (MONTH_SECONDS / intervalSeconds) * AWS_USD_PER_METRIC;
}

/** The estimate and cap of a refused save (422 cost_limit), parsed from its detail. */
export interface CostLimitRefusal {
  readonly estimateUsd: number | null;
  readonly limitUsd: number | null;
}

/** Whether `error` is the cost cap refusal, with its figures when the detail carries them. */
export function costLimitRefusal(error: unknown): CostLimitRefusal | null {
  if (!isApiError(error) || error.code !== 'cost_limit') {
    return null;
  }
  for (const detail of error.details) {
    const match = /estimate_usd:([0-9.]+)>limit_usd:([0-9.]+)/.exec(detail.reason);
    if (match !== null) {
      return { estimateUsd: Number(match[1]), limitUsd: Number(match[2]) };
    }
  }
  return { estimateUsd: null, limitUsd: null };
}

export const awsAccountKeys = {
  all: () => ['admin', 'aws-accounts'] as const,
  list: () => ['admin', 'aws-accounts', 'list'] as const,
  presets: () => ['admin', 'aws-accounts', 'presets'] as const,
};

function signalOf(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

export async function listAwsAccounts(signal?: AbortSignal): Promise<Enveloped<AwsAccount[]>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/aws-accounts', 'get'>>(
    api().client.GET('/api/v1/admin/aws-accounts', signalOf(signal)),
  );
}

export async function createAwsAccount(body: AwsAccountRequest): Promise<AwsAccount> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/aws-accounts', 'post'>>(
    api().client.POST('/api/v1/admin/aws-accounts', { body }),
  );
  return result.data;
}

export async function updateAwsAccount(id: string, body: AwsAccountRequest): Promise<AwsAccount> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/aws-accounts/{id}', 'put'>>(
    api().client.PUT('/api/v1/admin/aws-accounts/{id}', { params: { path: { id } }, body }),
  );
  return result.data;
}

export async function deleteAwsAccount(id: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/admin/aws-accounts/{id}', { params: { path: { id } } }),
  );
}

/** Tests unsaved values; with `account_id` an absent secret uses the stored one. */
export async function testAwsAccount(body: AwsAccountTestRequest): Promise<AwsAccountTestResult> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/aws-accounts/test', 'post'>>(
    api().client.POST('/api/v1/admin/aws-accounts/test', { body }),
  );
  return result.data;
}

/** Tests a saved connection as it is. */
export async function testSavedAwsAccount(id: string): Promise<AwsAccountTestResult> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/aws-accounts/{id}/test', 'post'>>(
    api().client.POST('/api/v1/admin/aws-accounts/{id}/test', { params: { path: { id } } }),
  );
  return result.data;
}

/** The extra metric presets of the form (ALB, NLB, NAT gateway, EBS, SQS, Lambda). */
export async function listAwsPresets(signal?: AbortSignal): Promise<AwsExtraMetricPreset[]> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/aws-accounts/presets', 'get'>>(
    api().client.GET('/api/v1/admin/aws-accounts/presets', signalOf(signal)),
  );
  return result.data;
}

export function useAwsPresets(): UseQueryResult<AwsExtraMetricPreset[]> {
  return useQuery({
    queryKey: awsAccountKeys.presets(),
    queryFn: ({ signal }) => listAwsPresets(signal),
    staleTime: Number.POSITIVE_INFINITY,
  });
}

export function useAwsAccounts(enabled = true): UseQueryResult<Enveloped<AwsAccount[]>> {
  return useQuery({
    queryKey: awsAccountKeys.list(),
    queryFn: ({ signal }) => listAwsAccounts(signal),
    enabled,
    refetchInterval: 30_000,
    refetchIntervalInBackground: false,
  });
}
