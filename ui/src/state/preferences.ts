// SPDX-License-Identifier: Apache-2.0
//
// Per-browser UI preferences (docs/15 §4.1 "사용자 선호"): localStorage under argos.ui.* keys
// only, every access in try/catch (private windows, blocked storage). Preferences are never
// shared and never hold tokens or user data (SEC-40, argos/no-token-storage). The keys are
// literal on purpose: the lint rule only accepts literal argos.ui.* keys.

/** Last live state the user chose (docs/15 §5 "now" restores it). */
export function readLivePreference(): boolean {
  try {
    return localStorage.getItem('argos.ui.live') === '1';
  } catch {
    return false;
  }
}

export function writeLivePreference(live: boolean): void {
  try {
    localStorage.setItem('argos.ui.live', live ? '1' : '0');
  } catch {
    // Storage unavailable: the preference is simply not remembered.
  }
}

/** Collapsed side menu (docs/15 §3.3). */
export function readSidebarCollapsed(): boolean {
  try {
    return localStorage.getItem('argos.ui.sidebar') === 'collapsed';
  } catch {
    return false;
  }
}

export function writeSidebarCollapsed(collapsed: boolean): void {
  try {
    localStorage.setItem('argos.ui.sidebar', collapsed ? 'collapsed' : 'expanded');
  } catch {
    // Storage unavailable: the menu state is not remembered.
  }
}

/**
 * Side menu groups the user opened or folded (readability audit O-03): group id → true when folded.
 * Unknown ids and values are ignored; an unreadable value is no choice.
 */
export function readSidebarGroups(): Readonly<Record<string, boolean>> {
  try {
    const raw = localStorage.getItem('argos.ui.sidebar.groups');
    if (raw === null) {
      return {};
    }
    const parsed: unknown = JSON.parse(raw);
    if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
      return {};
    }
    const out: Record<string, boolean> = {};
    for (const [key, value] of Object.entries(parsed)) {
      if (/^[a-z]{1,16}$/.test(key) && typeof value === 'boolean') {
        out[key] = value;
      }
    }
    return out;
  } catch {
    return {};
  }
}

export function writeSidebarGroups(groups: Readonly<Record<string, boolean>>): void {
  try {
    localStorage.setItem('argos.ui.sidebar.groups', JSON.stringify(groups));
  } catch {
    // Storage unavailable: the groups fold for this page only.
  }
}

/** UI language chosen in the account menu (docs/15 §12): 'en', 'ko' or null if never chosen. */
export function readLanguagePreference(): string | null {
  try {
    return localStorage.getItem('argos.ui.lang');
  } catch {
    return null;
  }
}

export function writeLanguagePreference(language: string): void {
  try {
    localStorage.setItem('argos.ui.lang', language);
  } catch {
    // Storage unavailable: the browser language decides next time.
  }
}

/**
 * Colour theme chosen in the account menu or on the account page (ADR-0010 C-271): the stored
 * text, or null when nothing was chosen or storage is unavailable (state/theme.ts validates it and
 * falls back to following the system).
 */
export function readThemePreferenceRaw(): string | null {
  try {
    return localStorage.getItem('argos.ui.theme');
  } catch {
    return null;
  }
}

export function writeThemePreferenceRaw(theme: string): void {
  try {
    localStorage.setItem('argos.ui.theme', theme);
  } catch {
    // Storage unavailable: the theme applies to this page only.
  }
}

/** The storage key of the theme, for the cross-tab `storage` event (state/theme.ts). */
export const THEME_STORAGE_KEY = 'argos.ui.theme';

/**
 * When this browser last refreshed the session (epoch ms; not a token). A hint for tabs that get
 * the cross-tab refresh lock: newer than their failed request means another tab may have
 * refreshed, so they retry the request before refreshing (api/transport.ts). It never skips a
 * refresh on its own: localStorage reaches other tabs asynchronously, and the server has no reuse
 * grace (16 §7.2, WO-24 D-9).
 */
export function readLastRefresh(): number {
  try {
    const value = Number(localStorage.getItem('argos.ui.refreshAt'));
    return Number.isFinite(value) ? value : 0;
  } catch {
    return 0;
  }
}

export function writeLastRefresh(epochMs: number): void {
  try {
    localStorage.setItem('argos.ui.refreshAt', String(epochMs));
  } catch {
    // Storage unavailable: tabs fall back to the in-tab single flight.
  }
}

/** Most recent applications first (ids only, at most 5; docs/15 §6.5 "최근 사용 상단"). */
export const RECENT_APPS_MAX = 5;

export function readRecentApps(): number[] {
  try {
    const raw: unknown = JSON.parse(localStorage.getItem('argos.ui.recentApps') ?? '[]');
    return Array.isArray(raw)
      ? raw
          .filter((id): id is number => Number.isInteger(id) && id > 0 && id < 2_147_483_648)
          .slice(0, RECENT_APPS_MAX)
      : [];
  } catch {
    return [];
  }
}

export function rememberRecentApp(appId: number): number[] {
  const next = [appId, ...readRecentApps().filter((id) => id !== appId)].slice(0, RECENT_APPS_MAX);
  try {
    localStorage.setItem('argos.ui.recentApps', JSON.stringify(next));
  } catch {
    // Storage unavailable: the order is not remembered.
  }
  return next;
}
