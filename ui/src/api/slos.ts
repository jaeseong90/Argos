// SPDX-License-Identifier: Apache-2.0
//
// Service level objectives (docs/14 §4.21, docs/15 §9.19, ADR-0010 C-285 (9)) through the
// generated client: the SLO list with statuses (application, team and status filters), one SLO with
// its alert rules, the hourly window charts, create, change, delete and the two burn-rate alert
// rules. The cache keys of these queries live in this file only (prefix 'slos'). Ratios are 0..1
// (`sli`, `budget_remaining`, which is negative when the budget is overspent); targets are percent
// (99.9); burn rates are multiples. A value that needs a request is null without one (no data).
// Errors come back as ApiError: 400 invalid_request (one detail per field), 400 limit_exceeded
// (`slos: too_many` above 500, `too_many_for_app` above 50 per application), 409 already_exists
// (`name: taken`), 404 for an SLO of an application the caller may not see.
import { useQuery } from '@tanstack/react-query';

import { api, expectNoContent, unwrap, type Enveloped, type EnvelopeOf } from './client';
import { isApiError } from './errors';
import type { components } from './generated/schema';

export type Slo = components['schemas']['Slo'];
export type SloStatus = components['schemas']['SloStatus'];
export type SloDetail = components['schemas']['SloDetail'];
export type SloAlertRule = components['schemas']['SloAlertRule'];
export type SloSeries = components['schemas']['SloSeries'];
export type SloSeriesPoint = components['schemas']['SloSeriesPoint'];
export type SloRuleCreation = components['schemas']['SloRuleCreation'];
export type SloState = SloStatus['state'];
export type SloSliType = Slo['sli_type'];
export type SloLatencyThreshold = NonNullable<Slo['latency_threshold']>;

type ListEnvelope = EnvelopeOf<'/api/v1/slos', 'get'>;
type CreateEnvelope = EnvelopeOf<'/api/v1/slos', 'post'>;
type GetEnvelope = EnvelopeOf<'/api/v1/slos/{sloId}', 'get'>;
type UpdateEnvelope = EnvelopeOf<'/api/v1/slos/{sloId}', 'put'>;
type SeriesEnvelope = EnvelopeOf<'/api/v1/slos/{sloId}/series', 'get'>;
type RulesEnvelope = EnvelopeOf<'/api/v1/slos/{sloId}/alert-rules', 'post'>;

/** Longest SLO name the server takes. */
export const SLO_NAME_MAX = 100;
/** Longest description the server takes. */
export const SLO_DESCRIPTION_MAX = 1_000;
/** Lowest and highest target in percent (two decimals). */
export const SLO_TARGET_MIN = 90;
export const SLO_TARGET_MAX = 99.99;
/** The rolling windows. */
export const SLO_WINDOWS = [7, 28, 30] as const;
/** The SLO states, worst first (the list order). */
export const SLO_STATES = ['exhausted', 'at_risk', 'healthy', 'no_data'] as const;
/** The burn-rate windows the API lists, in order. */
export const SLO_BURN_WINDOWS = ['5m', '30m', '1h', '6h', '24h'] as const;
/** The thresholds of the burn-rate rules made from an SLO (fast critical, slow warn). */
export const SLO_FAST_BURN = 14.4;
export const SLO_SLOW_BURN = 6;

/** The filters of the SLO list. */
export interface SloFilter {
  /** One application's SLOs. */
  readonly app?: number | undefined;
  /** The team filter (a team id or `mine`, ADR-0010 C-284 (3)): owned by or of the team(s). */
  readonly team?: string | undefined;
  readonly state?: SloState | undefined;
}

/** Cache keys (all start with 'slos'). */
export const sloKeys = {
  all: () => ['slos'] as const,
  list: (filter: SloFilter) =>
    ['slos', 'list', filter.app ?? null, filter.team ?? null, filter.state ?? null] as const,
  detail: (id: number) => ['slos', 'detail', id] as const,
  series: (id: number) => ['slos', 'series', id] as const,
};

function withSignal(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

/** The SLOs the caller may see, worst status first (at most 500, `meta.truncated`). */
export async function listSlos(filter: SloFilter, signal?: AbortSignal): Promise<Enveloped<Slo[]>> {
  const query: { app?: number; team?: string; state?: SloState } = {};
  if (filter.app !== undefined) {
    query.app = filter.app;
  }
  if (filter.team !== undefined) {
    query.team = filter.team;
  }
  if (filter.state !== undefined) {
    query.state = filter.state;
  }
  return unwrap<ListEnvelope>(
    api().client.GET('/api/v1/slos', { params: { query }, ...withSignal(signal) }),
  );
}

/** The SLO list (the statuses change by the minute: refetched every minute). */
export function useSlos(filter: SloFilter, enabled = true) {
  return useQuery({
    queryKey: sloKeys.list(filter),
    queryFn: ({ signal }) => listSlos(filter, signal),
    enabled,
    refetchInterval: 60_000,
  });
}

/** One SLO with its alert rules. */
export async function getSlo(id: number, signal?: AbortSignal): Promise<SloDetail> {
  const result = await unwrap<GetEnvelope>(
    api().client.GET('/api/v1/slos/{sloId}', {
      params: { path: { sloId: String(id) } },
      ...withSignal(signal),
    }),
  );
  return result.data;
}

/** The hourly charts of the SLO window. */
export async function getSloSeries(id: number, signal?: AbortSignal): Promise<SloSeries> {
  const result = await unwrap<SeriesEnvelope>(
    api().client.GET('/api/v1/slos/{sloId}/series', {
      params: { path: { sloId: String(id) } },
      ...withSignal(signal),
    }),
  );
  return result.data;
}

/** What the SLO editor sends. */
export interface SloInput {
  readonly name: string;
  readonly description: string | null;
  readonly appId: number;
  /** One service's key, or null for every service of the application. */
  readonly serviceId: string | null;
  readonly sliType: SloSliType;
  /** Required for latency, null for availability. */
  readonly latencyThreshold: SloLatencyThreshold | null;
  readonly targetPercent: number;
  readonly windowDays: (typeof SLO_WINDOWS)[number];
  readonly teamId: string | null;
}

/** The request body of an input. */
export function sloBody(input: SloInput): components['schemas']['SloRequest'] {
  const body: components['schemas']['SloRequest'] = {
    name: input.name.trim(),
    app_id: input.appId,
    sli_type: input.sliType,
    target_percent: input.targetPercent,
    window_days: input.windowDays,
  };
  const description = input.description?.trim() ?? '';
  if (description !== '') {
    body.description = description;
  }
  if (input.serviceId !== null) {
    body.service_id = input.serviceId;
  }
  if (input.sliType === 'latency' && input.latencyThreshold !== null) {
    body.latency_threshold = input.latencyThreshold;
  }
  if (input.teamId !== null) {
    body.team_id = input.teamId;
  }
  return body;
}

/** Creates an SLO (operators and administrators). */
export async function createSlo(input: SloInput): Promise<Slo> {
  const result = await unwrap<CreateEnvelope>(
    api().client.POST('/api/v1/slos', { body: sloBody(input) }),
  );
  return result.data;
}

/** Replaces an SLO (its application cannot change). */
export async function updateSlo(id: number, input: SloInput): Promise<Slo> {
  const result = await unwrap<UpdateEnvelope>(
    api().client.PUT('/api/v1/slos/{sloId}', {
      params: { path: { sloId: String(id) } },
      body: sloBody(input),
    }),
  );
  return result.data;
}

/** Deletes an SLO and its alert rules. */
export async function deleteSlo(id: number): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/slos/{sloId}', { params: { path: { sloId: String(id) } } }),
  );
}

/** Creates the fast and slow burn-rate alert rules of an SLO; existing ones are skipped. */
export async function createSloAlertRules(id: number): Promise<SloRuleCreation> {
  const result = await unwrap<RulesEnvelope>(
    api().client.POST('/api/v1/slos/{sloId}/alert-rules', {
      params: { path: { sloId: String(id) } },
    }),
  );
  return result.data;
}

/** The field and reason of the first detail of an SLO save error, for the form. */
export function sloErrorDetail(error: unknown): { field: string; reason: string } | null {
  if (!isApiError(error)) {
    return null;
  }
  const first = error.details[0];
  return first === undefined ? null : { field: first.field ?? '', reason: first.reason };
}

/** The deploy markers of the SLO window (docs/14 §4.12, type deploy). */
export async function listSloDeploys(
  appId: number,
  from: string,
  to: string,
  signal?: AbortSignal,
) {
  return unwrap<EnvelopeOf<'/api/v1/apps/{appId}/events', 'get'>>(
    api().client.GET('/api/v1/apps/{appId}/events', {
      params: { path: { appId }, query: { from, to, type: ['deploy'] } },
      ...withSignal(signal),
    }),
  );
}
