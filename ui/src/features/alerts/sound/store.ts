// SPDX-License-Identifier: Apache-2.0
//
// The page's alert sound state (docs/15 §3.2, §3.4, §9.9a; ADR-0011 C-313, C-314), shared by the
// controller (AlertSoundController), the top bar's sound button and the kiosk badge: whether the
// user's sound is on, the device mute, whether the browser blocks playback, the sound that waits
// for a gesture, the count of unacknowledged critical alerts and the last announcement. Transient
// page state (docs/15 §4.1); the only stored value is the device mute (`argos.ui.alertMute`, this
// browser only, separate from the user's settings).
import { create } from 'zustand';

import type { Untrusted } from '../../../api/untrusted';

import { AlarmPlayer, type AudioState } from './audio';
import type { Severity } from './decide';
import type { SoundKind } from './tones';

/** The device mute of this browser (the top bar's speaker button). */
export function readAlertMute(): boolean {
  try {
    return localStorage.getItem('argos.ui.alertMute') === '1';
  } catch {
    return false;
  }
}

export function writeAlertMute(muted: boolean): void {
  try {
    if (muted) {
      localStorage.setItem('argos.ui.alertMute', '1');
    } else {
      localStorage.removeItem('argos.ui.alertMute');
    }
  } catch {
    // Storage unavailable: the mute lasts for this page only.
  }
}

/** One announcement of the assertive line (docs/15 §9.9a accessibility). */
export interface Announcement {
  /** Increases with every announcement (the line re-renders even for the same rule). */
  readonly id: number;
  readonly severity: Severity;
  readonly ruleName: Untrusted | null;
}

export interface AlertSoundState {
  /** The user's sound is on (settings, or the kiosk's `alert_sound` key). */
  readonly enabled: boolean;
  /** This browser's mute. */
  readonly muted: boolean;
  /** Whether the browser lets the page play (`blocked` until a gesture). */
  readonly audio: AudioState;
  /** A sound the browser blocked: played once after the next gesture. */
  readonly pending: SoundKind | null;
  /** Unacknowledged critical alerts in the user's scope (the kiosk badge, the repeat). */
  readonly unackedCritical: number;
  readonly announcement: Announcement | null;
  readonly setEnabled: (enabled: boolean) => void;
  readonly setMuted: (muted: boolean) => void;
  readonly setAudio: (audio: AudioState) => void;
  readonly setPending: (kind: SoundKind | null) => void;
  readonly setUnackedCritical: (count: number) => void;
  readonly announce: (severity: Severity, ruleName: Untrusted | null) => void;
}

export const useAlertSoundStore = create<AlertSoundState>((set) => ({
  enabled: false,
  muted: readAlertMute(),
  audio: 'unavailable',
  pending: null,
  unackedCritical: 0,
  announcement: null,
  setEnabled: (enabled) => {
    set({ enabled });
  },
  setMuted: (muted) => {
    writeAlertMute(muted);
    set(muted ? { muted, pending: null } : { muted });
  },
  setAudio: (audio) => {
    set({ audio });
  },
  setPending: (pending) => {
    set({ pending });
  },
  setUnackedCritical: (unackedCritical) => {
    set({ unackedCritical });
  },
  announce: (severity, ruleName) => {
    set((state) => ({
      announcement: { id: (state.announcement?.id ?? 0) + 1, severity, ruleName },
    }));
  },
}));

let player: AlarmPlayer | null = null;

/** The page's player (created on first use). */
export function alarmPlayer(): AlarmPlayer {
  player ??= new AlarmPlayer();
  return player;
}

/** Replaces the page's player (tests). */
export function setAlarmPlayer(next: AlarmPlayer | null): void {
  player = next;
}

/**
 * Starts a blocked AudioContext from a user gesture and plays the sound that waited for it once
 * (docs/15 §9.9a: "누르면 resume() 후 그 소리를 한 번 낸다").
 */
export async function unlockAudio(volume: number): Promise<void> {
  const p = alarmPlayer();
  const store = useAlertSoundStore.getState();
  const running = await p.resume();
  store.setAudio(p.state());
  const pending = useAlertSoundStore.getState().pending;
  if (running && pending !== null) {
    store.setPending(null);
    if (!useAlertSoundStore.getState().muted) {
      p.play(pending, volume);
    }
  }
}
