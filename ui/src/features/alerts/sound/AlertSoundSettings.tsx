// SPDX-License-Identifier: Apache-2.0
//
// "Alert sound and desktop notifications" of the account page (docs/15 §9.9a, ADR-0011 C-313,
// C-314; docs/14 §4.1): the user's own settings, saved with PUT /auth/me/preferences.
//
//   Sound      on/off, lowest severity, repeat of an unacknowledged critical alert (off, 30 s,
//              1 min, 5 min), volume with a test button (its click also unlocks the browser's
//              audio), resolved chime.
//   Desktop    on/off, the browser's permission (allowed, blocked with how to change it, not
//              decided with an "Allow" button: the permission is asked only from that click or the
//              switch, never on page load), lowest severity.
//   Scope      every application the user may see, or only its teams' applications.
//
// Both work only while an Argos tab is open (no service worker, no push service, no sound file).
// The device mute of the top bar is separate and not shown here.
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';

import { isApiError } from '../../../api/errors';
import {
  DEFAULT_PREFERENCES,
  preferencesKeys,
  putPreferences,
  REPEAT_SECONDS,
  usePreferences,
  type AlertScope,
  type PreferenceSeverity,
  type RepeatSeconds,
  type UserPreferences,
} from '../../../api/preferences';
import { Card } from '../../../components/Card';
import { LoadingState } from '../../../components/LoadingState';
import { Segmented } from '../../../components/Segmented';
import { Switch } from '../../../components/Switch';

import { desktopPermission, requestDesktopPermission, type DesktopPermission } from './desktop';
import { alarmPlayer, useAlertSoundStore } from './store';

import './sound.css';

/**
 * The editable settings (the response without updated_at and without the saved network views,
 * which the network device list keeps: a save here must not replace them).
 */
export type PreferencesDraft = Omit<UserPreferences, 'updated_at' | 'network_device_views'>;

function draftOf(prefs: UserPreferences): PreferencesDraft {
  return {
    alert_sound: { ...prefs.alert_sound },
    desktop_notify: { ...prefs.desktop_notify },
    alert_scope: prefs.alert_scope,
  };
}

/** Whether `value` is one of the repeat intervals. */
function isRepeat(value: number): value is RepeatSeconds {
  return (REPEAT_SECONDS as readonly number[]).includes(value);
}

const PERMISSION_KEYS = {
  granted: 'auth:account.alertSound.permission.granted',
  denied: 'auth:account.alertSound.permission.denied',
  default: 'auth:account.alertSound.permission.default',
  unsupported: 'auth:account.alertSound.permission.unsupported',
} as const;

const REPEAT_KEYS = {
  0: 'auth:account.alertSound.repeat.off',
  30: 'auth:account.alertSound.repeat.s30',
  60: 'auth:account.alertSound.repeat.s60',
  300: 'auth:account.alertSound.repeat.s300',
} as const;

export function AlertSoundSettings() {
  const { t } = useTranslation(['common', 'auth']);
  const queryClient = useQueryClient();
  const stored = usePreferences();
  const [draft, setDraft] = useState<PreferencesDraft | null>(null);
  const [seen, setSeen] = useState<UserPreferences | undefined>(undefined);
  const [permission, setPermission] = useState<DesktopPermission>(desktopPermission);
  const [saved, setSaved] = useState(false);
  const blocked = useAlertSoundStore((s) => s.audio === 'blocked');

  // The form starts from the stored settings and again whenever they change (no effect).
  if (stored.data !== undefined && stored.data !== seen) {
    setSeen(stored.data);
    setDraft(draftOf(stored.data));
  }

  const save = useMutation({
    mutationFn: (body: PreferencesDraft) => putPreferences(body),
    onSuccess: (result) => {
      queryClient.setQueryData(preferencesKeys.mine(), result);
      setSaved(true);
    },
  });

  if (draft === null) {
    if (stored.isError) {
      // Not loaded (an older server without the API, or an error): the defaults are editable.
      setDraft(draftOf(DEFAULT_PREFERENCES));
    }
    return (
      <Card
        id="account-alert-sound"
        className="account-card"
        title={t('auth:account.alertSound.title')}
      >
        <LoadingState variant="block" data-testid="alert-sound-settings-loading" />
      </Card>
    );
  }

  const change = (next: PreferencesDraft): void => {
    setDraft(next);
    setSaved(false);
    save.reset();
  };
  const sound = draft.alert_sound;
  const desktop = draft.desktop_notify;

  const askPermission = async (): Promise<DesktopPermission> => {
    // Only from this click (T-UI-368): never on load.
    const result = await requestDesktopPermission();
    setPermission(result);
    return result;
  };

  const test = (): void => {
    const player = alarmPlayer();
    // The click is a gesture: start the context first, then play at the chosen volume.
    void player.resume().then(() => {
      useAlertSoundStore.getState().setAudio(player.state());
      player.play('critical', sound.volume);
    });
  };

  const severityOptions = (testId: string) =>
    (['warn', 'critical'] as const).map((value) => ({
      value,
      label:
        value === 'warn'
          ? t('auth:account.alertSound.severity.warn')
          : t('auth:account.alertSound.severity.critical'),
      'data-testid': `${testId}-${value}`,
    }));

  const failure = save.error;
  const failureDetails =
    isApiError(failure) && failure.details.length > 0
      ? failure.details.map((d) => `${d.field ?? ''}: ${d.reason}`).join(', ')
      : null;

  return (
    <Card
      id="account-alert-sound"
      className="account-card account-card--alert-sound"
      title={t('auth:account.alertSound.title')}
      description={t('auth:account.alertSound.description')}
    >
      <form
        className="alert-sound-settings"
        onSubmit={(event) => {
          event.preventDefault();
          save.mutate(draft);
        }}
        noValidate
        data-testid="alert-sound-settings"
      >
        <section className="account-preference" aria-labelledby="alert-sound-title">
          <div className="account-preference__text">
            <h3 id="alert-sound-title" className="account-preference__title">
              {t('auth:account.alertSound.soundTitle')}
            </h3>
            <p className="account-preference__hint">{t('auth:account.alertSound.soundHint')}</p>
          </div>
          <Switch
            checked={sound.enabled}
            onChange={(enabled) => {
              change({ ...draft, alert_sound: { ...sound, enabled } });
            }}
            label={t('auth:account.alertSound.soundEnabled')}
            data-testid="alert-sound-enabled"
          />
          <div className="alert-sound-settings__row">
            <span className="alert-sound-settings__label">
              {t('auth:account.alertSound.minSeverity')}
            </span>
            <Segmented<PreferenceSeverity>
              ariaLabel={t('auth:account.alertSound.minSeverity')}
              value={sound.min_severity}
              options={severityOptions('alert-sound-severity')}
              onChange={(min_severity) => {
                change({ ...draft, alert_sound: { ...sound, min_severity } });
              }}
              dense
            />
          </div>
          <div className="alert-sound-settings__row">
            <span className="alert-sound-settings__label">
              {t('auth:account.alertSound.repeatLabel')}
            </span>
            <Segmented<string>
              ariaLabel={t('auth:account.alertSound.repeatLabel')}
              value={String(sound.repeat_s)}
              options={REPEAT_SECONDS.map((value) => ({
                value: String(value),
                label: t(REPEAT_KEYS[value]),
                'data-testid': `alert-sound-repeat-${String(value)}`,
              }))}
              onChange={(value) => {
                const repeat = Number(value);
                if (isRepeat(repeat)) {
                  change({ ...draft, alert_sound: { ...sound, repeat_s: repeat } });
                }
              }}
              dense
            />
          </div>
          <div className="alert-sound-settings__row">
            <label className="alert-sound-settings__label" htmlFor="alert-sound-volume">
              {t('auth:account.alertSound.volume')}
            </label>
            <input
              id="alert-sound-volume"
              type="range"
              min={0}
              max={100}
              step={5}
              value={sound.volume}
              onChange={(event) => {
                const volume = Math.min(100, Math.max(0, Math.round(Number(event.target.value))));
                change({ ...draft, alert_sound: { ...sound, volume } });
              }}
              data-testid="alert-sound-volume"
            />
            <output htmlFor="alert-sound-volume" className="alert-sound-settings__value">
              {sound.volume}
            </output>
            <button
              type="button"
              className="auth-form__secondary"
              onClick={test}
              data-testid="alert-sound-test"
            >
              {t('auth:account.alertSound.test')}
            </button>
          </div>
          {blocked && (
            <p className="account-preference__hint" data-testid="alert-sound-settings-blocked">
              {t('auth:account.alertSound.blocked')}
            </p>
          )}
          <Switch
            checked={sound.resolved_chime}
            onChange={(resolved_chime) => {
              change({ ...draft, alert_sound: { ...sound, resolved_chime } });
            }}
            label={t('auth:account.alertSound.resolvedChime')}
            data-testid="alert-sound-resolved"
          />
        </section>

        <section className="account-preference" aria-labelledby="alert-desktop-title">
          <div className="account-preference__text">
            <h3 id="alert-desktop-title" className="account-preference__title">
              {t('auth:account.alertSound.desktopTitle')}
            </h3>
            <p className="account-preference__hint">{t('auth:account.alertSound.desktopHint')}</p>
          </div>
          <Switch
            checked={desktop.enabled}
            disabled={permission === 'unsupported'}
            onChange={(enabled) => {
              change({ ...draft, desktop_notify: { ...desktop, enabled } });
              if (enabled && permission === 'default') {
                void askPermission();
              }
            }}
            label={t('auth:account.alertSound.desktopEnabled')}
            data-testid="alert-desktop-enabled"
          />
          <p
            className="alert-sound-settings__permission"
            data-testid="alert-desktop-permission"
            data-permission={permission}
          >
            {t(PERMISSION_KEYS[permission])}
            {permission === 'default' && (
              <button
                type="button"
                className="auth-form__secondary"
                onClick={() => {
                  void askPermission();
                }}
                data-testid="alert-desktop-allow"
              >
                {t('auth:account.alertSound.allow')}
              </button>
            )}
          </p>
          <div className="alert-sound-settings__row">
            <span className="alert-sound-settings__label">
              {t('auth:account.alertSound.minSeverity')}
            </span>
            <Segmented<PreferenceSeverity>
              ariaLabel={t('auth:account.alertSound.desktopMinSeverity')}
              value={desktop.min_severity}
              options={severityOptions('alert-desktop-severity')}
              onChange={(min_severity) => {
                change({ ...draft, desktop_notify: { ...desktop, min_severity } });
              }}
              dense
            />
          </div>
        </section>

        <section className="account-preference" aria-labelledby="alert-scope-title">
          <div className="account-preference__text">
            <h3 id="alert-scope-title" className="account-preference__title">
              {t('auth:account.alertSound.scopeTitle')}
            </h3>
            <p className="account-preference__hint">{t('auth:account.alertSound.scopeHint')}</p>
          </div>
          <Segmented<AlertScope>
            ariaLabel={t('auth:account.alertSound.scopeTitle')}
            value={draft.alert_scope}
            options={[
              {
                value: 'all_visible',
                label: t('auth:account.alertSound.scope.all'),
                'data-testid': 'alert-scope-all',
              },
              {
                value: 'my_teams',
                label: t('auth:account.alertSound.scope.mine'),
                'data-testid': 'alert-scope-mine',
              },
            ]}
            onChange={(alert_scope) => {
              change({ ...draft, alert_scope });
            }}
            dense
          />
        </section>

        <p className="auth-form__hint" data-testid="alert-sound-tab-note">
          {t('auth:account.alertSound.tabNote')}
        </p>
        {save.isError && (
          <p className="auth-form__error" role="alert" data-testid="alert-sound-error">
            {failureDetails === null
              ? t('auth:account.alertSound.saveFailed')
              : t('auth:account.alertSound.saveRefused', { details: failureDetails })}
          </p>
        )}
        {saved && (
          <p className="auth-form__success" role="status" data-testid="alert-sound-saved">
            {t('auth:account.alertSound.saved')}
          </p>
        )}
        <button
          type="submit"
          className="auth-form__submit"
          disabled={save.isPending}
          data-testid="alert-sound-save"
        >
          {save.isPending ? t('auth:account.alertSound.saving') : t('auth:account.alertSound.save')}
        </button>
      </form>
    </Card>
  );
}
