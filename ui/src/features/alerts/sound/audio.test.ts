// SPDX-License-Identifier: Apache-2.0
//
// T-UI-360 the alert sounds of docs/15 §9.9a synthesised with Web Audio (a recording fake
// AudioContext: frequencies, start times and lengths of every tone, the gain envelope, the volume),
// and T-UI-363 the autoplay block: a suspended context plays nothing until resume().
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { AlarmPlayer } from './audio';
import { FakeAudioContext } from './testing/fakes';
import { peakGain, SOUNDS, soundLengthMs, type SoundKind } from './tones';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-313' };

function player(): AlarmPlayer {
  return new AlarmPlayer(() => new FakeAudioContext());
}

/** The tones a context played: frequency, start offset and length in ms (rounded). */
function tones(ctx: FakeAudioContext) {
  return ctx.oscillators.map((osc) => {
    const set = osc.frequency.calls.find((c) => c[0] === 'set');
    const glide = osc.frequency.calls.find((c) => c[0] === 'linear');
    const start = set?.[2] ?? 0;
    return {
      hz: set?.[1],
      endHz: glide?.[1],
      startMs: Math.round((start - ctx.currentTime - 0.02) * 1000) + 0,
      lengthMs: Math.round((osc.stopAt - 0.02 - start) * 1000) + 0,
      type: osc.type,
    };
  });
}

beforeEach(() => {
  FakeAudioContext.reset();
});

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('T-UI-360 alert sounds (docs/15 §9.9a table, Web Audio synthesis)', () => {
  it('T-UI-360 warn: 880 Hz twice, 120 ms each with an 80 ms gap', () => {
    const p = player();
    expect(p.play('warn', 70)).toBe('played');
    const ctx = FakeAudioContext.instances[0] as FakeAudioContext;
    expect(tones(ctx)).toEqual([
      { hz: 880, endHz: undefined, startMs: 0, lengthMs: 120, type: 'sine' },
      { hz: 880, endHz: undefined, startMs: 200, lengthMs: 120, type: 'sine' },
    ]);
  });

  it('T-UI-360 critical and repeat: 960 / 720 Hz alternating three times, 180 ms each', () => {
    for (const kind of ['critical', 'repeat'] as const) {
      FakeAudioContext.reset();
      player().play(kind, 70);
      const ctx = FakeAudioContext.instances[0] as FakeAudioContext;
      expect(tones(ctx).map((t) => [t.hz, t.startMs, t.lengthMs])).toEqual([
        [960, 0, 180],
        [720, 180, 180],
        [960, 360, 180],
        [720, 540, 180],
        [960, 720, 180],
        [720, 900, 180],
      ]);
    }
    expect(soundLengthMs('critical')).toBe(1080);
  });

  it('T-UI-360 resolved: one tone rising from 660 to 880 Hz', () => {
    player().play('resolved', 70);
    const ctx = FakeAudioContext.instances[0] as FakeAudioContext;
    expect(tones(ctx)).toEqual([{ hz: 660, endHz: 880, startMs: 0, lengthMs: 300, type: 'sine' }]);
  });

  it('T-UI-360 every tone decays (GainNode envelope) at the volume of the setting', () => {
    const p = player();
    p.play('warn', 50);
    const ctx = FakeAudioContext.instances[0] as FakeAudioContext;
    for (const osc of ctx.oscillators) {
      const gain = osc.target;
      expect(gain).not.toBeNull();
      expect(gain?.target).toBe(ctx.destination);
      const calls = gain?.gain.calls ?? [];
      expect(calls.map((c) => c[0])).toEqual(['set', 'linear', 'exponential']);
      expect(calls[1]?.[1]).toBeCloseTo(peakGain(50));
      expect(calls[2]?.[1]).toBeLessThan(0.001);
    }
    expect(peakGain(100)).toBe(0.5);
    expect(peakGain(0)).toBe(0);
    expect(peakGain(150)).toBe(0.5);
  });

  it('T-UI-360 volume 0 plays nothing; no file is fetched for any sound', () => {
    const fetchSpy = vi.fn();
    vi.stubGlobal('fetch', fetchSpy);
    const p = player();
    expect(p.play('critical', 0)).toBe('silent');
    for (const kind of Object.keys(SOUNDS) as SoundKind[]) {
      p.play(kind, 70);
    }
    expect(fetchSpy).not.toHaveBeenCalled();
    // One context for the page, created on first need.
    expect(FakeAudioContext.instances).toHaveLength(1);
  });

  it('T-UI-360 without Web Audio the player is unavailable and silent', () => {
    const p = new AlarmPlayer(() => null);
    expect(p.play('critical', 70)).toBe('unavailable');
    expect(p.prepare()).toBe('unavailable');
  });
});

describe('T-UI-363 autoplay block (docs/15 §9.9a)', () => {
  it('T-UI-363 a suspended context is blocked: nothing plays until resume() from a gesture', async () => {
    FakeAudioContext.initialState = 'suspended';
    const p = player();
    expect(p.prepare()).toBe('blocked');
    const changes = vi.fn();
    p.subscribe(changes);
    expect(p.play('critical', 70)).toBe('blocked');
    const ctx = FakeAudioContext.instances[0] as FakeAudioContext;
    expect(ctx.oscillators).toHaveLength(0);

    await expect(p.resume()).resolves.toBe(true);
    expect(ctx.resumeCalls).toBe(1);
    expect(p.state()).toBe('running');
    expect(changes).toHaveBeenCalled();
    expect(p.play('critical', 70)).toBe('played');
    expect(ctx.oscillators).toHaveLength(6);
  });

  it('T-UI-363 a refused resume stays blocked', async () => {
    FakeAudioContext.initialState = 'suspended';
    FakeAudioContext.resumeAllowed = false;
    const p = player();
    await expect(p.resume()).resolves.toBe(false);
    expect(p.state()).toBe('blocked');
  });
});
