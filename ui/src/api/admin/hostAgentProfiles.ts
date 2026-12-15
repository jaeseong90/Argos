// SPDX-License-Identifier: Apache-2.0
//
// Server calls of the host agent's collection profiles (docs/27 §3.3.11, ADR-0011 C-342):
// list, read, create, change (with the version the change was made on, so a concurrent change is
// a 409 instead of a lost update), delete, preview (the normalised option lines, the problems
// with the rules of install.sh, the warnings for paths hosts with the default local policy refuse,
// the settings body and the configuration a host renders), the assignment of a profile to hosts
// and the default profile of a host token. Administrators only. Generated types only (03 §3.3).
//
// A profile holds collection options (log paths, URLs, process names), never a token: the host
// reads its token from its own file and the server never sends one in a profile.
import { keepPreviousData, useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, expectNoContent, unwrap, type Enveloped, type EnvelopeOf } from '../client';
import type { components } from '../generated/schema';

type Schemas = components['schemas'];

export type HostAgentProfile = Schemas['ProfileResponse'];
export type ProfilePreview = Schemas['PreviewResponse'];
export type OptionProblem = Schemas['OptionProblem'];
export type ProfileAssignResult = Schemas['AssignResponse'];
export type TokenDefaultResult = Schemas['TokenDefaultResponse'];

/** Longest profile name and description (HostSettingsService). */
export const PROFILE_NAME_MAX = 64;
export const PROFILE_DESCRIPTION_MAX = 512;
/** Hosts of one assignment request (PUT profile-assignments). */
export const PROFILE_ASSIGN_MAX = 1000;

export const hostAgentProfileKeys = {
  all: () => ['admin', 'host-agents', 'profiles'] as const,
  list: () => ['admin', 'host-agents', 'profiles', 'list'] as const,
  one: (profileId: string) => ['admin', 'host-agents', 'profiles', 'one', profileId] as const,
  preview: (options: string) => ['admin', 'host-agents', 'profiles', 'preview', options] as const,
};

function signalOf(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

/** The profiles, the built-in Default first, then by name. */
export async function listHostAgentProfiles(
  signal?: AbortSignal,
): Promise<Enveloped<HostAgentProfile[]>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/host-agents/profiles', 'get'>>(
    api().client.GET('/api/v1/admin/host-agents/profiles', signalOf(signal)),
  );
}

export async function getHostAgentProfile(
  profileId: string,
  signal?: AbortSignal,
): Promise<HostAgentProfile> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/host-agents/profiles/{profileId}', 'get'>>(
    api().client.GET('/api/v1/admin/host-agents/profiles/{profileId}', {
      params: { path: { profileId } },
      ...signalOf(signal),
    }),
  );
  return result.data;
}

/** What the editor saves: the name, the description and the option lines. */
export interface ProfileDraft {
  readonly name: string;
  readonly description: string;
  readonly options: string;
}

/**
 * Creates a profile at version 1. 400 with one detail per problem (`options[<line>]`, `name`,
 * `description`), 409 `already_exists` for a name in use.
 */
export async function createHostAgentProfile(draft: ProfileDraft): Promise<HostAgentProfile> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/host-agents/profiles', 'post'>>(
    api().client.POST('/api/v1/admin/host-agents/profiles', {
      body: { name: draft.name, description: draft.description, options: draft.options },
    }),
  );
  return result.data;
}

/**
 * Changes a profile made on `version`: 409 `version_conflict` when someone changed it meanwhile.
 * The version moves only when the options change.
 */
export async function updateHostAgentProfile(
  profileId: string,
  version: number,
  draft: ProfileDraft,
): Promise<HostAgentProfile> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/host-agents/profiles/{profileId}', 'put'>>(
    api().client.PUT('/api/v1/admin/host-agents/profiles/{profileId}', {
      params: { path: { profileId } },
      body: {
        name: draft.name,
        description: draft.description,
        options: draft.options,
        version,
      },
    }),
  );
  return result.data;
}

/** Deletes a profile: 409 `invalid_state` for the built-in Default and for a profile in use. */
export async function deleteHostAgentProfile(profileId: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/admin/host-agents/profiles/{profileId}', {
      params: { path: { profileId } },
    }),
  );
}

/** Checks option lines and renders what a host would run; stores nothing. */
export async function previewHostAgentProfile(
  options: string,
  signal?: AbortSignal,
): Promise<ProfilePreview> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/host-agents/profiles/preview', 'post'>>(
    api().client.POST('/api/v1/admin/host-agents/profiles/preview', {
      body: { options },
      ...signalOf(signal),
    }),
  );
  return result.data;
}

/**
 * Assigns `profileId` to the hosts (1 to 1,000 host entities), or removes their assignment with
 * null (they then use their token's default profile, else the built-in Default).
 */
export async function assignHostAgentProfile(
  entityIds: readonly string[],
  profileId: string | null,
): Promise<ProfileAssignResult> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/host-agents/profile-assignments', 'put'>>(
    api().client.PUT('/api/v1/admin/host-agents/profile-assignments', {
      body: {
        entity_ids: [...entityIds],
        ...(profileId === null ? {} : { profile_id: profileId }),
      },
    }),
  );
  return result.data;
}

/** Sets the default profile of a host token; null is the built-in Default. */
export async function setHostTokenDefaultProfile(
  tokenId: string,
  profileId: string | null,
): Promise<TokenDefaultResult> {
  const result = await unwrap<
    EnvelopeOf<'/api/v1/admin/host-agents/tokens/{tokenId}/default-profile', 'put'>
  >(
    api().client.PUT('/api/v1/admin/host-agents/tokens/{tokenId}/default-profile', {
      params: { path: { tokenId } },
      body: profileId === null ? {} : { profile_id: profileId },
    }),
  );
  return result.data;
}

export function useHostAgentProfiles(
  enabled = true,
): UseQueryResult<Enveloped<HostAgentProfile[]>> {
  return useQuery({
    queryKey: hostAgentProfileKeys.list(),
    queryFn: ({ signal }) => listHostAgentProfiles(signal),
    enabled,
  });
}

/** The preview of an option text (the previous answer stays while the next one loads). */
export function useHostAgentProfilePreview(
  options: string,
  enabled = true,
): UseQueryResult<ProfilePreview> {
  return useQuery({
    queryKey: hostAgentProfileKeys.preview(options),
    queryFn: ({ signal }) => previewHostAgentProfile(options, signal),
    enabled,
    retry: false,
    placeholderData: keepPreviousData,
    staleTime: 60_000,
  });
}
