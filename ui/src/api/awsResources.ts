// SPDX-License-Identifier: Apache-2.0
//
// Server calls of Infrastructure > AWS resources (docs/27 §3.1.8 item 10, ADR-0011 C-347): the
// aws_resource entities the caller may see (`GET /aws/resources`: the resources the extra metrics
// named, one per resource dimension value, and the collection entity of each connection and
// region), and one resource with the newest point of each of its series of the last 3 hours and its
// open alerts (`GET /aws/resources/{entityId}`, 404 when hidden or not an AWS resource). The menu
// item shows only to a user who sees at least one (the same list, asked every ten minutes).
// Generated types only (03 §3.3); names, namespaces, tags and labels are collected strings
// (Untrusted, SafeText only).
import { keepPreviousData, useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, unwrap, type EnvelopeOf } from './client';
import type { components } from './generated/schema';

type Schemas = components['schemas'];

export type AwsResource = Schemas['AwsResourceView'];
export type AwsResourceDetail = Schemas['AwsResourceDetailView'];
export type AwsResourceMetric = Schemas['AwsResourceMetricView'];
export type AwsResourceAlert = Schemas['AwsResourceAlertView'];

/** Refresh of the AWS resource screens (CloudWatch points arrive every few minutes). */
export const AWS_RESOURCES_REFRESH_MS = 60_000;
/** Most rows of the list (AwsResourcesController). */
export const AWS_RESOURCES_LIMIT = 500;

export interface AwsResourceListParams {
  /** Part of the name, the identity or a tag value. */
  readonly q?: string;
  /** A CloudWatch namespace, e.g. AWS/ApplicationELB. */
  readonly namespace?: string;
  /** The 12-digit AWS account id. */
  readonly awsAccount?: string;
  readonly region?: string;
}

export const awsResourceKeys = {
  all: () => ['aws-resources'] as const,
  list: (params: AwsResourceListParams) => ['aws-resources', 'list', params] as const,
  detail: (entityId: string) => ['aws-resources', 'detail', entityId] as const,
  present: () => ['aws-resources', 'present'] as const,
};

function signalOf(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

function blankToUndefined(value: string | undefined): string | undefined {
  const v = value?.trim();
  return v === undefined || v === '' ? undefined : v;
}

/** The query of a list request (empty values left out). */
export function awsResourceListQuery(params: AwsResourceListParams): {
  q?: string;
  namespace?: string;
  aws_account?: string;
  region?: string;
} {
  const query: { q?: string; namespace?: string; aws_account?: string; region?: string } = {};
  const q = blankToUndefined(params.q);
  const namespace = blankToUndefined(params.namespace);
  const account = blankToUndefined(params.awsAccount);
  const region = blankToUndefined(params.region);
  if (q !== undefined) query.q = q;
  if (namespace !== undefined) query.namespace = namespace;
  if (account !== undefined) query.aws_account = account;
  if (region !== undefined) query.region = region;
  return query;
}

/** A list answer: the rows and whether the server cut the list at its upper bound. */
export interface AwsResourceList {
  readonly resources: AwsResource[];
  readonly truncated: boolean;
}

export async function listAwsResources(
  params: AwsResourceListParams,
  signal?: AbortSignal,
): Promise<AwsResourceList> {
  const result = await unwrap<EnvelopeOf<'/api/v1/aws/resources', 'get'>>(
    api().client.GET('/api/v1/aws/resources', {
      params: { query: awsResourceListQuery(params) },
      ...signalOf(signal),
    }),
  );
  return { resources: result.data, truncated: result.meta.truncated === true };
}

export async function getAwsResource(
  entityId: string,
  signal?: AbortSignal,
): Promise<AwsResourceDetail> {
  const result = await unwrap<EnvelopeOf<'/api/v1/aws/resources/{entityId}', 'get'>>(
    api().client.GET('/api/v1/aws/resources/{entityId}', {
      params: { path: { entityId } },
      ...signalOf(signal),
    }),
  );
  return result.data;
}

/**
 * Whether the caller sees at least one AWS resource: the list as the teams see it (the same query
 * as the list screen without filters; at most AWS_RESOURCES_LIMIT rows from the server's memory).
 */
export async function hasAwsResources(signal?: AbortSignal): Promise<boolean> {
  const list = await listAwsResources({}, signal);
  return list.resources.length > 0;
}

export function useAwsResources(params: AwsResourceListParams): UseQueryResult<AwsResourceList> {
  return useQuery({
    queryKey: awsResourceKeys.list(params),
    queryFn: ({ signal }) => listAwsResources(params, signal),
    placeholderData: keepPreviousData,
    refetchInterval: AWS_RESOURCES_REFRESH_MS,
    refetchIntervalInBackground: false,
  });
}

export function useAwsResource(entityId: string | null): UseQueryResult<AwsResourceDetail> {
  return useQuery({
    queryKey: awsResourceKeys.detail(entityId ?? ''),
    queryFn: ({ signal }) => getAwsResource(entityId ?? '', signal),
    enabled: entityId !== null,
    retry: false,
    refetchInterval: AWS_RESOURCES_REFRESH_MS,
    refetchIntervalInBackground: false,
  });
}

/**
 * Whether the menu shows "AWS resources": asked once in a while, never retried; false until known
 * and when it cannot be read (the route still opens).
 */
export function useAwsResourcesPresent(enabled: boolean): boolean {
  const query = useQuery({
    queryKey: awsResourceKeys.present(),
    queryFn: ({ signal }) => hasAwsResources(signal),
    enabled,
    staleTime: 300_000,
    refetchInterval: 600_000,
    refetchIntervalInBackground: false,
    retry: false,
  });
  return query.data === true;
}
