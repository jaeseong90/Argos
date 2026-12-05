// SPDX-License-Identifier: Apache-2.0
//
// Teams (docs/14 §4.14, docs/15 §9.10, ADR-0010 C-284): the team list every signed-in user reads
// for the team filter and "My teams" (`GET /teams`), the administration of teams, their members
// and services (`/admin/teams*`), and the caller's own e-mail address (`/account/email`). Team
// names, descriptions, user names and group names are typed strings (SafeText only); the e-mail
// address is personal data and stays in component state and the query cache of the account page.
import { useQuery } from '@tanstack/react-query';

import { api, expectNoContent, unwrap, type EnvelopeOf } from './client';
import { isApiError } from './errors';
import type { components } from './generated/schema';

export type Team = components['schemas']['Team'];
export type AdminTeam = components['schemas']['AdminTeam'];
export type AdminTeamDetail = components['schemas']['AdminTeamDetail'];
export type TeamMember = components['schemas']['TeamMember'];
export type TeamServices = components['schemas']['TeamServices'];

/** Longest team name the server takes. */
export const TEAM_NAME_MAX = 64;
/** Longest team description the server takes. */
export const TEAM_DESCRIPTION_MAX = 256;
/** Most teams a user belongs to. */
export const TEAMS_PER_USER_MAX = 20;
/** Longest e-mail address the server takes. */
export const EMAIL_MAX = 254;

/**
 * True for the 409 of a team or user delete while a notification policy still names it (ADR-0010
 * C-284 (7): `invalid_state` with the detail `team: in_use` or `user: in_use`).
 */
export function isNamedByPolicy(error: unknown, field: 'team' | 'user'): boolean {
  return (
    isApiError(error) &&
    error.status === 409 &&
    error.code === 'invalid_state' &&
    error.hasDetail('in_use', field)
  );
}

export const teamKeys = {
  all: () => ['teams'] as const,
  list: () => ['teams', 'list'] as const,
  admin: () => ['teams', 'admin'] as const,
  adminList: () => ['teams', 'admin', 'list'] as const,
  adminDetail: (id: string) => ['teams', 'admin', 'detail', id] as const,
  email: () => ['account', 'email'] as const,
};

/** Every team with the caller's membership and the applications of it the caller may see. */
export async function listTeams() {
  return unwrap<EnvelopeOf<'/api/v1/teams', 'get'>>(api().client.GET('/api/v1/teams'));
}

/** The teams for filters (cached for a minute: they change rarely). */
export function useTeams() {
  return useQuery({ queryKey: teamKeys.list(), queryFn: listTeams, staleTime: 60_000 });
}

export async function listAdminTeams() {
  return unwrap<EnvelopeOf<'/api/v1/admin/teams', 'get'>>(api().client.GET('/api/v1/admin/teams'));
}

export function useAdminTeams() {
  return useQuery({ queryKey: teamKeys.adminList(), queryFn: listAdminTeams, staleTime: 5_000 });
}

export async function getAdminTeam(id: string): Promise<AdminTeamDetail> {
  return (
    await unwrap<EnvelopeOf<'/api/v1/admin/teams/{teamId}', 'get'>>(
      api().client.GET('/api/v1/admin/teams/{teamId}', { params: { path: { teamId: id } } }),
    )
  ).data;
}

export function useAdminTeam(id: string | undefined) {
  return useQuery({
    queryKey: teamKeys.adminDetail(id ?? ''),
    queryFn: () => getAdminTeam(id ?? ''),
    enabled: id !== undefined && id !== '',
    staleTime: 5_000,
  });
}

export async function createTeam(input: {
  readonly name: string;
  readonly description: string;
}): Promise<AdminTeamDetail> {
  return (
    await unwrap<EnvelopeOf<'/api/v1/admin/teams', 'post'>>(
      api().client.POST('/api/v1/admin/teams', {
        body: {
          name: input.name,
          ...(input.description === '' ? {} : { description: input.description }),
        },
      }),
    )
  ).data;
}

/** Renames a team or changes its description (an empty description clears it). */
export async function patchTeam(
  id: string,
  body: { readonly name?: string; readonly description?: string },
): Promise<AdminTeamDetail> {
  return (
    await unwrap<EnvelopeOf<'/api/v1/admin/teams/{teamId}', 'patch'>>(
      api().client.PATCH('/api/v1/admin/teams/{teamId}', {
        params: { path: { teamId: id } },
        body,
      }),
    )
  ).data;
}

export async function deleteTeam(id: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/admin/teams/{teamId}', { params: { path: { teamId: id } } }),
  );
}

/** Replaces the members (the complete set of user ids). */
export async function replaceTeamMembers(
  id: string,
  userIds: readonly string[],
): Promise<AdminTeamDetail> {
  return (
    await unwrap<EnvelopeOf<'/api/v1/admin/teams/{teamId}/members', 'put'>>(
      api().client.PUT('/api/v1/admin/teams/{teamId}/members', {
        params: { path: { teamId: id } },
        body: { user_ids: [...userIds] },
      }),
    )
  ).data;
}

/** Replaces the services: applications and application groups. */
export async function replaceTeamServices(
  id: string,
  services: { readonly apps: readonly number[]; readonly groups: readonly string[] },
): Promise<AdminTeamDetail> {
  return (
    await unwrap<EnvelopeOf<'/api/v1/admin/teams/{teamId}/apps', 'put'>>(
      api().client.PUT('/api/v1/admin/teams/{teamId}/apps', {
        params: { path: { teamId: id } },
        body: { apps: [...services.apps], groups: [...services.groups] },
      }),
    )
  ).data;
}

/** The caller's e-mail address, or null. */
export async function getAccountEmail(): Promise<string | null> {
  const body = await unwrap<EnvelopeOf<'/api/v1/account/email', 'get'>>(
    api().client.GET('/api/v1/account/email'),
  );
  return body.data.email === null ? null : String(body.data.email);
}

/** Sets (or, with an empty address, clears) the caller's e-mail address. */
export async function putAccountEmail(current: string, email: string): Promise<string | null> {
  const body = await unwrap<EnvelopeOf<'/api/v1/account/email', 'put'>>(
    api().client.PUT('/api/v1/account/email', { body: { current, email } }),
  );
  return body.data.email === null ? null : String(body.data.email);
}

/**
 * The form check of an e-mail address before it is sent (the server decides): one `@`, a local
 * part of at most 64 characters and a dotted domain, no spaces. Empty is valid (it clears it).
 */
export function validEmail(raw: string): boolean {
  const value = raw.trim();
  if (value === '') {
    return true;
  }
  if (value.length > EMAIL_MAX) {
    return false;
  }
  const at = value.indexOf('@');
  if (at < 1 || at > 64 || value.indexOf('@', at + 1) !== -1) {
    return false;
  }
  return /^[A-Za-z0-9!#$%&'*+/=?^_`{|}~.-]+@[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)+$/.test(
    value,
  );
}
