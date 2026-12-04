// SPDX-License-Identifier: Apache-2.0
//
// Dynamic method profiling sessions of an instance (F-A18, ADR-0010 C-279 (6), docs/14 §4.10)
// through the generated client: start a session (administrators), stop it early, list an
// instance's sessions, read one session and its per-method summary. A running session is polled
// every few seconds (remaining time, the agent's answer); the summary of a running session grows,
// so it is refreshed with it.
//
// Method items are `<class glob>#<method glob>` (docs/agent-config.md "Profiling sessions"); the
// checks below mirror the server's (400 otherwise) so the form says what is wrong before sending.
import {
  useMutation,
  useQuery,
  useQueryClient,
  type UseMutationResult,
  type UseQueryResult,
} from '@tanstack/react-query';

import { api, unwrap, type EnvelopeOf } from './client';
import { isApiError } from './errors';
import type { components } from './generated/schema';

export type ProfilingSession = components['schemas']['ProfilingSession'];
export type ProfilingSummary = components['schemas']['ProfilingSummary'];
export type ProfilingMethodSummary = components['schemas']['ProfilingMethodSummary'];

/** Methods of one session at most (server ProfilingService.MAX_METHODS). */
export const PROFILING_MAX_METHODS = 50;
/** TTL bounds and default in minutes. */
export const PROFILING_MIN_MINUTES = 1;
export const PROFILING_MAX_MINUTES = 30;
export const PROFILING_DEFAULT_MINUTES = 10;
/** Poll interval of a live session and its summary. */
export const PROFILING_POLL_MS = 5_000;

/** Class name prefixes no item may name (SEC-25, the agent's and the server's list). */
export const PROFILING_FORBIDDEN_PREFIXES = [
  'java.',
  'javax.',
  'jakarta.',
  'jdk.',
  'sun.',
  'com.sun.',
  'io.argos.',
  'net.bytebuddy.',
] as const;

const ITEM = /^[A-Za-z0-9_$.*?]{1,512}#[A-Za-z0-9_$*?<>]{1,256}$/;

/** Why a method item is refused, or null when it is valid. */
export type MethodItemProblem = 'format' | 'forbidden' | null;

/** The check of one `<class glob>#<method glob>` item (no suffix). */
export function methodItemProblem(item: string): MethodItemProblem {
  if (!ITEM.test(item)) {
    return 'format';
  }
  const classGlob = item.slice(0, item.indexOf('#'));
  return PROFILING_FORBIDDEN_PREFIXES.some((prefix) => classGlob.startsWith(prefix))
    ? 'forbidden'
    : null;
}

/** The items of a textarea: one per line (or comma separated), trimmed, empty lines dropped. */
export function parseMethodItems(text: string): string[] {
  const out: string[] = [];
  for (const raw of text.split(/[\n,]/)) {
    const item = raw.trim();
    if (item !== '' && !out.includes(item)) {
      out.push(item);
    }
  }
  return out;
}

/** States after which a session never changes. */
const FINAL: ReadonlySet<string> = new Set(['stopped', 'expired', 'failed']);

export function isLiveSession(session: Pick<ProfilingSession, 'status'>): boolean {
  return !FINAL.has(session.status);
}

export const profilingKeys = {
  all: () => ['profiling'] as const,
  instance: (instanceId: number) => ['profiling', 'instance', instanceId] as const,
  session: (sessionId: string) => ['profiling', 'session', sessionId] as const,
  summary: (sessionId: string) => ['profiling', 'summary', sessionId] as const,
} as const;

/** `POST /instances/{instanceId}/profiling-sessions` (202, administrators). */
export async function startProfiling(
  instanceId: number,
  methods: readonly string[],
  ttlMinutes: number,
): Promise<ProfilingSession> {
  const result = await unwrap<components['schemas']['EnvelopeProfilingSession']>(
    api().client.POST('/api/v1/instances/{instanceId}/profiling-sessions', {
      params: { path: { instanceId } },
      body: { methods: [...methods], ttl_minutes: ttlMinutes },
    }),
  );
  return result.data;
}

/** `POST /profiling-sessions/{sessionId}/stop` (administrators). */
export async function stopProfiling(sessionId: string): Promise<ProfilingSession> {
  const result = await unwrap<EnvelopeOf<'/api/v1/profiling-sessions/{sessionId}/stop', 'post'>>(
    api().client.POST('/api/v1/profiling-sessions/{sessionId}/stop', {
      params: { path: { sessionId } },
    }),
  );
  return result.data;
}

/** `GET /instances/{instanceId}/profiling-sessions` (operators): the newest sessions. */
export async function listProfiling(
  instanceId: number,
  signal?: AbortSignal,
): Promise<readonly ProfilingSession[]> {
  const result = await unwrap<
    EnvelopeOf<'/api/v1/instances/{instanceId}/profiling-sessions', 'get'>
  >(
    api().client.GET('/api/v1/instances/{instanceId}/profiling-sessions', {
      params: { path: { instanceId }, query: { limit: 20 } },
      ...(signal === undefined ? {} : { signal }),
    }),
  );
  return result.data;
}

/** `GET /profiling-sessions/{sessionId}/summary` (operators). */
export async function getProfilingSummary(
  sessionId: string,
  signal?: AbortSignal,
): Promise<ProfilingSummary> {
  const result = await unwrap<EnvelopeOf<'/api/v1/profiling-sessions/{sessionId}/summary', 'get'>>(
    api().client.GET('/api/v1/profiling-sessions/{sessionId}/summary', {
      params: { path: { sessionId } },
      ...(signal === undefined ? {} : { signal }),
    }),
  );
  return result.data;
}

function retryOnce(failureCount: number, error: Error): boolean {
  return failureCount < 1 && isApiError(error) && (error.kind === 'network' || error.status >= 502);
}

/** The sessions of an instance, polled while one of them is live. */
export function useProfilingSessions(
  instanceId: number,
  enabled = true,
): UseQueryResult<readonly ProfilingSession[]> {
  return useQuery({
    queryKey: profilingKeys.instance(instanceId),
    queryFn: ({ signal }) => listProfiling(instanceId, signal),
    enabled,
    retry: retryOnce,
    refetchInterval: (query) =>
      (query.state.data ?? []).some(isLiveSession) ? PROFILING_POLL_MS : false,
  });
}

/** A session's summary; refreshed while the session runs. */
export function useProfilingSummary(
  session: Pick<ProfilingSession, 'session_id' | 'status'> | null,
): UseQueryResult<ProfilingSummary> {
  const sessionId = session?.session_id ?? null;
  const live = session !== null && isLiveSession(session);
  return useQuery({
    queryKey: profilingKeys.summary(sessionId ?? ''),
    queryFn: ({ signal }) => {
      if (sessionId === null) {
        throw new Error('no session');
      }
      return getProfilingSummary(sessionId, signal);
    },
    enabled: sessionId !== null,
    retry: retryOnce,
    refetchInterval: live ? PROFILING_POLL_MS : false,
  });
}

export interface StartProfilingInput {
  readonly methods: readonly string[];
  readonly ttlMinutes: number;
}

/** Starts a session; success or failure refreshes the instance's sessions. */
export function useStartProfiling(
  instanceId: number,
): UseMutationResult<ProfilingSession, unknown, StartProfilingInput> {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (input: StartProfilingInput) =>
      startProfiling(instanceId, input.methods, input.ttlMinutes),
    onSettled: () => client.invalidateQueries({ queryKey: profilingKeys.instance(instanceId) }),
  });
}

/** Stops a session early. */
export function useStopProfiling(
  instanceId: number,
): UseMutationResult<ProfilingSession, unknown, string> {
  const client = useQueryClient();
  return useMutation({
    mutationFn: (sessionId: string) => stopProfiling(sessionId),
    onSettled: () => client.invalidateQueries({ queryKey: profilingKeys.instance(instanceId) }),
  });
}
