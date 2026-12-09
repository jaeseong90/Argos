// SPDX-License-Identifier: Apache-2.0
//
// The kiosk badge's sound part (docs/15 §3.4, ADR-0011 C-314): the sound state in three words
// (on, off, "blocked, tap the screen") and the count of unacknowledged critical alerts. A tap on it
// (or anywhere on the screen, AlertSoundController) starts a blocked AudioContext. The kiosk follows
// the user's settings; `alert_sound=on|off` in the URL changes this screen only. Each announced
// alert inverts the badge's colours once (not with prefers-reduced-motion); the assertive line of
// AlertSoundController speaks it.
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { DEFAULT_PREFERENCES, usePreferences } from '../../../api/preferences';

import { flashAllowed } from './AlertSoundController';
import { SpeakerIcon } from './SoundButton';
import { unlockAudio, useAlertSoundStore } from './store';

import './sound.css';

/** How long the colour inversion lasts, ms. */
export const FLASH_MS = 1_200;

/** The sound state the badge shows. */
export type KioskSoundState = 'on' | 'off' | 'blocked';

export function kioskSoundState(enabled: boolean, muted: boolean, audio: string): KioskSoundState {
  if (!enabled || muted) {
    return 'off';
  }
  return audio === 'blocked' ? 'blocked' : 'on';
}

export function KioskSoundBadge() {
  const { t } = useTranslation(['common', 'shell']);
  const enabled = useAlertSoundStore((s) => s.enabled);
  const muted = useAlertSoundStore((s) => s.muted);
  const audio = useAlertSoundStore((s) => s.audio);
  const count = useAlertSoundStore((s) => s.unackedCritical);
  const announcement = useAlertSoundStore((s) => s.announcement);
  const prefs = usePreferences();
  const volume = (prefs.data ?? DEFAULT_PREFERENCES).alert_sound.volume;
  const state = kioskSoundState(enabled, muted, audio);

  // One colour inversion per announcement.
  const [flashing, setFlashing] = useState<number | null>(null);
  const announced = announcement?.id ?? null;
  const [seen, setSeen] = useState<number | null>(announced);
  if (announced !== seen) {
    setSeen(announced);
    if (announced !== null && flashAllowed()) {
      setFlashing(announced);
    }
  }
  useEffect(() => {
    if (flashing === null) {
      return undefined;
    }
    const timer = setTimeout(() => {
      setFlashing(null);
    }, FLASH_MS);
    return () => {
      clearTimeout(timer);
    };
  }, [flashing]);

  const text =
    state === 'on'
      ? t('shell:alertSound.kiosk.on')
      : state === 'blocked'
        ? t('shell:alertSound.kiosk.blocked')
        : t('shell:alertSound.kiosk.off');
  return (
    <span
      className={flashing === null ? 'kiosk-sound' : 'kiosk-sound kiosk-sound--flash'}
      data-testid="kiosk-sound"
      data-state={state}
      data-flash={flashing === null ? '0' : '1'}
    >
      {state === 'blocked' ? (
        <button
          type="button"
          className="kiosk-sound__unlock"
          onClick={() => {
            void unlockAudio(volume);
          }}
          data-testid="kiosk-sound-unlock"
        >
          <SpeakerIcon muted />
          <span>{text}</span>
        </button>
      ) : (
        <span className="kiosk-sound__state">
          <SpeakerIcon muted={state === 'off'} />
          <span>{text}</span>
        </span>
      )}
      <span
        className={
          count > 0 ? 'kiosk-sound__count kiosk-sound__count--critical' : 'kiosk-sound__count'
        }
        data-testid="kiosk-sound-count"
        data-count={count}
      >
        {t('shell:alertSound.kiosk.unacked', { count })}
      </span>
    </span>
  );
}
