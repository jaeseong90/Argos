// SPDX-License-Identifier: Apache-2.0
//
// Server calls of Administration > Integrations > AWS accounts (docs/27 §3.1, §4, ADR-0011 C-333,
// C-334): the AWS connections (list, create, update, delete), the connection test with unsaved
// values or a saved connection's, and their per-region health and cost (the monthly CloudWatch
// estimate, the cap and what the cap left out). Generated types only (03 §3.3).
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

export function useAwsAccounts(enabled = true): UseQueryResult<Enveloped<AwsAccount[]>> {
  return useQuery({
    queryKey: awsAccountKeys.list(),
    queryFn: ({ signal }) => listAwsAccounts(signal),
    enabled,
    refetchInterval: 30_000,
    refetchIntervalInBackground: false,
  });
}
