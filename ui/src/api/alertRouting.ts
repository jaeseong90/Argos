// SPDX-License-Identifier: Apache-2.0
//
// Server calls of the alert routing screen and the rule editor's routing preview (docs/14 §4.13
// `/alerts/routing/*`, ADR-0010 C-274) through the generated client: the ordered notification
// policies (list, create, replace, delete, reorder), the inhibition rules (list, create, replace,
// delete), the change history and the preview of a rule or a label set. No hand-written requests
// (03 §3.3); errors come back as ApiError (docs/14 §2.6: 400 invalid_request with one detail per
// field, 400 limit_exceeded at 100 policies or 50 inhibition rules, 409 invalid_state when a
// reorder names other policies than the stored ones).
//
// Query keys live here under the `alert-routing` prefix; every change invalidates the prefix.
import { api, expectNoContent, unwrap, type EnvelopeOf } from './client';
import type { components } from './generated/schema';

export type AlertPolicy = components['schemas']['AlertPolicy'];
export type AlertPolicyRequest = components['schemas']['AlertPolicyRequest'];
export type AlertInhibition = components['schemas']['AlertInhibition'];
export type AlertInhibitionRequest = components['schemas']['AlertInhibitionRequest'];
export type AlertLabelMatcher = components['schemas']['AlertLabelMatcher'];
export type AlertLabelMatcherRequest = components['schemas']['AlertLabelMatcherRequest'];
export type MatcherOp = AlertLabelMatcherRequest['op'];
export type AlertRoutingPreview = components['schemas']['AlertRoutingPreview'];
export type AlertRoutingPreviewResult = components['schemas']['AlertRoutingPreviewResult'];
export type AlertRoutingPreviewRequest = components['schemas']['AlertRoutingPreviewRequest'];
export type AlertRoutingChange = components['schemas']['AlertRoutingChange'];

/** Server limits (RoutingService, RoutingCodec, ADR-0010 C-274). */
export const ROUTING_LIMITS = {
  policies: 100,
  inhibitions: 50,
  matchers: 8,
  inValues: 20,
  channels: 10,
  teams: 10,
  users: 20,
  labelList: 10,
  nameChars: 128,
  matchValueChars: 256,
  globChars: 64,
  minRenotifyS: 5 * 60,
} as const;

export const MATCHER_OPS: readonly MatcherOp[] = ['=', '!=', 'in', 'glob'];

export const routingKeys = {
  all: () => ['alert-routing'] as const,
  policies: () => ['alert-routing', 'policies'] as const,
  inhibitions: () => ['alert-routing', 'inhibitions'] as const,
  history: () => ['alert-routing', 'history'] as const,
} as const;

/** `GET /alerts/routing/policies`: every policy in evaluation order. */
export async function listPolicies(signal?: AbortSignal): Promise<readonly AlertPolicy[]> {
  const result = await unwrap<EnvelopeOf<'/api/v1/alerts/routing/policies', 'get'>>(
    api().client.GET('/api/v1/alerts/routing/policies', signal === undefined ? {} : { signal }),
  );
  return result.data;
}

/** `POST /alerts/routing/policies` (201, appended after the last one). */
export async function createPolicy(body: AlertPolicyRequest): Promise<AlertPolicy> {
  const result = await unwrap<EnvelopeOf<'/api/v1/alerts/routing/policies', 'post'>>(
    api().client.POST('/api/v1/alerts/routing/policies', { body }),
  );
  return result.data;
}

/** `PUT /alerts/routing/policies/{policyId}` (its position stays). */
export async function updatePolicy(
  policyId: string,
  body: AlertPolicyRequest,
): Promise<AlertPolicy> {
  const result = await unwrap<EnvelopeOf<'/api/v1/alerts/routing/policies/{policyId}', 'put'>>(
    api().client.PUT('/api/v1/alerts/routing/policies/{policyId}', {
      params: { path: { policyId } },
      body,
    }),
  );
  return result.data;
}

/** `DELETE /alerts/routing/policies/{policyId}` (the policies after it move up). */
export async function deletePolicy(policyId: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/alerts/routing/policies/{policyId}', {
      params: { path: { policyId } },
    }),
  );
}

/** `PUT /alerts/routing/policies/order`: every policy id once, in the new order. */
export async function reorderPolicies(
  policyIds: readonly string[],
): Promise<readonly AlertPolicy[]> {
  const result = await unwrap<EnvelopeOf<'/api/v1/alerts/routing/policies/order', 'put'>>(
    api().client.PUT('/api/v1/alerts/routing/policies/order', {
      body: { policy_ids: [...policyIds] },
    }),
  );
  return result.data;
}

/** `GET /alerts/routing/inhibitions`: every inhibition rule, oldest first. */
export async function listInhibitions(signal?: AbortSignal): Promise<readonly AlertInhibition[]> {
  const result = await unwrap<EnvelopeOf<'/api/v1/alerts/routing/inhibitions', 'get'>>(
    api().client.GET('/api/v1/alerts/routing/inhibitions', signal === undefined ? {} : { signal }),
  );
  return result.data;
}

/** `POST /alerts/routing/inhibitions` (201). */
export async function createInhibition(body: AlertInhibitionRequest): Promise<AlertInhibition> {
  const result = await unwrap<EnvelopeOf<'/api/v1/alerts/routing/inhibitions', 'post'>>(
    api().client.POST('/api/v1/alerts/routing/inhibitions', { body }),
  );
  return result.data;
}

/** `PUT /alerts/routing/inhibitions/{inhibitionId}`. */
export async function updateInhibition(
  inhibitionId: string,
  body: AlertInhibitionRequest,
): Promise<AlertInhibition> {
  const result = await unwrap<
    EnvelopeOf<'/api/v1/alerts/routing/inhibitions/{inhibitionId}', 'put'>
  >(
    api().client.PUT('/api/v1/alerts/routing/inhibitions/{inhibitionId}', {
      params: { path: { inhibitionId } },
      body,
    }),
  );
  return result.data;
}

/** `DELETE /alerts/routing/inhibitions/{inhibitionId}`. */
export async function deleteInhibition(inhibitionId: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/alerts/routing/inhibitions/{inhibitionId}', {
      params: { path: { inhibitionId } },
    }),
  );
}

/**
 * `POST /alerts/routing/preview`: for a rule one result per severity of its condition, for a label
 * set one result. Nothing is stored or sent.
 */
export async function previewRouting(
  body: AlertRoutingPreviewRequest,
  signal?: AbortSignal,
): Promise<readonly AlertRoutingPreviewResult[]> {
  const result = await unwrap<EnvelopeOf<'/api/v1/alerts/routing/preview', 'post'>>(
    api().client.POST('/api/v1/alerts/routing/preview', {
      body,
      ...(signal === undefined ? {} : { signal }),
    }),
  );
  return result.data.results;
}
