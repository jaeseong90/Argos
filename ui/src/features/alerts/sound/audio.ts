// SPDX-License-Identifier: Apache-2.0
//
// Plays the alert sounds of tones.ts with Web Audio (docs/15 §9.9a, ADR-0011 C-313): one
// AudioContext per page, created on first need, an OscillatorNode and a GainNode per tone. No audio
// file is fetched and nothing leaves the browser.
//
// Autoplay: browsers start an AudioContext "suspended" until the page gets a user gesture. A sound
// requested in that state is not played; the player reports `blocked`, the top bar (and the kiosk
// badge) offer "click to enable sound", and resume() from that click (or any later gesture on the
// page) starts the context so the next sound plays. Argos never works around the policy (docs/15
// §18 #12).
//
// The browser interfaces are reduced to what is used, so the unit tests and the E2E suite can put
// a recording fake in place of AudioContext (the tests judge the calls, never real sound).
import { peakGain, SOUNDS, type SoundKind } from './tones';

export interface AudioParamLike {
  setValueAtTime(value: number, time: number): unknown;
  linearRampToValueAtTime(value: number, time: number): unknown;
  exponentialRampToValueAtTime(value: number, time: number): unknown;
}

export interface OscillatorLike {
  type: string;
  readonly frequency: AudioParamLike;
  connect(destination: GainLike): unknown;
  start(when: number): void;
  stop(when: number): void;
}

export interface GainLike {
  readonly gain: AudioParamLike;
  connect(destination: unknown): unknown;
}

export interface AudioContextLike {
  readonly state: string;
  readonly currentTime: number;
  readonly destination: unknown;
  createOscillator(): OscillatorLike;
  createGain(): GainLike;
  resume(): Promise<void>;
  addEventListener?(type: 'statechange', listener: () => void): void;
}

/** Creates the page's AudioContext; null when the browser has none. */
export type AudioContextFactory = () => AudioContextLike | null;

type AudioContextConstructor = new () => AudioContextLike;

/** The browser's AudioContext (looked up at call time, so a test can replace it first). */
export function browserAudioContext(): AudioContextLike | null {
  const scope = globalThis as unknown as {
    AudioContext?: AudioContextConstructor;
    webkitAudioContext?: AudioContextConstructor;
  };
  const Ctor = scope.AudioContext ?? scope.webkitAudioContext;
  if (Ctor === undefined) {
    return null;
  }
  try {
    return new Ctor();
  } catch {
    return null;
  }
}

/** Whether the page may play: `running`, `blocked` (waits for a gesture) or `unavailable`. */
export type AudioState = 'running' | 'blocked' | 'unavailable';

/** What a play request did. */
export type PlayResult = 'played' | 'blocked' | 'silent' | 'unavailable';

/** Seconds before the first tone, so that the schedule never starts in the past. */
const LEAD_S = 0.02;
/** Attack of every tone, seconds. */
const ATTACK_S = 0.01;
/** The gain an exponential ramp starts from and decays to (it cannot reach 0). */
const FLOOR = 0.0001;

export class AlarmPlayer {
  private context: AudioContextLike | null = null;
  private created = false;
  private readonly listeners = new Set<() => void>();
  private readonly factory: AudioContextFactory;

  constructor(factory: AudioContextFactory = browserAudioContext) {
    this.factory = factory;
  }

  /** The context, created on the first call (null when the browser has no Web Audio). */
  private ensure(): AudioContextLike | null {
    if (!this.created) {
      this.created = true;
      this.context = this.factory();
      this.context?.addEventListener?.('statechange', () => {
        this.notify();
      });
    }
    return this.context;
  }

  /** Creates the context now (to learn early whether autoplay is blocked). */
  prepare(): AudioState {
    this.ensure();
    return this.state();
  }

  /** The current state; `unavailable` before prepare() or play() and without Web Audio. */
  state(): AudioState {
    const ctx = this.context;
    if (ctx === null) {
      return 'unavailable';
    }
    return ctx.state === 'running' ? 'running' : 'blocked';
  }

  /** Calls `listener` when the state may have changed; returns the unsubscribe. */
  subscribe(listener: () => void): () => void {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  }

  private notify(): void {
    for (const listener of [...this.listeners]) {
      listener();
    }
  }

  /** Plays `kind` at `volume` (0 to 100) unless the context waits for a gesture. */
  play(kind: SoundKind, volume: number): PlayResult {
    const peak = peakGain(volume);
    if (peak <= 0) {
      return 'silent';
    }
    const ctx = this.ensure();
    if (ctx === null) {
      return 'unavailable';
    }
    if (ctx.state !== 'running') {
      return 'blocked';
    }
    const t0 = ctx.currentTime + LEAD_S;
    for (const tone of SOUNDS[kind]) {
      const start = t0 + tone.startMs / 1000;
      const end = start + tone.durationMs / 1000;
      const osc = ctx.createOscillator();
      osc.type = 'sine';
      osc.frequency.setValueAtTime(tone.hz, start);
      if (tone.endHz !== undefined) {
        osc.frequency.linearRampToValueAtTime(tone.endHz, end);
      }
      const gain = ctx.createGain();
      gain.gain.setValueAtTime(FLOOR, start);
      gain.gain.linearRampToValueAtTime(peak, start + ATTACK_S);
      gain.gain.exponentialRampToValueAtTime(FLOOR, end);
      osc.connect(gain);
      gain.connect(ctx.destination);
      osc.start(start);
      osc.stop(end + LEAD_S);
    }
    return 'played';
  }

  /**
   * Starts a suspended context; call it from a user gesture (a click, a key). Resolves whether the
   * context runs afterwards.
   */
  async resume(): Promise<boolean> {
    const ctx = this.ensure();
    if (ctx === null) {
      return false;
    }
    if (ctx.state !== 'running') {
      try {
        await ctx.resume();
      } catch {
        // Refused (no gesture): stays blocked.
      }
    }
    this.notify();
    return ctx.state === 'running';
  }
}
