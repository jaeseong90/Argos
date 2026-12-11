// SPDX-License-Identifier: Apache-2.0
//
// Data of the live console (docs/15 §9.24, §10, docs/14 §5.3, ADR-0011 C-329 (4)): `GET /live/pulse`
// fills the last 10 minutes of the chosen applications, then the `pulse` topic adds one window a
// second (params `{apps: [...]}`); the two meet in one ring (pulseModel.addWindows), so a second the
// REST answer and a push both carry is kept once. A reconnect resubscribes (WsManager) and refetches
// the REST fill (onResync), which closes the gap the socket left. A refused subscription (an
// application the viewer may not see: `forbidden`) is reported, never retried in a loop. When no
// window arrived for 30 s (socket down, proxy without WebSocket) the last minute is fetched over
// REST every 10 s until pushes come back (docs/15 §10 polling fallback).
import { useCallback, useEffect, useMemo, useState } from 'react';

import {
  getLivePulse,
  parsePulseWindow,
  useLivePulseQuery,
  type PulseWindow,
} from '../../api/live';
import type { PushFrame } from '../../realtime/frames';
import { useTopic } from '../../realtime/hooks';

import {
  addWindows,
  EMPTY_RING,
  pulseStaleSeconds,
  secondsSinceWindow,
  type PulseRing,
} from './pulseModel';

/** Seconds without a window before the REST fallback starts, and its period. */
export const PULSE_POLL_AFTER_S = 30;
export const PULSE_POLL_MS = 10_000;
/** Seconds the fallback asks for (the last minute closes any gap it left). */
export const PULSE_POLL_SECONDS = 60;

/** Current time, re-read every second (the lines move with it). */
function useSecondClock(): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const timer = setInterval(() => {
      setNow(Date.now());
    }, 1_000);
    return () => {
      clearInterval(timer);
    };
  }, []);
  return now;
}

/** Windows that arrived after the REST fill (pushes and fallback answers) for one selection. */
interface Arrived {
  readonly key: string;
  readonly ring: PulseRing;
}

/**
 * The ring of the REST fill joined with the windows that arrived since: the arrivals' time wins
 * when they carry a newer second than the fill.
 */
export function joinRings(rest: PulseRing, arrived: PulseRing): PulseRing {
  if (arrived.windows.length === 0 || arrived.receivedAt === null) {
    return rest;
  }
  if (rest.windows.length === 0) {
    return arrived;
  }
  return addWindows(rest, arrived.windows, arrived.receivedAt);
}

export interface PulseApi {
  readonly ring: PulseRing;
  readonly now: number;
  /** Seconds without a new window when the stale badge shows (> 10 s), else null. */
  readonly staleSeconds: number | null;
  /** The REST fill: loading (no window yet), failed, or done. */
  readonly status: 'idle' | 'loading' | 'error' | 'ready';
  readonly error: unknown;
  /** The subscription was refused (`forbidden`, `limit_exceeded`, ...), else null. */
  readonly topicError: string | null;
  /** `meta.since` of the REST fill: the server ring starts there (after a server restart). */
  readonly since: string | null;
  readonly refetch: () => void;
}

export function usePulse(appIds: readonly number[]): PulseApi {
  const key = appIds.join(',');
  const now = useSecondClock();
  const query = useLivePulseQuery(appIds, appIds.length > 0);
  const [arrivedState, setArrived] = useState<Arrived>(() => ({ key, ring: EMPTY_RING }));
  const [topicError, setTopicError] = useState<{ key: string; code: string } | null>(null);
  const arrived = arrivedState.key === key ? arrivedState.ring : EMPTY_RING;

  const restData = query.data;
  const restAt = query.dataUpdatedAt;
  const restRing = useMemo(
    () => (restData === undefined ? EMPTY_RING : addWindows(EMPTY_RING, restData.data, restAt)),
    [restData, restAt],
  );
  const ring = useMemo(() => joinRings(restRing, arrived), [restRing, arrived]);

  const add = useCallback(
    (windows: readonly PulseWindow[]) => {
      const at = Date.now();
      setArrived((prev) => {
        const base = prev.key === key ? prev.ring : EMPTY_RING;
        return { key, ring: addWindows(base, windows, at) };
      });
    },
    [key],
  );

  const refetch = query.refetch;
  const onData = useCallback(
    (frame: PushFrame) => {
      const window = parsePulseWindow(frame.data);
      if (window !== null) {
        add([window]);
      }
    },
    [add],
  );
  useTopic('pulse', appIds.length === 0 ? null : { apps: [...appIds] }, {
    onData,
    onResync: () => {
      void refetch();
    },
    onError: (error) => {
      setTopicError({ key, code: error.code });
    },
  });

  // Polling fallback: the topic is silent for 30 s → the last minute over REST every 10 s.
  const silent = secondsSinceWindow(ring, now);
  const polling = appIds.length > 0 && silent !== null && silent >= PULSE_POLL_AFTER_S;
  useEffect(() => {
    if (!polling) {
      return undefined;
    }
    const ids = key.split(',').map(Number);
    const controller = new AbortController();
    const poll = (): void => {
      getLivePulse(ids, PULSE_POLL_SECONDS, controller.signal)
        .then((answer) => {
          add(answer.data);
        })
        .catch(() => {
          // The next period tries again; the stale badge stays meanwhile.
        });
    };
    poll();
    const timer = setInterval(poll, PULSE_POLL_MS);
    return () => {
      controller.abort();
      clearInterval(timer);
    };
  }, [polling, key, add]);

  let status: PulseApi['status'];
  if (appIds.length === 0) {
    status = 'idle';
  } else if (query.isError && ring.windows.length === 0) {
    status = 'error';
  } else if (ring.windows.length === 0 && query.isPending) {
    status = 'loading';
  } else {
    status = 'ready';
  }
  const meta: unknown = restData?.meta;
  const sinceValue: unknown =
    typeof meta === 'object' && meta !== null ? Reflect.get(meta, 'since') : undefined;
  return {
    ring,
    now,
    staleSeconds: pulseStaleSeconds(ring, now),
    status,
    error: query.error,
    topicError: topicError !== null && topicError.key === key ? topicError.code : null,
    since: typeof sinceValue === 'string' ? sinceValue : null,
    refetch: () => {
      void refetch();
    },
  };
}
