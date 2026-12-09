// SPDX-License-Identifier: Apache-2.0
//
// The alert sounds (docs/15 §9.9a, ADR-0011 C-313): synthesised with Web Audio, no audio file, no
// request, no CSP change. Each sound is a list of sine tones with a short attack and an
// exponential decay (OscillatorNode + GainNode).
//
//   warn      new FIRING of a warning                  880 Hz beep twice (120 ms each, 80 ms gap)
//   critical  new FIRING of a critical alert, a rise   960 / 720 Hz alternating three times
//             from warning to critical                 (180 ms each tone)
//   repeat    an unacknowledged critical alert, every  the critical sound once
//             repeat_s seconds (C-314)
//   resolved  RESOLVED (optional, resolved_chime)      660 -> 880 Hz rising once (300 ms)

/** The four sound events. */
export type SoundKind = 'warn' | 'critical' | 'repeat' | 'resolved';

/** One tone: a frequency (gliding to `endHz` when set) from `startMs` for `durationMs`. */
export interface Tone {
  readonly hz: number;
  readonly endHz?: number;
  readonly startMs: number;
  readonly durationMs: number;
}

const CRITICAL: readonly Tone[] = [
  { hz: 960, startMs: 0, durationMs: 180 },
  { hz: 720, startMs: 180, durationMs: 180 },
  { hz: 960, startMs: 360, durationMs: 180 },
  { hz: 720, startMs: 540, durationMs: 180 },
  { hz: 960, startMs: 720, durationMs: 180 },
  { hz: 720, startMs: 900, durationMs: 180 },
];

/** The tones of every sound (docs/15 §9.9a table). */
export const SOUNDS: Readonly<Record<SoundKind, readonly Tone[]>> = {
  warn: [
    { hz: 880, startMs: 0, durationMs: 120 },
    { hz: 880, startMs: 200, durationMs: 120 },
  ],
  critical: CRITICAL,
  repeat: CRITICAL,
  resolved: [{ hz: 660, endHz: 880, startMs: 0, durationMs: 300 }],
};

/** Length of a sound, milliseconds. */
export function soundLengthMs(kind: SoundKind): number {
  return Math.max(...SOUNDS[kind].map((tone) => tone.startMs + tone.durationMs));
}

/**
 * Peak gain of a volume setting (0 to 100). The curve is quadratic so that the lower half of the
 * slider stays usable, and the peak stays below 0.5 so that the sum of two tones never clips.
 */
export function peakGain(volume: number): number {
  const v = Math.min(100, Math.max(0, Math.round(volume))) / 100;
  return 0.5 * v * v;
}
