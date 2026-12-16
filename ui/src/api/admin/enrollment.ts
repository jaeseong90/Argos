// SPDX-License-Identifier: Apache-2.0
//
// Enrollment codes of the one-command installation (docs/27 §3.3.14, ADR-0011 C-346, docs/14):
// create a code (kind host: each installed host gets its own host token with the code's teams and
// default profile; kind java: one agent token of the application is issued now and counts towards
// its 5 active tokens), list the codes (never the code itself), list the uses of one code (newest
// first, at most 200) and revoke a code (the tokens it issued stay valid). Administrators only.
// Generated types only (03 §3.3).
//
// The create answer carries the code and the two install commands once (SEC-147): callers keep it
// in component state only, never in the query or mutation cache, browser storage, logs or the URL.
// That is why createEnrollmentCode is a plain function and not a mutation or a query.
import { useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, unwrap, type Enveloped, type EnvelopeOf } from '../client';
import type { components } from '../generated/schema';

type Schemas = components['schemas'];

export type EnrollmentCode = Schemas['EnrollmentCodeView'];
export type EnrollmentUse = Schemas['EnrollmentUseView'];
export type EnrollmentCreated = Schemas['EnrollmentCodeCreated'];
export type EnrollmentCreateRequest = Schemas['EnrollmentCodeCreateRequest'];
export type EnrollmentKind = EnrollmentCode['kind'];
export type EnrollmentState = EnrollmentCode['state'];

/** The server's limits (EnrollmentService). */
export const ENROLL_NAME_MAX = 64;
export const ENROLL_MAX_USES_DEFAULT = 50;
export const ENROLL_MAX_USES_MAX = 1000;
export const ENROLL_EXPIRY_HOURS_DEFAULT = 24;
export const ENROLL_EXPIRY_HOURS_MAX = 168;
export const ENROLL_TEAMS_MAX = 20;
/** The uses one request lists (newest first). */
export const ENROLL_USES_LISTED = 200;
/** How often the open "command" view asks for new uses, ms. */
export const ENROLL_LIVE_POLL_MS = 3_000;

/** The user that runs the application (InstallCommands.USER), never root. */
const RUN_AS_USER = /^[a-z_][a-z0-9_.-]{0,31}$/;
/** An environment install.sh accepts (EnrollmentService.ENV). */
const ENV = /^[A-Za-z0-9._-]{1,32}$/;
/** An application name install.sh accepts (EnrollmentService.APP_NAME). */
const APP_NAME = /^[A-Za-z0-9._-]{1,64}$/;
/** The Argos address of a command (InstallCommands.API_URL), without a trailing slash. */
const API_URL =
  /^https?:\/\/(\[[0-9A-Fa-f:.]{2,45}\]|[A-Za-z0-9.-]{1,253})(:[0-9]{1,5})?(\/[A-Za-z0-9._~/-]*)?$/;

export const enrollmentKeys = {
  all: () => ['admin', 'enrollment-codes'] as const,
  list: (kind: EnrollmentKind | null) =>
    ['admin', 'enrollment-codes', 'list', kind ?? 'all'] as const,
  uses: (codeId: string) => ['admin', 'enrollment-codes', 'uses', codeId] as const,
};

function signalOf(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

/** Whether `user` can be the `--user` of a java code (a POSIX user name, not root). */
export function isRunAsUser(user: string): boolean {
  return RUN_AS_USER.test(user) && user !== 'root';
}

/** Whether `env` is an environment the java bootstrap accepts. */
export function isEnrollEnv(env: string): boolean {
  return ENV.test(env);
}

/** Whether an application name is one install.sh accepts (else the server refuses a java code). */
export function isInstallableAppName(name: string): boolean {
  return APP_NAME.test(name);
}

/**
 * Whether `url` is an Argos address the server puts into a command: https (http only when the
 * collector runs without TLS, which the server checks), a host, an optional port and path.
 */
export function isEnrollApiUrl(url: string): boolean {
  return API_URL.test(url.trim().replace(/\/+$/, ''));
}

/**
 * The address this browser reached the Argos server on (scheme, host, port): the default Argos
 * address of the commands, as the hosts reach the server through the same name. Empty when the
 * page has no origin (tests without a window).
 */
export function pageOrigin(): string {
  const origin = typeof window === 'undefined' ? '' : window.location.origin;
  return origin === 'null' ? '' : origin;
}

/** The codes of `kind` (null: both), newest first, at most 500; never the code itself. */
export async function listEnrollmentCodes(
  kind: EnrollmentKind | null,
  signal?: AbortSignal,
): Promise<Enveloped<EnrollmentCode[]>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/enrollment-codes', 'get'>>(
    api().client.GET('/api/v1/admin/enrollment-codes', {
      params: { query: kind === null ? {} : { kind } },
      ...signalOf(signal),
    }),
  );
}

/**
 * Creates a code. The answer holds the code and the commands once. 400 `invalid_request` with the
 * field in a detail, 409 `token_limit` (java: the application has 5 active agent tokens), 409
 * `secret_unavailable` (java: the token cannot be sealed), 409 `invalid_state` (100 active codes).
 */
export async function createEnrollmentCode(
  body: EnrollmentCreateRequest,
): Promise<EnrollmentCreated> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/enrollment-codes', 'post'>>(
    api().client.POST('/api/v1/admin/enrollment-codes', { body }),
  );
  return result.data;
}

/** Revokes a code: it cannot be used any more; the tokens it issued stay valid. */
export async function revokeEnrollmentCode(codeId: string): Promise<EnrollmentCode> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/enrollment-codes/{codeId}', 'delete'>>(
    api().client.DELETE('/api/v1/admin/enrollment-codes/{codeId}', {
      params: { path: { codeId } },
    }),
  );
  return result.data;
}

/** The latest uses of a code, newest first (at most 200). 404 for a code that is gone. */
export async function listEnrollmentUses(
  codeId: string,
  signal?: AbortSignal,
): Promise<Enveloped<EnrollmentUse[]>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/enrollment-codes/{codeId}/uses', 'get'>>(
    api().client.GET('/api/v1/admin/enrollment-codes/{codeId}/uses', {
      params: { path: { codeId } },
      ...signalOf(signal),
    }),
  );
}

export interface PollOptions {
  readonly enabled?: boolean;
  /** Ask again every this many ms (false: only on focus and invalidation). */
  readonly refetchMs?: number | false;
}

export function useEnrollmentCodes(
  kind: EnrollmentKind | null,
  { enabled = true, refetchMs = 30_000 }: PollOptions = {},
): UseQueryResult<Enveloped<EnrollmentCode[]>> {
  return useQuery({
    queryKey: enrollmentKeys.list(kind),
    queryFn: ({ signal }) => listEnrollmentCodes(kind, signal),
    enabled,
    refetchInterval: refetchMs,
    refetchIntervalInBackground: false,
  });
}

export function useEnrollmentUses(
  codeId: string | null,
  { enabled = true, refetchMs = false }: PollOptions = {},
): UseQueryResult<Enveloped<EnrollmentUse[]>> {
  return useQuery({
    queryKey: enrollmentKeys.uses(codeId ?? ''),
    queryFn: ({ signal }) => listEnrollmentUses(codeId ?? '', signal),
    enabled: enabled && codeId !== null,
    refetchInterval: refetchMs,
    refetchIntervalInBackground: false,
    retry: false,
  });
}
