// SPDX-License-Identifier: Apache-2.0
//
// The top bar's sound controls next to the alert bell (docs/15 §3.2, §9.9a; ADR-0011 C-313): a
// speaker button that mutes alert sound in this browser only (`argos.ui.alertMute`, separate from
// the user's settings), and, while the browser blocks playback, a "click to enable sound" pill
// whose click starts the AudioContext and plays the sound that waited once. Shown only while the
// user's sound is on.
import { useTranslation } from 'react-i18next';

import { DEFAULT_PREFERENCES, usePreferences } from '../../../api/preferences';

import { unlockAudio, useAlertSoundStore } from './store';

import './sound.css';

/** 16px line speaker, with waves or a cross (docs/15 §13.1: line icons, no emoji). */
export function SpeakerIcon({ muted }: { readonly muted: boolean }) {
  return (
    <svg
      width="16"
      height="16"
      viewBox="0 0 16 16"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.3"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
      focusable="false"
    >
      <path d="M2.5 6h2.5l3.5-3v10L5 10H2.5z" />
      {muted ? (
        <path d="M11 6l3.5 4M14.5 6L11 10" />
      ) : (
        <path d="M10.8 5.8a3 3 0 0 1 0 4.4M12.6 4a5.5 5.5 0 0 1 0 8" />
      )}
    </svg>
  );
}

export function AlertSoundButton() {
  const { t } = useTranslation(['common', 'shell']);
  const enabled = useAlertSoundStore((s) => s.enabled);
  const muted = useAlertSoundStore((s) => s.muted);
  const audio = useAlertSoundStore((s) => s.audio);
  const setMuted = useAlertSoundStore((s) => s.setMuted);
  const prefs = usePreferences();
  if (!enabled) {
    return null;
  }
  const volume = (prefs.data ?? DEFAULT_PREFERENCES).alert_sound.volume;
  const blocked = !muted && audio === 'blocked';
  const label = t('shell:alertSound.mute');
  return (
    <span className="alert-sound" data-testid="alert-sound">
      {blocked && (
        <button
          type="button"
          className="alert-sound__pill"
          onClick={() => {
            void unlockAudio(volume);
          }}
          data-testid="alert-sound-unlock"
        >
          {t('shell:alertSound.unlock')}
        </button>
      )}
      <button
        type="button"
        className="alert-sound__toggle"
        aria-pressed={muted}
        aria-label={label}
        title={muted ? t('shell:alertSound.mutedTitle') : t('shell:alertSound.onTitle')}
        onClick={() => {
          setMuted(!muted);
        }}
        data-testid="alert-sound-toggle"
        data-muted={muted ? '1' : '0'}
      >
        <SpeakerIcon muted={muted} />
      </button>
    </span>
  );
}
