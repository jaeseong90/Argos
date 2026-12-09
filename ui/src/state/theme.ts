// SPDX-License-Identifier: Apache-2.0
//
// Colour theme (ADR-0010 C-271, docs/15 §13): light, dark or the system's choice. A viewer
// preference of this browser ('argos.ui.theme', state/preferences.ts; default: follow the system),
// applied as `data-theme="light|dark"` on <html>, where tokens.css redefines the colour tokens.
// "System" is resolved here as well (prefers-color-scheme, followed live), so the attribute always
// names the theme in effect: stylesheets need no second selector and canvas code can read it.
// Before this module runs, tokens.css follows prefers-color-scheme on its own (no flash on a dark
// system; inline scripts are forbidden by the CSP, so nothing can run earlier). main.tsx installs
// it before the first render; the account menu and the account page change it (useTheme).
import { useLayoutEffect, useSyncExternalStore } from 'react';

import { DARK_SCHEME_QUERY } from '../charts/themeWatch';
import type { ColorScheme } from '../styles/tokens';

import { readThemePreferenceRaw, THEME_STORAGE_KEY, writeThemePreferenceRaw } from './preferences';

/** What the viewer chose: a fixed theme or the system's. */
export type ThemePreference = 'system' | 'light' | 'dark';

/** The choices in the order the switchers show them. */
export const THEME_PREFERENCES: readonly ThemePreference[] = ['system', 'light', 'dark'];

/** The attribute on <html> that tokens.css keys the dark theme on. */
export const THEME_ATTRIBUTE = 'data-theme';

export interface ThemeState {
  readonly preference: ThemePreference;
  /** The theme in effect: the preference, or the system's scheme for "system". */
  readonly scheme: ColorScheme;
}

/** A stored value, or "system" when it is missing or not one of the choices. */
export function parseThemePreference(raw: string | null): ThemePreference {
  return raw === 'light' || raw === 'dark' || raw === 'system' ? raw : 'system';
}

/** The preference stored in this browser ("system" without storage). */
export function readThemePreference(): ThemePreference {
  return parseThemePreference(readThemePreferenceRaw());
}

/**
 * The theme in effect for a preference and the system's scheme. A wall display (kiosk or TV
 * layout, visual language v2 ADR-0011 C-324, docs/15 §13.2 "관제 표현") turns "system" into dark:
 * a control-room screen reads best dark, and a fixed choice of the viewer still wins.
 */
export function resolveColorScheme(
  preference: ThemePreference,
  systemDark: boolean,
  wallDisplay = false,
): ColorScheme {
  if (preference === 'system') {
    return systemDark || wallDisplay ? 'dark' : 'light';
  }
  return preference;
}

/** The window parts the theme uses (tests pass stand-ins). */
export interface ThemeWindow {
  readonly document: Document;
  readonly matchMedia?: Window['matchMedia'];
  readonly addEventListener: Window['addEventListener'];
  readonly removeEventListener: Window['removeEventListener'];
}

const listeners = new Set<() => void>();
let state: ThemeState = { preference: 'system', scheme: 'light' };
let media: MediaQueryList | null = null;
let root: HTMLElement | null = null;
/** Mounted wall-display layouts (kiosk, TV); dark replaces "system" while any is mounted. */
let wallDisplays = 0;

function systemDark(): boolean {
  return media?.matches === true;
}

function apply(preference: ThemePreference): void {
  const scheme = resolveColorScheme(preference, systemDark(), wallDisplays > 0);
  const target = root ?? (typeof document === 'undefined' ? null : document.documentElement);
  if (target !== null && target.getAttribute(THEME_ATTRIBUTE) !== scheme) {
    target.setAttribute(THEME_ATTRIBUTE, scheme);
  }
  if (state.preference !== preference || state.scheme !== scheme) {
    state = { preference, scheme };
    listeners.forEach((listener) => {
      listener();
    });
  }
}

/**
 * Applies the stored preference to <html> and keeps it applied: follows the system's scheme while
 * the preference is "system" and a choice made in another tab. Returns the function that stops it.
 */
export function installTheme(win: ThemeWindow = window): () => void {
  root = win.document.documentElement;
  media = typeof win.matchMedia === 'function' ? win.matchMedia(DARK_SCHEME_QUERY) : null;
  apply(readThemePreference());
  const onSystemChange = (): void => {
    if (state.preference === 'system') {
      apply('system');
    }
  };
  const onStorage = (event: StorageEvent): void => {
    if (event.key === THEME_STORAGE_KEY || event.key === null) {
      apply(readThemePreference());
    }
  };
  const watched = media;
  // Old engines (and some test doubles) have no addEventListener on MediaQueryList.
  const canListen = watched !== null && typeof watched.addEventListener === 'function';
  if (canListen) {
    watched.addEventListener('change', onSystemChange);
  }
  win.addEventListener('storage', onStorage);
  return () => {
    if (canListen) {
      watched.removeEventListener('change', onSystemChange);
    }
    win.removeEventListener('storage', onStorage);
  };
}

/** Remembers and applies a choice (account menu, account page). */
export function setThemePreference(preference: ThemePreference): void {
  writeThemePreferenceRaw(preference);
  apply(preference);
}

/**
 * Marks a wall display as shown (kiosk or TV layout): while one is, the "system" preference
 * resolves to dark. Returns the function that ends it (the page goes back to the preference).
 */
export function enterWallDisplay(): () => void {
  wallDisplays += 1;
  apply(state.preference);
  let ended = false;
  return () => {
    if (ended) {
      return;
    }
    ended = true;
    wallDisplays = Math.max(0, wallDisplays - 1);
    apply(state.preference);
  };
}

/** Shows the dark theme on a wall display unless the viewer fixed one (before the first paint). */
export function useWallDisplayTheme(): void {
  useLayoutEffect(() => enterWallDisplay(), []);
}

/** The current preference and theme in effect. */
export function getThemeState(): ThemeState {
  return state;
}

/** Calls `listener` after the preference or the theme in effect changed. */
export function subscribeTheme(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

/** The preference, the theme in effect, and the setter, re-rendering on every change. */
export function useTheme(): ThemeState & {
  readonly setPreference: (preference: ThemePreference) => void;
} {
  const current = useSyncExternalStore(subscribeTheme, getThemeState, getThemeState);
  return { ...current, setPreference: setThemePreference };
}

function getSchemeSnapshot(): ColorScheme {
  return state.scheme;
}

/** The theme in effect ('light' or 'dark'). */
export function useColorScheme(): ColorScheme {
  return useSyncExternalStore(subscribeTheme, getSchemeSnapshot, getSchemeSnapshot);
}
