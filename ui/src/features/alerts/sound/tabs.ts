// SPDX-License-Identifier: Apache-2.0
//
// One tab sounds (docs/15 §9.9a, ADR-0011 C-313, docs/15 §18 #11). Every open Argos tab gets the
// same `alert` pushes over its own WebSocket; without coordination each would beep and notify.
//
//   Web Locks   the tab that holds the lock `argos.ui.alertSound` leads: it alone sounds, notifies
//               and repeats. The others queue for the lock and take over when the leader closes.
//               A tab the user acts in (a click, a key) steals the lead, so the tab with a running
//               AudioContext (unlocked by that gesture) is the one that plays.
//   Broadcast   followers forward the pushes they receive on the BroadcastChannel
//               `argos-alert-sound`, so a leader whose socket lags still hears them; the leader
//               handles each event id once (30 s memory).
//   neither     every tab handles events, and a localStorage mark (`argos.ui.alertSeen`: event ids
//               with an expiry only, never alert content, 16 §8.9) lets the first tab claim an
//               event for 30 s; the others skip it.
//
// Nothing here leaves the browser.

/** How long an event id stays claimed (docs/15 §9.9a). */
export const CLAIM_TTL_MS = 30_000;
/** Most marks kept in localStorage. */
export const MAX_MARKS = 200;
/** The lock and channel names. */
export const LOCK_NAME = 'argos.ui.alertSound';
export const CHANNEL_NAME = 'argos-alert-sound';

/** The parts of navigator.locks used here. */
export interface LocksLike {
  request(
    name: string,
    options: { signal?: AbortSignal; steal?: boolean },
    callback: (lock: unknown) => Promise<unknown>,
  ): Promise<unknown>;
}

/** The parts of BroadcastChannel used here. */
export interface ChannelLike {
  postMessage(message: unknown): void;
  addEventListener(type: 'message', listener: (event: MessageEvent) => void): void;
  close(): void;
}

export interface TabEnvironment {
  readonly locks: LocksLike | null;
  readonly openChannel: ((name: string) => ChannelLike) | null;
  readonly now: () => number;
}

/** The browser's locks and channels (looked up at call time, so a test can replace them). */
export function browserTabEnvironment(): TabEnvironment {
  const nav = globalThis.navigator as (Navigator & { locks?: LocksLike }) | undefined;
  const Channel = (
    globalThis as unknown as { BroadcastChannel?: new (name: string) => ChannelLike }
  ).BroadcastChannel;
  return {
    locks: nav?.locks ?? null,
    openChannel: Channel === undefined ? null : (name) => new Channel(name),
    now: () => Date.now(),
  };
}

/** Reads the marks: event id (or repeat slot) to expiry time; unreadable storage is empty. */
function readMarks(): Record<string, number> {
  try {
    const raw = localStorage.getItem('argos.ui.alertSeen');
    if (raw === null) {
      return {};
    }
    const parsed: unknown = JSON.parse(raw);
    if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
      return {};
    }
    const out: Record<string, number> = {};
    for (const [key, value] of Object.entries(parsed)) {
      if (/^[0-9A-Za-z:_-]{1,80}$/.test(key) && typeof value === 'number') {
        out[key] = value;
      }
    }
    return out;
  } catch {
    return {};
  }
}

function writeMarks(marks: Record<string, number>): void {
  try {
    localStorage.setItem('argos.ui.alertSeen', JSON.stringify(marks));
  } catch {
    // Storage unavailable: this tab handles the event (a second tab may too).
  }
}

/** The coordination mode in use. */
export type TabMode = 'locks' | 'marks';

export class TabCoordinator {
  readonly mode: TabMode;
  private leader: boolean;
  private disposed = false;
  private release: (() => void) | null = null;
  private queued: AbortController | null = null;
  private generation = 0;
  private readonly seen = new Map<string, number>();
  private readonly channel: ChannelLike | null;
  private readonly leaderListeners = new Set<(leader: boolean) => void>();
  private readonly sharedListeners = new Set<(data: unknown) => void>();
  private readonly env: TabEnvironment;

  constructor(env: TabEnvironment = browserTabEnvironment()) {
    this.env = env;
    this.mode = env.locks === null ? 'marks' : 'locks';
    // Without locks every tab handles events (the marks keep them apart).
    this.leader = this.mode === 'marks';
    this.channel = this.mode === 'locks' && env.openChannel !== null ? this.open() : null;
    if (this.mode === 'locks') {
      this.queue(false);
    }
  }

  private open(): ChannelLike | null {
    try {
      const channel = this.env.openChannel?.(CHANNEL_NAME) ?? null;
      channel?.addEventListener('message', (event) => {
        const message: unknown = event.data;
        if (
          typeof message === 'object' &&
          message !== null &&
          (message as { type?: unknown }).type === 'push'
        ) {
          const data = (message as { data?: unknown }).data;
          for (const listener of [...this.sharedListeners]) {
            listener(data);
          }
        }
      });
      return channel;
    } catch {
      return null;
    }
  }

  /**
   * Asks for the lock: queued (`steal` false) or taking it from the leader. Only the newest
   * request counts: an older one that is granted or ends later is ignored (a takeover replaces the
   * queued request).
   */
  private queue(steal: boolean): void {
    const locks = this.env.locks;
    if (locks === null || this.disposed) {
      return;
    }
    this.generation += 1;
    const generation = this.generation;
    const hold = (): Promise<void> => {
      if (generation !== this.generation || this.disposed) {
        // Replaced meanwhile: give the lock back at once.
        return Promise.resolve();
      }
      this.setLeader(true);
      return new Promise<void>((resolve) => {
        this.release = resolve;
      });
    };
    const ended = (): void => {
      if (generation !== this.generation) {
        return;
      }
      // Released, stolen by another tab or aborted: follow, and queue again.
      this.release = null;
      this.setLeader(false);
      this.queue(false);
    };
    let request: Promise<unknown>;
    try {
      if (steal) {
        // A steal cannot carry a signal (Web Locks API); dispose() resolves the hold instead.
        request = locks.request(LOCK_NAME, { steal: true }, hold);
      } else {
        const controller = new AbortController();
        this.queued = controller;
        request = locks.request(LOCK_NAME, { signal: controller.signal }, hold);
      }
    } catch {
      this.setLeader(false);
      return;
    }
    request.then(ended, ended);
  }

  private setLeader(leader: boolean): void {
    if (this.leader === leader) {
      return;
    }
    this.leader = leader;
    for (const listener of [...this.leaderListeners]) {
      listener(leader);
    }
  }

  /** Whether this tab sounds and notifies. */
  isLeader(): boolean {
    return this.leader;
  }

  /** Calls `listener` when the lead changes; returns the unsubscribe. */
  onLeaderChange(listener: (leader: boolean) => void): () => void {
    this.leaderListeners.add(listener);
    return () => {
      this.leaderListeners.delete(listener);
    };
  }

  /** Calls `listener` with the push data other tabs forwarded; returns the unsubscribe. */
  onShared(listener: (data: unknown) => void): () => void {
    this.sharedListeners.add(listener);
    return () => {
      this.sharedListeners.delete(listener);
    };
  }

  /** Forwards a push this tab received to the leader (followers only). */
  share(data: unknown): void {
    if (this.mode !== 'locks' || this.leader || this.channel === null) {
      return;
    }
    try {
      this.channel.postMessage({ type: 'push', data });
    } catch {
      // A payload the channel cannot clone: the leader has its own socket.
    }
  }

  /** The user acts in this tab: it takes the lead (Web Locks only). */
  takeOver(): void {
    if (this.mode !== 'locks' || this.leader || this.disposed) {
      return;
    }
    const queued = this.queued;
    this.queued = null;
    // The steal below makes the queued request stale before its abort settles.
    this.queue(true);
    queued?.abort();
  }

  /**
   * Whether this tab handles `key` (an event id, or a repeat slot): the leader handles each key
   * once in 30 s; without locks the first tab to mark it in localStorage does.
   */
  claim(key: string): boolean {
    const now = this.env.now();
    for (const [k, expiry] of this.seen) {
      if (expiry <= now) {
        this.seen.delete(k);
      }
    }
    if (!this.leader || this.seen.has(key)) {
      return false;
    }
    if (this.mode === 'marks') {
      const marks = readMarks();
      const live: Record<string, number> = {};
      for (const [k, expiry] of Object.entries(marks)) {
        if (expiry > now) {
          live[k] = expiry;
        }
      }
      if (live[key] !== undefined) {
        this.seen.set(key, live[key]);
        return false;
      }
      live[key] = now + CLAIM_TTL_MS;
      const kept = Object.entries(live)
        .sort((a, b) => b[1] - a[1])
        .slice(0, MAX_MARKS);
      writeMarks(Object.fromEntries(kept));
    }
    this.seen.set(key, now + CLAIM_TTL_MS);
    return true;
  }

  /** Releases the lead and the channel. */
  dispose(): void {
    this.disposed = true;
    this.generation += 1;
    this.queued?.abort();
    this.queued = null;
    const release = this.release;
    this.release = null;
    release?.();
    this.channel?.close();
    this.leaderListeners.clear();
    this.sharedListeners.clear();
    this.leader = false;
  }
}
