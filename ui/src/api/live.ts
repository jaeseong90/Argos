// SPDX-License-Identifier: Apache-2.0
//
// The live console's one-second pulse (docs/14 §4, §5.3 `pulse`, ADR-0011 C-329 (4)): per selected
// application and per second the transaction count, TPS, average response time, errors and the
// running count, and per instance the same values with the running transactions' elapsed times
// (descending, at most 200, `active_truncated` when the agent had more) and the instance state.
//
//   REST `GET /live/pulse?app=<id>&app=<id>…&seconds=<1..600>` fills the console from the server's
//   in-memory ring (600 s per application; after a server restart only from then on, `meta.since`).
//   WS topic `pulse` (params `{apps: [id…]}`, ≤ 12) then pushes one window every second.
//
// Both carry the same window object (`LivePulse` of docs/api/openapi.yaml); it is validated here
// with zod (unknown fields ignored, a window with a wrong type dropped as a whole, never partly
// applied, docs/15 §10). `active` is null when the instance sent no running values in the last
// 15 seconds (no snapshot and no 1-second summary): the console shows that as unknown, not 0. Instance and
// application names are not part of the pulse: the screen takes them from the overview and the
// instance lists (untrusted text, SEC-137).
import { useQuery, type UseQueryResult } from '@tanstack/react-query';

import { z } from '../app/zod';

import { api, unwrap, type Enveloped } from './client';
import type { components } from './generated/schema';

/** Applications of one pulse request or subscription (docs/14 §5.3). */
export const PULSE_MAX_APPS = 12;
/** Seconds kept by the server ring and the console (10 minutes). */
export const PULSE_RING_SECONDS = 600;
/** Elapsed times of one instance in a window (the server keeps the 200 longest). */
export const PULSE_MAX_ELAPSED = 200;
/** Instances accepted per application in one window. */
export const PULSE_MAX_INSTANCES = 1_000;

const Count = z.number().int().nonnegative();
const Ms = z.number().nonnegative();
const Instant = z.string().max(40);

const PulseInstanceSchema = z.object({
  instance_id: z.number().int().positive(),
  count: Count.optional().default(0),
  avg_ms: Ms.nullish().transform((value) => value ?? null),
  error_count: Count.optional().default(0),
  active: Count.nullish().transform((value) => value ?? null),
  active_elapsed_ms: z.array(Ms).max(PULSE_MAX_ELAPSED).optional().default([]),
  active_truncated: z.boolean().optional().default(false),
  active_at: Instant.nullish().transform((value) => value ?? null),
  state: z.string().max(16).optional().default('UNKNOWN'),
});

const PulseAppSchema = z.object({
  app_id: z.number().int().positive(),
  count: Count.optional().default(0),
  tps: z
    .number()
    .nonnegative()
    .nullish()
    .transform((value) => value ?? null),
  avg_ms: Ms.nullish().transform((value) => value ?? null),
  error_count: Count.optional().default(0),
  active: Count.nullish().transform((value) => value ?? null),
  instances: z.array(PulseInstanceSchema).max(PULSE_MAX_INSTANCES).optional().default([]),
});

/** One window as the server sends it (push `data` and each REST array element). */
export const PulseWindowSchema = z.object({
  window_end: Instant,
  apps: z.array(PulseAppSchema).max(PULSE_MAX_APPS * 4),
});

export type PulseInstance = z.infer<typeof PulseInstanceSchema>;
export type PulseApp = z.infer<typeof PulseAppSchema>;

/** A validated one-second window. */
export interface PulseWindow {
  /** End of the window, epoch ms. */
  readonly end: number;
  /** End of the window in whole seconds (epoch s): the ring's key. */
  readonly second: number;
  readonly apps: readonly PulseApp[];
}

/** A window of a push or a REST element, or null when it is not a valid window (it is ignored). */
export function parsePulseWindow(data: unknown): PulseWindow | null {
  const parsed = PulseWindowSchema.safeParse(data);
  if (!parsed.success) {
    return null;
  }
  const end = Date.parse(parsed.data.window_end);
  if (!Number.isFinite(end)) {
    return null;
  }
  return { end, second: Math.floor(end / 1000), apps: parsed.data.apps };
}

/** The windows of a REST answer (invalid elements dropped one by one). */
export function parsePulseWindows(data: unknown): PulseWindow[] {
  if (!Array.isArray(data)) {
    return [];
  }
  const out: PulseWindow[] = [];
  for (const element of data.slice(-PULSE_RING_SECONDS * 2)) {
    const window = parsePulseWindow(element);
    if (window !== null) {
      out.push(window);
    }
  }
  return out;
}

/** A window as the generated client types it (validated again by {@link parsePulseWindow}). */
export type LivePulseBody = components['schemas']['LivePulse'];

/** Fetches the last `seconds` windows of the applications (at most 12, deduplicated). */
export async function getLivePulse(
  appIds: readonly number[],
  seconds: number = PULSE_RING_SECONDS,
  signal?: AbortSignal,
): Promise<Enveloped<PulseWindow[]>> {
  const app = [...new Set(appIds)].slice(0, PULSE_MAX_APPS);
  const result = await unwrap(
    api().client.GET('/api/v1/live/pulse', {
      params: {
        query: { app, seconds: Math.max(1, Math.min(PULSE_RING_SECONDS, Math.round(seconds))) },
      },
      signal,
    }),
  );
  return { data: parsePulseWindows(result.data), meta: result.meta };
}

/** Query key of the console's REST fill (the selection in order, the seconds asked). */
export function livePulseKey(appIds: readonly number[]) {
  return ['live', 'pulse', [...appIds]] as const;
}

/**
 * The REST fill of the selected applications: asked once per selection (a reconnect refetches
 * through `refetch`); pushes take over from there.
 */
export function useLivePulseQuery(
  appIds: readonly number[],
  enabled: boolean,
): UseQueryResult<Enveloped<PulseWindow[]>> {
  return useQuery({
    queryKey: livePulseKey(appIds),
    queryFn: ({ signal }) => getLivePulse(appIds, PULSE_RING_SECONDS, signal),
    enabled: enabled && appIds.length > 0,
    staleTime: Number.POSITIVE_INFINITY,
    retry: false,
  });
}
