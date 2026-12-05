// SPDX-License-Identifier: Apache-2.0
//
// Server calls of the user-defined dashboards (docs/14 §4.18, docs/15 §9.14, ADR-0010 C-266)
// through the generated client: list, read, create, replace (with the revision it was read at),
// duplicate and delete. The cache keys of these queries live in this file only (prefix
// 'custom-dashboards'). Errors come back as ApiError (docs/14 §2.6): 409 invalid_state with the
// detail `revision: conflict` means another editor saved first. The definition travels as the
// JSON object the screen built (features/custom-dashboards/definition.ts serializeDefinition).
import { api, expectNoContent, unwrap, type Enveloped, type EnvelopeOf } from './client';
import { isApiError } from './errors';
import type { components } from './generated/schema';

export type CustomDashboard = components['schemas']['CustomDashboard'];
export type CustomDashboardSummary = components['schemas']['CustomDashboardSummary'];
export type Visibility = CustomDashboard['visibility'];

type ListEnvelope = EnvelopeOf<'/api/v1/dashboards', 'get'>;
type CreateEnvelope = EnvelopeOf<'/api/v1/dashboards', 'post'>;
type GetEnvelope = EnvelopeOf<'/api/v1/dashboards/{dashboardId}', 'get'>;
type UpdateEnvelope = EnvelopeOf<'/api/v1/dashboards/{dashboardId}', 'put'>;
type DuplicateEnvelope = EnvelopeOf<'/api/v1/dashboards/{dashboardId}/duplicate', 'post'>;

/** Cache keys (all start with 'custom-dashboards'). */
export const customDashboardKeys = {
  all: () => ['custom-dashboards'] as const,
  list: () => ['custom-dashboards', 'list'] as const,
  detail: (id: string) => ['custom-dashboards', 'detail', id] as const,
};

function withSignal(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

/** The caller's dashboards and the shared ones, newest change first (at most 500). */
export async function listCustomDashboards(
  signal?: AbortSignal,
): Promise<Enveloped<CustomDashboardSummary[]>> {
  return unwrap<ListEnvelope>(api().client.GET('/api/v1/dashboards', withSignal(signal)));
}

/** One dashboard (404 not_found also for another user's private dashboard). */
export async function getCustomDashboard(
  id: string,
  signal?: AbortSignal,
): Promise<CustomDashboard> {
  const result = await unwrap<GetEnvelope>(
    api().client.GET('/api/v1/dashboards/{dashboardId}', {
      params: { path: { dashboardId: id } },
      ...withSignal(signal),
    }),
  );
  return result.data;
}

/** What a create or replace sends. */
export interface DashboardInput {
  readonly title: string;
  readonly description: string | null;
  readonly visibility: Visibility;
  /** The definition as a JSON object (version, variables, widgets). */
  readonly definition: Record<string, unknown>;
  /** The teams of a `team` dashboard (1 to 10, ADR-0010 C-284 (3)); ignored otherwise. */
  readonly teamIds?: readonly string[];
}

/** The `team_ids` of a request: the teams of a team dashboard, none otherwise. */
function teamIdsOf(input: DashboardInput): string[] {
  return input.visibility === 'team' ? [...(input.teamIds ?? [])] : [];
}

/** Creates a dashboard owned by the caller (201). */
export async function createCustomDashboard(input: DashboardInput): Promise<CustomDashboard> {
  const body: components['schemas']['CustomDashboardCreateRequest'] = {
    title: input.title,
    visibility: input.visibility,
    definition: input.definition,
    team_ids: teamIdsOf(input),
  };
  if (input.description !== null && input.description.trim() !== '') {
    body.description = input.description;
  }
  const result = await unwrap<CreateEnvelope>(api().client.POST('/api/v1/dashboards', { body }));
  return result.data;
}

/** Replaces a dashboard read at `revision` (owner or administrator). */
export async function updateCustomDashboard(
  id: string,
  revision: number,
  input: DashboardInput,
): Promise<CustomDashboard> {
  const body: components['schemas']['CustomDashboardUpdateRequest'] = {
    title: input.title,
    visibility: input.visibility,
    definition: input.definition,
    revision,
    team_ids: teamIdsOf(input),
  };
  if (input.description !== null && input.description.trim() !== '') {
    body.description = input.description;
  }
  const result = await unwrap<UpdateEnvelope>(
    api().client.PUT('/api/v1/dashboards/{dashboardId}', {
      params: { path: { dashboardId: id } },
      body,
    }),
  );
  return result.data;
}

/** Copies a readable dashboard into a new private dashboard of the caller. */
export async function duplicateCustomDashboard(
  id: string,
  title: string | null,
): Promise<CustomDashboard> {
  const result = await unwrap<DuplicateEnvelope>(
    api().client.POST('/api/v1/dashboards/{dashboardId}/duplicate', {
      params: { path: { dashboardId: id } },
      body: title === null ? {} : { title },
    }),
  );
  return result.data;
}

/** Deletes a dashboard (owner or administrator). */
export async function deleteCustomDashboard(id: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/dashboards/{dashboardId}', {
      params: { path: { dashboardId: id } },
    }),
  );
}

/** True for the 409 of a replace whose revision another editor moved on. */
export function isRevisionConflict(error: unknown): boolean {
  return (
    isApiError(error) &&
    error.status === 409 &&
    error.code === 'invalid_state' &&
    error.hasDetail('conflict', 'revision')
  );
}

/** True for the 409 of a create or duplicate when the caller owns 100 dashboards. */
export function isOwnerLimit(error: unknown): boolean {
  return (
    isApiError(error) &&
    error.status === 409 &&
    error.code === 'invalid_state' &&
    error.hasDetail('too_many', 'dashboards')
  );
}
