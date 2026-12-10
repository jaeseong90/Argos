// SPDX-License-Identifier: Apache-2.0
//
// T-UI-372~373 and T-UI-368 the account card "Alert sound and desktop notifications" (docs/15
// §9.9a, ADR-0011 C-313): the stored settings in the form, the PUT of the edited settings, a
// refusal with its details, the test sound (its click unlocks the audio), the browser permission
// (allowed, blocked with guidance, not decided with an "Allow" button, unsupported) and the
// permission asked only from a click.
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { I18nextProvider } from 'react-i18next';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../../../test/apiStub';
import { DEFAULT_PREFERENCES, type UserPreferences } from '../../../api/preferences';
import { installDomStubs } from '../../../components/testing/dom';
import { createI18n } from '../../../i18n';

import { AlertSoundSettings } from './AlertSoundSettings';
import { AlarmPlayer } from './audio';
import { setAlarmPlayer } from './store';
import { FakeAudioContext, FakeNotification } from './testing/fakes';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-313' };
export const REQ_SEC = { type: 'req', description: 'SEC-129' };

const FIND = { timeout: 5000 };
const PATH = '/api/v1/auth/me/preferences';

let stub: ApiStub;
let stored: UserPreferences;

function renderCard() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={queryClient}>
      <I18nextProvider i18n={createI18n('en')}>
        <AlertSoundSettings />
      </I18nextProvider>
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  installDomStubs();
  FakeAudioContext.reset();
  FakeNotification.reset();
  setAlarmPlayer(new AlarmPlayer(() => new FakeAudioContext()));
  vi.stubGlobal('Notification', FakeNotification);
  vi.stubGlobal('isSecureContext', true);
  stub = installApiStub();
  stored = { ...DEFAULT_PREFERENCES, updated_at: null };
  stub.on(`GET ${PATH}`, () => envelope(stored));
  stub.on(`PUT ${PATH}`, (request) => {
    const body = request.body as Partial<UserPreferences>;
    stored = {
      alert_sound: { ...stored.alert_sound, ...body.alert_sound },
      desktop_notify: { ...stored.desktop_notify, ...body.desktop_notify },
      alert_scope: body.alert_scope ?? stored.alert_scope,
      network_device_views: stored.network_device_views,
      updated_at: '2026-12-08T01:00:00.000Z',
    };
    return envelope(stored);
  });
});

afterEach(() => {
  setAlarmPlayer(null);
  uninstallApiStub();
  vi.unstubAllGlobals();
});

describe('T-UI-372 settings form', () => {
  it('T-UI-372 shows the stored settings and saves the edited ones with one PUT', async () => {
    renderCard();
    const enabled = await screen.findByTestId('alert-sound-enabled', {}, FIND);
    expect(enabled).toHaveAttribute('aria-checked', 'false');
    expect(screen.getByTestId('alert-sound-volume')).toHaveValue('70');
    expect(screen.getByTestId('alert-sound-repeat-60')).toHaveAttribute('aria-checked', 'true');
    expect(screen.getByTestId('alert-sound-tab-note')).toHaveTextContent(
      'only while an Argos tab is open',
    );

    fireEvent.click(enabled);
    fireEvent.click(screen.getByTestId('alert-sound-severity-warn'));
    fireEvent.click(screen.getByTestId('alert-sound-repeat-300'));
    fireEvent.change(screen.getByTestId('alert-sound-volume'), { target: { value: '35' } });
    fireEvent.click(screen.getByTestId('alert-sound-resolved'));
    fireEvent.click(screen.getByTestId('alert-scope-mine'));
    fireEvent.click(screen.getByTestId('alert-sound-save'));

    await screen.findByTestId('alert-sound-saved', {}, FIND);
    const puts = stub.calls(`PUT ${PATH}`);
    expect(puts).toHaveLength(1);
    expect(puts[0]?.body).toEqual({
      alert_sound: {
        enabled: true,
        min_severity: 'warn',
        repeat_s: 300,
        volume: 35,
        resolved_chime: true,
      },
      desktop_notify: { enabled: false, min_severity: 'critical' },
      alert_scope: 'my_teams',
    });
  });

  it('T-UI-372 a refusal shows the server details; the test button plays at the chosen volume', async () => {
    stub.on(`PUT ${PATH}`, () =>
      errorBody(400, 'invalid_request', {
        details: [{ field: 'alert_sound.volume', reason: 'out_of_range' }],
      }),
    );
    renderCard();
    fireEvent.click(await screen.findByTestId('alert-sound-test', {}, FIND));
    await waitFor(() => {
      expect(FakeAudioContext.allOscillators()).toHaveLength(6);
    }, FIND);
    fireEvent.click(screen.getByTestId('alert-sound-save'));
    expect(await screen.findByTestId('alert-sound-error', {}, FIND)).toHaveTextContent(
      'alert_sound.volume: out_of_range',
    );
  });
});

describe('T-UI-373 permission state', () => {
  it.each([
    ['granted', 'allows notifications'],
    ['denied', 'site settings'],
    ['default', 'has not been asked'],
  ] as const)('T-UI-373 %s', async (permission, text) => {
    FakeNotification.permission = permission;
    renderCard();
    const state = await screen.findByTestId('alert-desktop-permission', {}, FIND);
    expect(state).toHaveAttribute('data-permission', permission);
    expect(state).toHaveTextContent(text);
    expect(screen.queryByTestId('alert-desktop-allow') !== null).toBe(permission === 'default');
  });

  it('T-UI-373 unsupported outside a secure context: the switch is disabled', async () => {
    vi.stubGlobal('isSecureContext', false);
    renderCard();
    const state = await screen.findByTestId('alert-desktop-permission', {}, FIND);
    expect(state).toHaveAttribute('data-permission', 'unsupported');
    expect(screen.getByTestId('alert-desktop-enabled')).toBeDisabled();
  });
});

describe('T-UI-368 permission only from a click', () => {
  it('T-UI-368 rendering asks nothing; the Allow button asks', async () => {
    renderCard();
    const allow = await screen.findByTestId('alert-desktop-allow', {}, FIND);
    expect(FakeNotification.requests).toBe(0);
    fireEvent.click(allow);
    await waitFor(() => {
      expect(screen.getByTestId('alert-desktop-permission')).toHaveAttribute(
        'data-permission',
        'granted',
      );
    }, FIND);
    expect(FakeNotification.requests).toBe(1);
  });

  it('T-UI-368 switching desktop notifications on asks once; a refusal shows as blocked', async () => {
    FakeNotification.answer = 'denied';
    renderCard();
    const enabled = await screen.findByTestId('alert-desktop-enabled', {}, FIND);
    expect(FakeNotification.requests).toBe(0);
    fireEvent.click(enabled);
    await waitFor(() => {
      expect(screen.getByTestId('alert-desktop-permission')).toHaveAttribute(
        'data-permission',
        'denied',
      );
    }, FIND);
    expect(FakeNotification.requests).toBe(1);
  });
});
