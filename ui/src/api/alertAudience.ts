// SPDX-License-Identifier: Apache-2.0
//
// Who gets alerts besides channels (docs/14 §4.13, §4.14, ADR-0010 C-284 (5), (6)): a team's
// notification settings (`/admin/teams/{teamId}/notifications`, administrators), the caller's own
// alert subscriptions ("My notifications", `/account/notifications`) and the teams and users a
// notification policy can name (`/alerts/routing/recipients`). No body ever holds an e-mail address;
// names are typed strings (SafeText only). Through the generated client only (03 §3.3).
import { useQuery } from '@tanstack/react-query';

import { api, unwrap, type EnvelopeOf } from './client';
import type { components } from './generated/schema';

export type TeamNotifications = components['schemas']['TeamNotifications'];
export type TeamNotificationsRequest = components['schemas']['TeamNotificationsRequest'];
export type AlertSubscriptions = components['schemas']['AlertSubscriptions'];
export type AlertSubscription = components['schemas']['AlertSubscription'];
export type AlertSubscriptionRequest = components['schemas']['AlertSubscriptionRequest'];
export type SubscriptionKind = AlertSubscriptionRequest['kind'];
export type MinSeverity = 'warn' | 'critical';
export type AlertRoutingRecipients = components['schemas']['AlertRoutingRecipients'];
export type AlertRoutingRecipientTeam = components['schemas']['AlertRoutingRecipientTeam'];
export type AlertRoutingRecipientUser = components['schemas']['AlertRoutingRecipientUser'];

/** Server limits (TeamNotificationService, SubscriptionService, RoutingCodec; C-284). */
export const AUDIENCE_LIMITS = {
  teamChannels: 10,
  subscriptions: 50,
  policyTeams: 10,
  policyUsers: 20,
  groupChars: 64,
} as const;

export const audienceKeys = {
  all: () => ['alert-audience'] as const,
  team: (teamId: string) => ['alert-audience', 'team', teamId] as const,
  mine: () => ['alert-audience', 'mine'] as const,
  recipients: () => ['alert-audience', 'recipients'] as const,
} as const;

/** `GET /admin/teams/{teamId}/notifications`. */
export async function getTeamNotifications(teamId: string): Promise<TeamNotifications> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/teams/{teamId}/notifications', 'get'>>(
    api().client.GET('/api/v1/admin/teams/{teamId}/notifications', {
      params: { path: { teamId } },
    }),
  );
  return result.data;
}

export function useTeamNotifications(teamId: string) {
  return useQuery({
    queryKey: audienceKeys.team(teamId),
    queryFn: () => getTeamNotifications(teamId),
    enabled: teamId !== '',
  });
}

/** `PUT /admin/teams/{teamId}/notifications` (absent fields keep their value). */
export async function putTeamNotifications(
  teamId: string,
  body: TeamNotificationsRequest,
): Promise<TeamNotifications> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/teams/{teamId}/notifications', 'put'>>(
    api().client.PUT('/api/v1/admin/teams/{teamId}/notifications', {
      params: { path: { teamId } },
      body,
    }),
  );
  return result.data;
}

/** `GET /account/notifications`: the caller's subscriptions. */
export async function getMyNotifications(): Promise<AlertSubscriptions> {
  const result = await unwrap<EnvelopeOf<'/api/v1/account/notifications', 'get'>>(
    api().client.GET('/api/v1/account/notifications'),
  );
  return result.data;
}

export function useMyNotifications() {
  return useQuery({ queryKey: audienceKeys.mine(), queryFn: getMyNotifications });
}

/** `PUT /account/notifications`: the complete new list. */
export async function putMyNotifications(
  subscriptions: readonly AlertSubscriptionRequest[],
): Promise<AlertSubscriptions> {
  const result = await unwrap<EnvelopeOf<'/api/v1/account/notifications', 'put'>>(
    api().client.PUT('/api/v1/account/notifications', {
      body: { subscriptions: [...subscriptions] },
    }),
  );
  return result.data;
}

/** `GET /alerts/routing/recipients`: the teams and users a policy can name. */
export async function listRecipients(signal?: AbortSignal): Promise<AlertRoutingRecipients> {
  const result = await unwrap<EnvelopeOf<'/api/v1/alerts/routing/recipients', 'get'>>(
    api().client.GET('/api/v1/alerts/routing/recipients', signal === undefined ? {} : { signal }),
  );
  return result.data;
}

export function useRecipients(enabled = true) {
  return useQuery({
    queryKey: audienceKeys.recipients(),
    queryFn: ({ signal }) => listRecipients(signal),
    staleTime: 30_000,
    enabled,
  });
}

/** The request of a stored subscription (the response's `accessible` is not sent back). */
export function subscriptionRequest(s: AlertSubscription): AlertSubscriptionRequest {
  return {
    kind: s.kind,
    ...(s.app_id === null ? {} : { app_id: s.app_id }),
    ...(s.app_group === null ? {} : { app_group: s.app_group }),
    min_severity: s.min_severity,
    include_resolved: s.include_resolved,
  };
}

/** The key of a subscription's target: one subscription per target. */
export function subscriptionKey(s: {
  readonly kind: string;
  readonly app_id?: number | null;
  readonly app_group?: string | null;
}): string {
  switch (s.kind) {
    case 'app':
      return `app:${String(s.app_id ?? '')}`;
    case 'group':
      return `group:${s.app_group ?? ''}`;
    default:
      return s.kind;
  }
}
