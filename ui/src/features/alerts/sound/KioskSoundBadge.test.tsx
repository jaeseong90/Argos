// SPDX-License-Identifier: Apache-2.0
//
// T-UI-374 the kiosk badge's sound part (docs/15 §3.4, ADR-0011 C-314): three states (on, off,
// blocked with a tap to resume), the count of unacknowledged critical alerts, one colour inversion
// per announced alert and none with prefers-reduced-motion.
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { I18nextProvider } from 'react-i18next';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { installApiStub, uninstallApiStub } from '../../../../test/apiStub';
import { untrusted } from '../../../api/untrusted';
import { installDomStubs } from '../../../components/testing/dom';
import { createI18n } from '../../../i18n';

import { AlarmPlayer } from './audio';
import { FLASH_MS, KioskSoundBadge, kioskSoundState } from './KioskSoundBadge';
import { setAlarmPlayer, useAlertSoundStore } from './store';
import { FakeAudioContext } from './testing/fakes';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-314' };
export const REQ_KIOSK = { type: 'req', description: 'F-U21' };

function renderBadge() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={queryClient}>
      <I18nextProvider i18n={createI18n('en')}>
        <KioskSoundBadge />
      </I18nextProvider>
    </QueryClientProvider>,
  );
}

function reducedMotion(reduce: boolean): void {
  vi.stubGlobal('matchMedia', (query: string) => ({
    matches: reduce && query.includes('prefers-reduced-motion'),
    media: query,
    onchange: null,
    addListener: () => undefined,
    removeListener: () => undefined,
    addEventListener: () => undefined,
    removeEventListener: () => undefined,
    dispatchEvent: () => false,
  }));
}

beforeEach(() => {
  installDomStubs();
  installApiStub();
  FakeAudioContext.reset();
  setAlarmPlayer(new AlarmPlayer(() => new FakeAudioContext()));
  reducedMotion(false);
  useAlertSoundStore.setState({
    enabled: true,
    muted: false,
    audio: 'running',
    pending: null,
    unackedCritical: 0,
    announcement: null,
  });
});

afterEach(() => {
  setAlarmPlayer(null);
  uninstallApiStub();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

describe('T-UI-374 kiosk sound badge (docs/15 §3.4)', () => {
  it('T-UI-374 the state in three words', () => {
    expect(kioskSoundState(true, false, 'running')).toBe('on');
    expect(kioskSoundState(true, false, 'blocked')).toBe('blocked');
    expect(kioskSoundState(false, false, 'running')).toBe('off');
    expect(kioskSoundState(true, true, 'blocked')).toBe('off');
    renderBadge();
    const badge = screen.getByTestId('kiosk-sound');
    expect(badge).toHaveAttribute('data-state', 'on');
    expect(badge).toHaveTextContent('Sound on');
    act(() => {
      useAlertSoundStore.setState({ enabled: false });
    });
    expect(badge).toHaveAttribute('data-state', 'off');
    expect(badge).toHaveTextContent('Sound off');
    act(() => {
      useAlertSoundStore.setState({ enabled: true, audio: 'blocked' });
    });
    expect(badge).toHaveAttribute('data-state', 'blocked');
    expect(badge).toHaveTextContent('Sound blocked, tap the screen');
  });

  it('T-UI-374 a tap on the blocked badge resumes the audio and plays what waited', async () => {
    FakeAudioContext.initialState = 'suspended';
    const player = new AlarmPlayer(() => new FakeAudioContext());
    setAlarmPlayer(player);
    player.prepare();
    useAlertSoundStore.setState({ audio: 'blocked', pending: 'repeat' });
    renderBadge();
    fireEvent.click(screen.getByTestId('kiosk-sound-unlock'));
    await waitFor(() => {
      expect(screen.getByTestId('kiosk-sound')).toHaveAttribute('data-state', 'on');
    });
    expect(FakeAudioContext.allOscillators()).toHaveLength(6);
  });

  it('T-UI-374 the unacknowledged critical count', () => {
    renderBadge();
    const count = screen.getByTestId('kiosk-sound-count');
    expect(count).toHaveTextContent('0 unacknowledged critical');
    act(() => {
      useAlertSoundStore.setState({ unackedCritical: 3 });
    });
    expect(count).toHaveAttribute('data-count', '3');
    expect(count).toHaveTextContent('3 unacknowledged critical');
    expect(count.className).toContain('kiosk-sound__count--critical');
  });

  it('T-UI-374 one colour inversion per announcement, none with reduced motion', () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    renderBadge();
    const badge = screen.getByTestId('kiosk-sound');
    expect(badge).toHaveAttribute('data-flash', '0');
    act(() => {
      useAlertSoundStore.getState().announce('critical', untrusted('Error rate high'));
    });
    expect(badge).toHaveAttribute('data-flash', '1');
    act(() => {
      vi.advanceTimersByTime(FLASH_MS);
    });
    expect(badge).toHaveAttribute('data-flash', '0');

    reducedMotion(true);
    act(() => {
      useAlertSoundStore.getState().announce('critical', untrusted('Error rate high'));
    });
    expect(badge).toHaveAttribute('data-flash', '0');
  });
});
