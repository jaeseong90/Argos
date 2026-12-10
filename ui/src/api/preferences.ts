// SPDX-License-Identifier: Apache-2.0
//
// The signed-in user's alert sound and desktop notification settings (docs/14 §4.1
// `GET·PUT /auth/me/preferences`, ADR-0011 C-313, C-314; 16 §8.9): switches, severities, a repeat
// interval, a volume and a scope; no secret and nothing collected. The server only stores them;
// the browser decides sounds and notifications (features/alerts/sound). Through the generated
// client only (03 §3.3).
import { useQuery } from '@tanstack/react-query';

import { api, unwrap, type EnvelopeOf } from './client';
import type { components } from './generated/schema';

export type UserPreferences = components['schemas']['UserPreferences'];
export type UserPreferencesRequest = components['schemas']['UserPreferencesRequest'];
export type AlertSoundPreferences = components['schemas']['AlertSoundPreferences'];
export type DesktopNotifyPreferences = components['schemas']['DesktopNotifyPreferences'];
export type PreferenceSeverity = AlertSoundPreferences['min_severity'];
export type AlertScope = UserPreferences['alert_scope'];

/** The repeat intervals of an unacknowledged critical alert, seconds (0: none; C-314). */
export const REPEAT_SECONDS = [0, 30, 60, 300] as const;
export type RepeatSeconds = (typeof REPEAT_SECONDS)[number];

/** The settings of a user that never saved any (docs/14 §4.1), also while they load or fail. */
export const DEFAULT_PREFERENCES: UserPreferences = {
  alert_sound: {
    enabled: false,
    min_severity: 'critical',
    repeat_s: 60,
    volume: 70,
    resolved_chime: false,
  },
  desktop_notify: { enabled: false, min_severity: 'critical' },
  alert_scope: 'all_visible',
  network_device_views: [],
  updated_at: null,
};

export const preferencesKeys = {
  mine: () => ['auth', 'preferences'] as const,
} as const;

/** `GET /auth/me/preferences`. */
export async function getPreferences(): Promise<UserPreferences> {
  const result = await unwrap<EnvelopeOf<'/api/v1/auth/me/preferences', 'get'>>(
    api().client.GET('/api/v1/auth/me/preferences'),
  );
  return result.data;
}

/** `PUT /auth/me/preferences`: the keys given replace the stored ones; answers the result. */
export async function putPreferences(body: UserPreferencesRequest): Promise<UserPreferences> {
  const result = await unwrap<EnvelopeOf<'/api/v1/auth/me/preferences', 'put'>>(
    api().client.PUT('/api/v1/auth/me/preferences', { body }),
  );
  return result.data;
}

/** The active alert rows the sound repeat reads (docs/14 §4.13 `AlertEventItem`). */
export type ActiveAlertRow = components['schemas']['AlertEventItem'];

/**
 * The FIRING (not acknowledged) critical alerts of every application the caller may see
 * (`GET /overview/alerts?state=FIRING&severity=critical`): what the repeat of C-314 and the kiosk
 * badge count.
 */
export async function listCriticalFiring(): Promise<readonly ActiveAlertRow[]> {
  const result = await unwrap<EnvelopeOf<'/api/v1/overview/alerts', 'get'>>(
    api().client.GET('/api/v1/overview/alerts', {
      params: { query: { state: 'FIRING', severity: 'critical' } },
    }),
  );
  return result.data;
}

/** The caller's settings (cached for a minute; the account card refreshes it after a save). */
export function usePreferences() {
  return useQuery({
    queryKey: preferencesKeys.mine(),
    queryFn: getPreferences,
    staleTime: 60_000,
    retry: false,
  });
}
