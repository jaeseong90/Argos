// SPDX-License-Identifier: Apache-2.0
import { act, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import {
  enterWallDisplay,
  getThemeState,
  installTheme,
  parseThemePreference,
  resolveColorScheme,
  setThemePreference,
  useColorScheme,
  useTheme,
  type ThemeWindow,
} from './theme';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U16' };

/** A prefers-color-scheme stand-in whose `matches` the test flips (jsdom has no matchMedia). */
function systemScheme(dark: boolean) {
  const listeners = new Set<() => void>();
  const media = {
    matches: dark,
    addEventListener: (_type: string, listener: () => void) => {
      listeners.add(listener);
    },
    removeEventListener: (_type: string, listener: () => void) => {
      listeners.delete(listener);
    },
  };
  const win: ThemeWindow = {
    document,
    matchMedia: () => media as unknown as MediaQueryList,
    addEventListener: window.addEventListener.bind(window),
    removeEventListener: window.removeEventListener.bind(window),
  };
  return {
    win,
    listeners,
    set(next: boolean) {
      media.matches = next;
      listeners.forEach((listener) => {
        listener();
      });
    },
  };
}

const attribute = (): string | null => document.documentElement.getAttribute('data-theme');

describe('colour theme preference (ADR-0010 C-271)', () => {
  let stop: () => void = () => undefined;

  beforeEach(() => {
    localStorage.clear();
  });

  afterEach(() => {
    stop();
    stop = () => undefined;
    localStorage.clear();
    vi.restoreAllMocks();
    document.documentElement.removeAttribute('data-theme');
  });

  it('parses the stored value and resolves "system" with the system scheme', () => {
    expect(parseThemePreference('dark')).toBe('dark');
    expect(parseThemePreference('light')).toBe('light');
    expect(parseThemePreference('system')).toBe('system');
    expect(parseThemePreference(null)).toBe('system');
    expect(parseThemePreference('DARK')).toBe('system');
    expect(parseThemePreference('<img src=x>')).toBe('system');
    expect(resolveColorScheme('system', true)).toBe('dark');
    expect(resolveColorScheme('system', false)).toBe('light');
    expect(resolveColorScheme('light', true)).toBe('light');
    expect(resolveColorScheme('dark', false)).toBe('dark');
  });

  it('follows the system by default and writes the theme in effect on <html> at start', () => {
    const system = systemScheme(true);
    stop = installTheme(system.win);
    expect(getThemeState()).toEqual({ preference: 'system', scheme: 'dark' });
    expect(attribute()).toBe('dark');
    // Without matchMedia (old engines, jsdom) "system" means light.
    stop();
    stop = installTheme(window);
    expect(getThemeState()).toEqual({ preference: 'system', scheme: 'light' });
    expect(attribute()).toBe('light');
  });

  it("applies the stored choice under the key 'argos.ui.theme' and ignores an invalid one", () => {
    localStorage.setItem('argos.ui.theme', 'dark');
    stop = installTheme(systemScheme(false).win);
    expect(getThemeState()).toEqual({ preference: 'dark', scheme: 'dark' });
    expect(attribute()).toBe('dark');
    stop();
    localStorage.setItem('argos.ui.theme', 'purple');
    stop = installTheme(systemScheme(true).win);
    expect(getThemeState()).toEqual({ preference: 'system', scheme: 'dark' });
  });

  it('remembers a choice, applies it at once and follows the system only while on "system"', () => {
    const system = systemScheme(false);
    stop = installTheme(system.win);
    expect(attribute()).toBe('light');

    system.set(true);
    expect(attribute()).toBe('dark');

    setThemePreference('light');
    expect(localStorage.getItem('argos.ui.theme')).toBe('light');
    expect(attribute()).toBe('light');
    system.set(false);
    system.set(true);
    expect(attribute()).toBe('light');

    setThemePreference('system');
    expect(attribute()).toBe('dark');
    system.set(false);
    expect(attribute()).toBe('light');

    stop();
    expect(system.listeners.size).toBe(0);
  });

  it('works without storage: the choice applies to the page and nothing throws', () => {
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new DOMException('blocked', 'SecurityError');
    });
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('blocked', 'SecurityError');
    });
    stop = installTheme(systemScheme(false).win);
    expect(getThemeState().preference).toBe('system');
    expect(() => {
      setThemePreference('dark');
    }).not.toThrow();
    expect(attribute()).toBe('dark');
  });

  it('takes a choice made in another tab (storage event)', () => {
    stop = installTheme(systemScheme(false).win);
    localStorage.setItem('argos.ui.theme', 'dark');
    window.dispatchEvent(new StorageEvent('storage', { key: 'argos.ui.theme', newValue: 'dark' }));
    expect(getThemeState()).toEqual({ preference: 'dark', scheme: 'dark' });
    // Other keys do not touch the theme.
    localStorage.setItem('argos.ui.theme', 'light');
    window.dispatchEvent(new StorageEvent('storage', { key: 'argos.ui.lang', newValue: 'ko' }));
    expect(attribute()).toBe('dark');
  });

  it('re-renders the hooks on a change', () => {
    const system = systemScheme(false);
    stop = installTheme(system.win);
    const theme = renderHook(() => useTheme());
    const scheme = renderHook(() => useColorScheme());
    expect(theme.result.current.preference).toBe('system');
    expect(scheme.result.current).toBe('light');
    act(() => {
      theme.result.current.setPreference('dark');
    });
    expect(theme.result.current).toMatchObject({ preference: 'dark', scheme: 'dark' });
    expect(scheme.result.current).toBe('dark');
    act(() => {
      theme.result.current.setPreference('system');
    });
    expect(scheme.result.current).toBe('light');
    act(() => {
      system.set(true);
    });
    expect(theme.result.current).toMatchObject({ preference: 'system', scheme: 'dark' });
    expect(scheme.result.current).toBe('dark');
  });

  it('T-UI-467 shows a wall display (kiosk, TV) dark while the preference is "system" (v2, C-324)', () => {
    expect(resolveColorScheme('system', false, true)).toBe('dark');
    expect(resolveColorScheme('light', false, true)).toBe('light');
    expect(resolveColorScheme('dark', false, true)).toBe('dark');

    const system = systemScheme(false);
    stop = installTheme(system.win);
    expect(attribute()).toBe('light');
    const leave = enterWallDisplay();
    expect(attribute()).toBe('dark');
    expect(getThemeState()).toEqual({ preference: 'system', scheme: 'dark' });
    // Nothing is stored: the preference stays "system".
    expect(localStorage.getItem('argos.ui.theme')).toBeNull();
    // A theme the viewer fixed wins on the wall display too.
    setThemePreference('light');
    expect(attribute()).toBe('light');
    setThemePreference('system');
    expect(attribute()).toBe('dark');
    leave();
    expect(attribute()).toBe('light');
    // Ending twice does not end another display.
    const second = enterWallDisplay();
    leave();
    expect(attribute()).toBe('dark');
    second();
    expect(attribute()).toBe('light');
  });
});
