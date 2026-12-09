// SPDX-License-Identifier: Apache-2.0
//
// Recording fakes of the browser APIs the alert sound uses (T-UI-360~375): AudioContext,
// Notification, navigator.locks and BroadcastChannel. The tests judge the recorded calls, never
// real sound (docs/18 A.28). Test-only module: nothing in the application imports it.
import type { AudioContextLike, GainLike, OscillatorLike } from '../audio';
import type { ChannelLike, LocksLike } from '../tabs';

/** One recorded AudioParam call. */
export type ParamCall = readonly ['set' | 'linear' | 'exponential', number, number];

class FakeParam {
  readonly calls: ParamCall[] = [];

  setValueAtTime(value: number, time: number): void {
    this.calls.push(['set', value, time]);
  }

  linearRampToValueAtTime(value: number, time: number): void {
    this.calls.push(['linear', value, time]);
  }

  exponentialRampToValueAtTime(value: number, time: number): void {
    this.calls.push(['exponential', value, time]);
  }
}

export class FakeGain implements GainLike {
  readonly gain = new FakeParam();
  target: unknown = null;

  connect(destination: unknown): unknown {
    this.target = destination;
    return destination;
  }
}

export class FakeOscillator implements OscillatorLike {
  type = '';
  readonly frequency = new FakeParam();
  target: FakeGain | null = null;
  startAt = -1;
  stopAt = -1;

  connect(destination: GainLike): unknown {
    this.target = destination as FakeGain;
    return destination;
  }

  start(when: number): void {
    this.startAt = when;
  }

  stop(when: number): void {
    this.stopAt = when;
  }
}

/** An AudioContext that records every node; `running` unless created blocked. */
export class FakeAudioContext implements AudioContextLike {
  static instances: FakeAudioContext[] = [];
  /** The state of the next context: `suspended` imitates the autoplay policy. */
  static initialState = 'running';
  /** Whether resume() starts the context (a user gesture). */
  static resumeAllowed = true;

  state: string;
  currentTime = 10;
  readonly destination = { kind: 'destination' };
  readonly oscillators: FakeOscillator[] = [];
  resumeCalls = 0;
  private readonly listeners: (() => void)[] = [];

  constructor() {
    this.state = FakeAudioContext.initialState;
    FakeAudioContext.instances.push(this);
  }

  static reset(): void {
    FakeAudioContext.instances = [];
    FakeAudioContext.initialState = 'running';
    FakeAudioContext.resumeAllowed = true;
  }

  /** Every oscillator of every context. */
  static allOscillators(): FakeOscillator[] {
    return FakeAudioContext.instances.flatMap((c) => c.oscillators);
  }

  createOscillator(): FakeOscillator {
    const osc = new FakeOscillator();
    this.oscillators.push(osc);
    return osc;
  }

  createGain(): FakeGain {
    return new FakeGain();
  }

  resume(): Promise<void> {
    this.resumeCalls += 1;
    if (FakeAudioContext.resumeAllowed && this.state !== 'running') {
      this.state = 'running';
      for (const listener of this.listeners) {
        listener();
      }
    }
    return Promise.resolve();
  }

  addEventListener(_type: 'statechange', listener: () => void): void {
    this.listeners.push(listener);
  }
}

/** One recorded notification. */
export interface ShownNotification {
  readonly title: string;
  readonly options: NotificationOptions | undefined;
  readonly instance: FakeNotification;
}

/** A Notification constructor that records what it shows and permission requests. */
export class FakeNotification {
  static permission: NotificationPermission = 'default';
  /** The permission a request grants. */
  static answer: NotificationPermission = 'granted';
  static requests = 0;
  static shown: ShownNotification[] = [];

  onclick: ((event: Event) => void) | null = null;
  closed = false;

  constructor(title: string, options?: NotificationOptions) {
    FakeNotification.shown.push({ title, options, instance: this });
  }

  static reset(): void {
    FakeNotification.permission = 'default';
    FakeNotification.answer = 'granted';
    FakeNotification.requests = 0;
    FakeNotification.shown = [];
  }

  static requestPermission(): Promise<NotificationPermission> {
    FakeNotification.requests += 1;
    FakeNotification.permission = FakeNotification.answer;
    return Promise.resolve(FakeNotification.permission);
  }

  close(): void {
    this.closed = true;
  }

  /** Simulates the user's click. */
  click(): void {
    this.onclick?.(new Event('click', { cancelable: true }));
  }
}

interface LockEntry {
  readonly callback: (lock: unknown) => Promise<unknown>;
  readonly resolve: (value: unknown) => void;
  readonly reject: (reason: unknown) => void;
}

/** One origin's lock manager: exclusive locks, a queue, `steal` and `signal` (one lock name). */
export class FakeLocks implements LocksLike {
  private holder: LockEntry | null = null;
  private readonly queue: LockEntry[] = [];

  request(
    _name: string,
    options: { signal?: AbortSignal; steal?: boolean },
    callback: (lock: unknown) => Promise<unknown>,
  ): Promise<unknown> {
    return new Promise((resolve, reject) => {
      const entry: LockEntry = { callback, resolve, reject };
      if (options.steal === true) {
        const old = this.holder;
        this.holder = null;
        old?.reject(new DOMException('The lock was stolen', 'AbortError'));
        this.grant(entry);
        return;
      }
      if (this.holder === null) {
        this.grant(entry);
        return;
      }
      this.queue.push(entry);
      options.signal?.addEventListener('abort', () => {
        const i = this.queue.indexOf(entry);
        if (i >= 0) {
          this.queue.splice(i, 1);
          reject(new DOMException('The request was aborted', 'AbortError'));
        }
      });
    });
  }

  /** Whether some tab holds the lock. */
  held(): boolean {
    return this.holder !== null;
  }

  private grant(entry: LockEntry): void {
    this.holder = entry;
    entry.callback({ name: 'lock' }).then(
      (value) => {
        if (this.holder === entry) {
          this.holder = null;
          entry.resolve(value);
          this.next();
        }
      },
      (error: unknown) => {
        if (this.holder === entry) {
          this.holder = null;
          entry.reject(error);
          this.next();
        }
      },
    );
  }

  private next(): void {
    const entry = this.queue.shift();
    if (entry !== undefined) {
      this.grant(entry);
    }
  }
}

/** BroadcastChannels of one origin: a message reaches every other channel of the same name. */
export class FakeChannels {
  readonly posted: unknown[] = [];
  private readonly open: { name: string; channel: FakeChannel }[] = [];

  create(name: string): FakeChannel {
    const channel = new FakeChannel(this, name);
    this.open.push({ name, channel });
    return channel;
  }

  deliver(from: FakeChannel, name: string, message: unknown): void {
    this.posted.push(message);
    for (const entry of this.open) {
      if (entry.name === name && entry.channel !== from && !entry.channel.closed) {
        entry.channel.receive(structuredClone(message));
      }
    }
  }
}

export class FakeChannel implements ChannelLike {
  closed = false;
  private readonly listeners: ((event: MessageEvent) => void)[] = [];
  private readonly hub: FakeChannels;
  private readonly name: string;

  constructor(hub: FakeChannels, name: string) {
    this.hub = hub;
    this.name = name;
  }

  postMessage(message: unknown): void {
    this.hub.deliver(this, this.name, message);
  }

  addEventListener(_type: 'message', listener: (event: MessageEvent) => void): void {
    this.listeners.push(listener);
  }

  receive(data: unknown): void {
    for (const listener of this.listeners) {
      listener(new MessageEvent('message', { data }));
    }
  }

  close(): void {
    this.closed = true;
  }
}

/** A push payload of the `alert` topic (docs/14 §5.2) with the C-313 fields. */
export function alertPushData(overrides: Record<string, unknown> = {}): Record<string, unknown> {
  return {
    event: {
      event_id: '01935a2b-7c00-7000-8000-000000000001',
      ts: '2026-12-08T00:00:00Z',
      app: { id: 3, name: 'shop' },
      env: 'prod',
      target: { type: 'instance', id: '12', name: 'host-a:8080' },
      rule: { id: 'r-1', name: 'Error rate high', metric: 'error_rate', unit: 'ratio' },
      severity: 'critical',
      from_state: 'PENDING',
      state: 'FIRING',
      value: 0.12,
      threshold: 0.05,
      duration_s: 0,
      reason: 'condition',
      held_by_maintenance: null,
      inhibited_by: null,
      deeplink: 'https://argos.example.com/apps/3/dashboard',
      ...overrides,
    },
  };
}
