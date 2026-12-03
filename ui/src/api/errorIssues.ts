// SPDX-License-Identifier: Apache-2.0
//
// Error issue status (docs/15 §9.7, docs/14 §4.8, ADR-0010 C-266) through the generated client:
// `PUT /apps/{appId}/errors/groups/{groupId}/status` (operator or administrator; viewers read the
// status in the error list and detail only). The status a group shows on read (`status`,
// `regressed`, `issue`) and its history come with the error group list and detail (api/stats.ts).
// A note and a version are user content: the screens render them as text only (SEC-60).
import { api, unwrap, type EnvelopeOf } from './client';
import type { components } from './generated/schema';

export type ErrorIssue = components['schemas']['ErrorIssue'];
export type ErrorIssueChange = components['schemas']['ErrorIssueChange'];
export type ErrorIssueStatus = components['schemas']['ErrorIssueStatus'];

/** A status a user sets. */
export type IssueStatus = ErrorIssueStatus['status'];

/** The list filter values (`status`, docs/14 §4.8): open includes regressed groups. */
export const ISSUE_FILTERS = ['open', 'regressed', 'resolved', 'ignored', 'all'] as const;
export type IssueFilter = (typeof ISSUE_FILTERS)[number];

/** Longest note (docs/14 §4.8). */
export const ISSUE_NOTE_MAX = 500;

/** Longest resolved version (docs/14 §4.8). */
export const ISSUE_VERSION_MAX = 128;

export interface IssueStatusRequest {
  readonly appId: number;
  /** The group key, a decimal string (C-175). */
  readonly groupId: string;
  readonly status: IssueStatus;
  /** With `resolved` only; blank is none. */
  readonly resolvedInVersion?: string | undefined;
  /** Blank is none. */
  readonly note?: string | undefined;
}

type StatusEnvelope = EnvelopeOf<'/api/v1/apps/{appId}/errors/groups/{groupId}/status', 'put'>;

/** The request body: blank texts left out, a version only with `resolved`. */
export function issueStatusBody(request: IssueStatusRequest): {
  status: IssueStatus;
  resolved_in_version?: string;
  note?: string;
} {
  const body: { status: IssueStatus; resolved_in_version?: string; note?: string } = {
    status: request.status,
  };
  const version = request.resolvedInVersion?.trim() ?? '';
  if (request.status === 'resolved' && version !== '') {
    body.resolved_in_version = version;
  }
  const note = request.note?.trim() ?? '';
  if (note !== '') {
    body.note = note;
  }
  return body;
}

/** `PUT /apps/{appId}/errors/groups/{groupId}/status`. */
export async function setIssueStatus(request: IssueStatusRequest): Promise<ErrorIssueStatus> {
  const result = await unwrap<StatusEnvelope>(
    api().client.PUT('/api/v1/apps/{appId}/errors/groups/{groupId}/status', {
      params: { path: { appId: request.appId, groupId: request.groupId } },
      body: issueStatusBody(request),
    }),
  );
  return result.data;
}
