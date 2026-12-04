// SPDX-License-Identifier: Apache-2.0
//
// The busiest minute of the last hour on the active transactions screen (docs/15 §9.6, ADR-0010
// C-271 round 2): a quiet application usually shows an empty list, so the screen also says how
// many requests ran at once recently. No new server API: the dashboard answer of the last hour
// (`GET /apps/{appId}/dashboard`, kind ALL) carries `series.active`, the per-minute average of the
// active-transaction gauge summed over the instances (docs/14 §4.4, ADR-0010 C-178 (1)). Its
// highest value is a one-minute average, not an instantaneous peak, and the screen says so. Asked
// once a minute while the screen is open; a failure or a server without the gauge shows "not
// recorded" instead of a number.
import { useQuery } from '@tanstack/react-query';

import { getDashboard } from '../../api/dashboard';

/** The window the screen looks back (one hour of one-minute buckets). */
export const PEAK_WINDOW_MS = 60 * 60_000;
const MINUTE = 60_000;

export interface ActivePeak {
  /** Highest per-minute average of running requests in the window; null = none recorded. */
  readonly value: number | null;
  /** Start of that minute (epoch ms); null with no value. */
  readonly at: number | null;
}

/** The highest value of a series and the time of its bucket (the first one on a tie). */
export function peakOf(
  ts: readonly string[],
  values: readonly (number | null)[] | null | undefined,
): ActivePeak {
  let value: number | null = null;
  let at: number | null = null;
  const list = values ?? [];
  for (let index = 0; index < list.length; index += 1) {
    const point = list[index];
    if (typeof point !== 'number' || !Number.isFinite(point)) {
      continue;
    }
    if (value === null || point > value) {
      value = point;
      const time = Date.parse(ts[index] ?? '');
      at = Number.isNaN(time) ? null : time;
    }
  }
  return { value, at };
}

/** The busiest minute of the last hour, or null while loading or when it is not available. */
export function useActivePeak(appId: number | null): {
  readonly peak: ActivePeak | null;
  readonly pending: boolean;
} {
  const query = useQuery({
    queryKey: ['active', 'peak', { appId }] as const,
    queryFn: async ({ signal }) => {
      if (appId === null) {
        throw new Error('no application');
      }
      const to = Math.floor(Date.now() / MINUTE) * MINUTE;
      const answer = await getDashboard(
        {
          appId,
          from: to - PEAK_WINDOW_MS,
          to,
          kind: 'ALL',
          instances: [],
          excluded: [],
          baseline: null,
        },
        signal,
      );
      return peakOf(answer.data.series.ts, answer.data.series.active);
    },
    enabled: appId !== null,
    refetchInterval: MINUTE,
    refetchIntervalInBackground: false,
    refetchOnWindowFocus: false,
    staleTime: MINUTE,
    retry: false,
  });
  return {
    peak: query.isError ? { value: null, at: null } : (query.data ?? null),
    pending: query.isPending && appId !== null,
  };
}
