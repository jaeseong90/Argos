// SPDX-License-Identifier: Apache-2.0
//
// The alert sound controller on a page (docs/15 §3.2, §3.4, §9.9a; ADR-0011 C-313, C-314) with a
// fake `alert` topic, a recording AudioContext and Notification, and the API stub:
//   T-UI-362 the repeat of unacknowledged critical alerts every repeat_s, stopped by the ACK
//   T-UI-363 a blocked AudioContext: the top bar pill, its click resumes and plays what waited once
//   T-UI-364 the device mute (`argos.ui.alertMute`): no sound, desktop notification unaffected
//   T-UI-368 no permission request from the page; T-UI-369~371 the notification of a push (title,
//   body, tag, interaction, the click's deep link, text only) and the assertive line as text
//   T-UI-375 the kiosk repeats with `alert_sound=on` over the user's setting
//   T-UI-393 the top bar's speaker button (shown with the sound on, aria-pressed)
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import { I18nextProvider } from 'react-i18next';
import { MemoryRouter, useLocation } from 'react-router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../../../test/apiStub';
import { DEFAULT_PREFERENCES, type UserPreferences } from '../../../api/preferences';
import { installDomStubs } from '../../../components/testing/dom';
import { findInjectedMarkup, XSS_PAYLOADS } from '../../../components/testing/xssPayloads';
import { createI18n } from '../../../i18n';
import type { Topic, TopicParams } from '../../../realtime/frames';
import { setWsManager } from '../../../realtime/hooks';
import type { TopicHandlers, WsManager } from '../../../realtime/WsManager';

import { AlertSoundController } from './AlertSoundController';
import { AlarmPlayer } from './audio';
import { plainText } from './desktop';
import { KioskSoundBadge } from './KioskSoundBadge';
import { AlertSoundButton } from './SoundButton';
import { setAlarmPlayer, useAlertSoundStore } from './store';
import { alertPushData, FakeAudioContext, FakeNotification } from './testing/fakes';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-313' };
export const REQ_KIOSK = { type: 'req', description: 'C-314' };
export const REQ_SEC = { type: 'req', description: 'SEC-129' };

const FIND = { timeout: 5000 };
const PREFS_PATH = '/api/v1/auth/me/preferences';
const ACTIVE_PATH = '/api/v1/overview/alerts';

/** A fake page-wide WebSocket manager: records subscriptions, delivers pushes. */
class FakeWs {
  readonly subscriptions: { topic: Topic; params: TopicParams; handlers: TopicHandlers }[] = [];

  subscribe(topic: Topic, params: TopicParams, handlers: TopicHandlers): () => void {
    const entry = { topic, params, handlers };
    this.subscriptions.push(entry);
    return () => {
      const i = this.subscriptions.indexOf(entry);
      if (i >= 0) {
        this.subscriptions.splice(i, 1);
      }
    };
  }

  dispose(): void {
    this.subscriptions.length = 0;
  }

  push(topic: Topic, data: Record<string, unknown>): void {
    for (const s of [...this.subscriptions]) {
      if (s.topic === topic) {
        s.handlers.onData({ op: 'push', id: 's1', topic, t: '2026-12-08T00:00:00Z', data });
      }
    }
  }
}

let stub: ApiStub;
let ws: FakeWs;
let prefs: UserPreferences;
let active: unknown[];

function preferences(
  sound: Partial<UserPreferences['alert_sound']> = {},
  desktop: Partial<UserPreferences['desktop_notify']> = {},
): UserPreferences {
  return {
    ...DEFAULT_PREFERENCES,
    alert_sound: { ...DEFAULT_PREFERENCES.alert_sound, ...sound },
    desktop_notify: { ...DEFAULT_PREFERENCES.desktop_notify, ...desktop },
    updated_at: '2026-12-08T00:00:00.000Z',
  };
}

function activeRow(id: string, state: 'FIRING' | 'ACKED' = 'FIRING') {
  return {
    event_id: id,
    ts: '2026-12-08T00:00:00.000Z',
    app: { id: 3, name: 'shop' },
    env: 'prod',
    target: { type: 'instance', id: '12', name: 'host-a:8080' },
    rule: { id: 'r-1', name: 'Error rate high', metric: 'error_rate', unit: 'ratio' },
    severity: 'critical',
    state,
    value: 0.12,
    threshold: 0.05,
    duration_s: 60,
    acked_by: null,
    acked_at: null,
    note: null,
    deeplink: '/apps/3/dashboard',
    ack_expires_at: null,
    held_by_maintenance: null,
    group: null,
  };
}

function LocationProbe() {
  const location = useLocation();
  return <span data-testid="location">{`${location.pathname}${location.search}`}</span>;
}

function renderPage(children: ReactNode) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={queryClient}>
      <I18nextProvider i18n={createI18n('en')}>
        <MemoryRouter initialEntries={['/overview']}>
          {children}
          <LocationProbe />
        </MemoryRouter>
      </I18nextProvider>
    </QueryClientProvider>,
  );
}

function oscillators(): number {
  return FakeAudioContext.allOscillators().length;
}

async function subscribed(): Promise<void> {
  await waitFor(() => {
    expect(ws.subscriptions.some((s) => s.topic === 'alert')).toBe(true);
  }, FIND);
}

beforeEach(() => {
  installDomStubs();
  localStorage.clear();
  FakeAudioContext.reset();
  FakeNotification.reset();
  setAlarmPlayer(new AlarmPlayer(() => new FakeAudioContext()));
  vi.stubGlobal('Notification', FakeNotification);
  vi.stubGlobal('isSecureContext', true);
  useAlertSoundStore.setState({
    enabled: false,
    muted: false,
    audio: 'unavailable',
    pending: null,
    unackedCritical: 0,
    announcement: null,
  });
  ws = new FakeWs();
  setWsManager(ws as unknown as WsManager);
  stub = installApiStub();
  prefs = preferences({ enabled: true });
  active = [];
  stub.on(`GET ${PREFS_PATH}`, () => envelope(prefs));
  stub.on(`GET ${ACTIVE_PATH}`, () => envelope(active));
  stub.on('GET /api/v1/teams', () => envelope([]));
});

afterEach(() => {
  setWsManager(null);
  setAlarmPlayer(null);
  uninstallApiStub();
  vi.unstubAllGlobals();
  vi.useRealTimers();
  localStorage.clear();
});

describe('T-UI-362 repeat of unacknowledged critical alerts (C-314)', () => {
  it('T-UI-362 repeats every repeat_s while one is unacknowledged and stops after the ACK', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'Date'] });
    prefs = preferences({ enabled: true, repeat_s: 30 });
    active = [activeRow('e-1')];
    // The kiosk badge shows the store's count in the DOM (waitFor watches DOM changes while the
    // intervals are fake).
    renderPage(
      <>
        <AlertSoundController kiosk={false} />
        <KioskSoundBadge />
      </>,
    );
    const count = screen.getByTestId('kiosk-sound-count');
    await waitFor(() => {
      expect(count).toHaveAttribute('data-count', '1');
    }, FIND);
    act(() => {
      vi.advanceTimersByTime(29_000);
    });
    expect(oscillators()).toBe(0);
    act(() => {
      vi.advanceTimersByTime(2_000);
    });
    expect(oscillators()).toBe(6);
    act(() => {
      vi.advanceTimersByTime(30_000);
    });
    expect(oscillators()).toBe(12);
    // ACK: the push refreshes the list, which no longer has a FIRING critical alert.
    active = [activeRow('e-1', 'ACKED')];
    await subscribed();
    act(() => {
      ws.push(
        'alert',
        alertPushData({ event_id: 'e-ack', state: 'ACKED', reason: 'acked', from_state: 'FIRING' }),
      );
    });
    await waitFor(() => {
      expect(count).toHaveAttribute('data-count', '0');
    }, FIND);
    act(() => {
      vi.advanceTimersByTime(120_000);
    });
    expect(oscillators()).toBe(12);
  });

  it('T-UI-362 repeat_s 0 never repeats (no list is read); a held alert does not count', async () => {
    prefs = preferences({ enabled: true, repeat_s: 0 });
    active = [activeRow('e-1')];
    const view = renderPage(<AlertSoundController kiosk={false} />);
    await subscribed();
    expect(oscillators()).toBe(0);
    expect(stub.calls(`GET ${ACTIVE_PATH}`)).toHaveLength(0);
    expect(useAlertSoundStore.getState().unackedCritical).toBe(0);
    view.unmount();

    prefs = preferences({ enabled: true, repeat_s: 30 });
    active = [{ ...activeRow('e-2'), held_by_maintenance: { id: 'm-1', name: 'Release' } }];
    renderPage(<AlertSoundController kiosk={false} />);
    await waitFor(() => {
      expect(stub.calls(`GET ${ACTIVE_PATH}`).length).toBeGreaterThan(0);
    }, FIND);
    // Held by maintenance: not unacknowledged in the sense of the repeat, so no timer runs.
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(useAlertSoundStore.getState().unackedCritical).toBe(0);
    expect(oscillators()).toBe(0);
  });
});

describe('T-UI-363 autoplay block (docs/15 §3.2 pill)', () => {
  it('T-UI-363 a blocked sound shows the pill; its click resumes and plays the sound once', async () => {
    FakeAudioContext.initialState = 'suspended';
    renderPage(
      <>
        <AlertSoundController kiosk={false} />
        <AlertSoundButton />
      </>,
    );
    await subscribed();
    expect(await screen.findByTestId('alert-sound-unlock', {}, FIND)).toHaveTextContent(
      'Click to enable sound',
    );
    act(() => {
      ws.push('alert', alertPushData());
    });
    expect(oscillators()).toBe(0);
    expect(useAlertSoundStore.getState().pending).toBe('critical');

    fireEvent.click(screen.getByTestId('alert-sound-unlock'));
    await waitFor(() => {
      expect(oscillators()).toBe(6);
    }, FIND);
    expect(useAlertSoundStore.getState().pending).toBeNull();
    await waitFor(() => {
      expect(screen.queryByTestId('alert-sound-unlock')).toBeNull();
    }, FIND);
    // Played once only.
    expect(oscillators()).toBe(6);
  });

  it('T-UI-363 any gesture on the page unlocks the context', async () => {
    FakeAudioContext.initialState = 'suspended';
    renderPage(<AlertSoundController kiosk={false} />);
    await subscribed();
    act(() => {
      ws.push('alert', alertPushData());
    });
    fireEvent.pointerDown(document.body);
    await waitFor(() => {
      expect(oscillators()).toBe(6);
    }, FIND);
  });
});

describe('T-UI-364 device mute', () => {
  it('T-UI-364 the speaker button mutes this device only: no sound, notifications unaffected', async () => {
    FakeNotification.permission = 'granted';
    prefs = preferences({ enabled: true }, { enabled: true });
    renderPage(
      <>
        <AlertSoundController kiosk={false} />
        <AlertSoundButton />
      </>,
    );
    const toggle = await screen.findByTestId('alert-sound-toggle', {}, FIND);
    expect(toggle).toHaveAttribute('aria-pressed', 'false');
    expect(toggle).toHaveAccessibleName('Mute alert sound on this device');
    fireEvent.click(toggle);
    expect(toggle).toHaveAttribute('aria-pressed', 'true');
    expect(localStorage.getItem('argos.ui.alertMute')).toBe('1');
    await subscribed();
    act(() => {
      ws.push('alert', alertPushData());
    });
    expect(oscillators()).toBe(0);
    expect(FakeNotification.shown).toHaveLength(1);

    fireEvent.click(toggle);
    expect(localStorage.getItem('argos.ui.alertMute')).toBeNull();
    act(() => {
      ws.push('alert', alertPushData({ event_id: 'e-2' }));
    });
    expect(oscillators()).toBe(6);
  });

  it("T-UI-393 the speaker button is not shown while the user's sound is off", async () => {
    prefs = preferences({ enabled: false });
    renderPage(
      <>
        <AlertSoundController kiosk={false} />
        <AlertSoundButton />
      </>,
    );
    await waitFor(() => {
      expect(stub.calls(`GET ${PREFS_PATH}`).length).toBeGreaterThan(0);
    }, FIND);
    expect(screen.queryByTestId('alert-sound-toggle')).toBeNull();
    // Nothing subscribes while sound and desktop notifications are off.
    expect(ws.subscriptions).toHaveLength(0);
  });
});

describe('T-UI-369~371 desktop notification of a push', () => {
  it('T-UI-368 the page never asks for the permission; T-UI-369 title, body, tag and interaction', async () => {
    prefs = preferences({ enabled: false }, { enabled: true, min_severity: 'warn' });
    renderPage(<AlertSoundController kiosk={false} />);
    await subscribed();
    expect(FakeNotification.requests).toBe(0);
    act(() => {
      ws.push('alert', alertPushData());
    });
    // Not allowed yet: nothing is shown and nothing is asked.
    expect(FakeNotification.shown).toHaveLength(0);
    expect(FakeNotification.requests).toBe(0);

    FakeNotification.permission = 'granted';
    act(() => {
      ws.push('alert', alertPushData({ event_id: 'e-critical' }));
      ws.push(
        'alert',
        alertPushData({ event_id: 'e-warn', severity: 'warn', app: { id: 4, name: 'billing' } }),
      );
      ws.push(
        'alert',
        alertPushData({
          event_id: 'e-held',
          held_by_maintenance: { id: 'm-1', name: 'Release' },
        }),
      );
    });
    expect(FakeNotification.shown.map((n) => n.options?.tag)).toEqual(['e-critical', 'e-warn']);
    const [critical, warn] = FakeNotification.shown;
    expect(critical?.title).toBe('Critical · shop (prod)');
    expect(critical?.options?.body).toBe('Error rate high: 12% (threshold 5%)');
    expect(critical?.options?.requireInteraction).toBe(true);
    expect(warn?.title).toBe('Warning · billing (prod)');
    expect(warn?.options?.requireInteraction).toBe(false);
    // Sound is off: nothing played.
    expect(oscillators()).toBe(0);
  });

  it('T-UI-370 a click opens the alert', async () => {
    FakeNotification.permission = 'granted';
    vi.stubGlobal('focus', vi.fn());
    prefs = preferences({ enabled: false }, { enabled: true });
    renderPage(<AlertSoundController kiosk={false} />);
    await subscribed();
    act(() => {
      ws.push('alert', alertPushData({ event_id: '01935a2b-7c00-7000-8000-00000000000a' }));
    });
    act(() => {
      FakeNotification.shown[0]?.instance.click();
    });
    expect(screen.getByTestId('location')).toHaveTextContent(
      '/alerts?alert=01935a2b-7c00-7000-8000-00000000000a',
    );
  });

  it('T-UI-371 a hostile rule name stays text in the notification and the assertive line', async () => {
    FakeNotification.permission = 'granted';
    prefs = preferences({ enabled: true }, { enabled: true });
    renderPage(<AlertSoundController kiosk={false} />);
    await subscribed();
    const live = screen.getByTestId('alert-sound-live');
    expect(live).toHaveAttribute('aria-live', 'assertive');
    for (const [i, payload] of XSS_PAYLOADS.entries()) {
      act(() => {
        ws.push(
          'alert',
          alertPushData({
            event_id: `e-${String(i)}`,
            rule: { id: 'r-x', name: payload, metric: 'error_rate', unit: 'ratio' },
            app: { id: 3, name: payload },
          }),
        );
      });
      expect(findInjectedMarkup(document.body)).toEqual([]);
      expect(live.textContent).toContain('Critical alert:');
      const shown = FakeNotification.shown[i];
      expect(shown?.title).toContain('Critical · ');
      // The body is the rule name as plain text (controls as spaces), nothing removed as markup.
      expect(shown?.options?.body).toBe(plainText(`${payload}: 12% (threshold 5%)`));
    }
    expect((globalThis as unknown as { __xss?: unknown }).__xss, 'no payload ran').toBeUndefined();
  });
});

describe('T-UI-375 kiosk', () => {
  it('T-UI-375 alert_sound=on turns the sound on in the kiosk and repeats unacknowledged critical alerts', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'Date'] });
    prefs = preferences({ enabled: false, repeat_s: 60 });
    active = [activeRow('e-1'), activeRow('e-2')];
    renderPage(
      <>
        <AlertSoundController kiosk urlSound="on" />
        <KioskSoundBadge />
      </>,
    );
    const badge = await screen.findByTestId('kiosk-sound', {}, FIND);
    await waitFor(() => {
      expect(screen.getByTestId('kiosk-sound-count')).toHaveAttribute('data-count', '2');
    }, FIND);
    expect(badge).toHaveAttribute('data-state', 'on');
    expect(screen.getByTestId('kiosk-sound-count')).toHaveTextContent('2 unacknowledged critical');
    act(() => {
      vi.advanceTimersByTime(61_000);
    });
    expect(oscillators()).toBe(6);
  });

  it('T-UI-375 alert_sound=off keeps the kiosk silent; the kiosk counts and announces anyway', async () => {
    prefs = preferences({ enabled: true });
    active = [activeRow('e-1')];
    renderPage(
      <>
        <AlertSoundController kiosk urlSound="off" />
        <KioskSoundBadge />
      </>,
    );
    await subscribed();
    await waitFor(() => {
      expect(screen.getByTestId('kiosk-sound-count')).toHaveAttribute('data-count', '1');
    }, FIND);
    expect(screen.getByTestId('kiosk-sound')).toHaveAttribute('data-state', 'off');
    act(() => {
      ws.push('alert', alertPushData());
    });
    expect(oscillators()).toBe(0);
    expect(screen.getByTestId('alert-sound-live')).toHaveTextContent(
      'Critical alert: Error rate high',
    );
  });
});
