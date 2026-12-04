// SPDX-License-Identifier: Apache-2.0
//
// JVM post-mortem data of an instance (docs/14 §4.10, F-A38, ADR-0010 C-282 (1), (2)): the GC
// events of a range (`GET /instances/{id}/gc-events`, viewer) and the JVM crash reports
// (`GET /instances/{id}/crashes`, viewer; `GET /instances/{id}/crashes/{crashId}` with the body,
// operator). The cache keys of these queries live in this file only.
import { keepPreviousData, useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, unwrap, type Enveloped, type EnvelopeOf } from './client';
import type { components } from './generated/schema';
import type { InstanceRange } from './instances';

export type GcEvents = components['schemas']['GcEvents'];
export type GcEvent = components['schemas']['GcEvent'];
export type GcEventSummary = components['schemas']['GcEventSummary'];
export type CrashReport = components['schemas']['CrashReport'];
export type CrashReportDetail = components['schemas']['CrashReportDetail'];

type GcEventsEnvelope = EnvelopeOf<'/api/v1/instances/{instanceId}/gc-events', 'get'>;
type CrashesEnvelope = EnvelopeOf<'/api/v1/instances/{instanceId}/crashes', 'get'>;
type CrashEnvelope = EnvelopeOf<'/api/v1/instances/{instanceId}/crashes/{crashId}', 'get'>;

/** The longest GC event range the server answers (7 days). */
export const GC_EVENTS_MAX_RANGE_MS = 7 * 24 * 60 * 60 * 1000;
/** Events one call asks for (the server's default; at most 2,000). */
export const GC_EVENTS_LIMIT = 500;
/** A pause this long or longer is highlighted (ADR-0010 C-282 (1)). */
export const LONG_PAUSE_MS = 1_000;

function iso(ms: number): string {
  return new Date(ms).toISOString();
}

function withSignal(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

/** The range the GC event call asks: the screen's range, its last 7 days at most. */
export function gcEventsRange(range: InstanceRange): InstanceRange {
  return { from: Math.max(range.from, range.to - GC_EVENTS_MAX_RANGE_MS), to: range.to };
}

/** Cache keys (all start with 'postmortem'). */
export const postmortemKeys = {
  gcEvents: (instanceId: number | null, range: InstanceRange, minMs: number) =>
    ['postmortem', 'gc-events', instanceId, iso(range.from), iso(range.to), minMs] as const,
  crashes: (instanceId: number | null) => ['postmortem', 'crashes', instanceId] as const,
  crash: (instanceId: number | null, crashId: number | null) =>
    ['postmortem', 'crash', instanceId, crashId] as const,
};

/** `GET /instances/{id}/gc-events` of a range (newest first; meta.truncated when cut). */
export async function listGcEvents(
  instanceId: number,
  range: InstanceRange,
  minMs: number,
  signal?: AbortSignal,
): Promise<Enveloped<GcEvents>> {
  const r = gcEventsRange(range);
  return unwrap<GcEventsEnvelope>(
    api().client.GET('/api/v1/instances/{instanceId}/gc-events', {
      params: {
        path: { instanceId },
        query: { from: iso(r.from), to: iso(r.to), min_ms: minMs, limit: GC_EVENTS_LIMIT },
      },
      ...withSignal(signal),
    }),
  );
}

/** `GET /instances/{id}/crashes`: the crash reports, newest crash first (at most 100). */
export async function listCrashes(
  instanceId: number,
  signal?: AbortSignal,
): Promise<Enveloped<CrashReport[]>> {
  return unwrap<CrashesEnvelope>(
    api().client.GET('/api/v1/instances/{instanceId}/crashes', {
      params: { path: { instanceId } },
      ...withSignal(signal),
    }),
  );
}

/** `GET /instances/{id}/crashes/{crashId}` (operator): one report with its body. */
export async function getCrash(
  instanceId: number,
  crashId: number,
  signal?: AbortSignal,
): Promise<Enveloped<CrashReportDetail>> {
  return unwrap<CrashEnvelope>(
    api().client.GET('/api/v1/instances/{instanceId}/crashes/{crashId}', {
      params: { path: { instanceId, crashId } },
      ...withSignal(signal),
    }),
  );
}

/** The GC events of an instance over a range (the previous answer stays while a new one loads). */
export function useGcEvents(
  instanceId: number | null,
  range: InstanceRange,
  minMs: number,
): UseQueryResult<Enveloped<GcEvents>> {
  return useQuery({
    queryKey: postmortemKeys.gcEvents(instanceId, range, minMs),
    queryFn: ({ signal }) => listGcEvents(instanceId ?? 0, range, minMs, signal),
    enabled: instanceId !== null,
    placeholderData: (previous, previousQuery) =>
      previousQuery?.queryKey[2] === instanceId ? keepPreviousData(previous) : undefined,
  });
}

/** The crash reports of an instance. */
export function useCrashes(instanceId: number | null): UseQueryResult<Enveloped<CrashReport[]>> {
  return useQuery({
    queryKey: postmortemKeys.crashes(instanceId),
    queryFn: ({ signal }) => listCrashes(instanceId ?? 0, signal),
    enabled: instanceId !== null,
    staleTime: 60_000,
  });
}

/** One crash report with its body; `enabled` false for roles that may not read it. */
export function useCrash(
  instanceId: number | null,
  crashId: number | null,
  enabled: boolean,
): UseQueryResult<Enveloped<CrashReportDetail>> {
  return useQuery({
    queryKey: postmortemKeys.crash(instanceId, crashId),
    queryFn: ({ signal }) => getCrash(instanceId ?? 0, crashId ?? 0, signal),
    enabled: enabled && instanceId !== null && crashId !== null,
  });
}

/** True for a pause that the screen highlights (stop-the-world, 1 s or longer). */
export function isLongPause(event: Pick<GcEvent, 'pause' | 'duration_ms'>): boolean {
  return event.pause && event.duration_ms >= LONG_PAUSE_MS;
}
