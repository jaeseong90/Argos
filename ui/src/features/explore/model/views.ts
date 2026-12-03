// SPDX-License-Identifier: Apache-2.0
//
// Saved views of the transaction explorer (docs/15 §9.13 "보기 저장"): named explorer URLs, a viewer
// preference kept in this browser only (docs/15 §4.1 사용자 선호, `localStorage` under argos.ui.*; no
// server storage). A view keeps the explorer query of one application; user id and remote IP
// conditions are left out (browser storage holds no user data, SEC-40), as are the alert, live and
// kiosk keys. Bounded: at most VIEWS_MAX views, names of at most VIEW_NAME_MAX characters, a query of
// at most 2 KB. Reads and writes never throw: storage may be disabled, full or missing, and a broken
// stored value reads as no views. The key is written as a literal at each call (lint rule
// argos/no-token-storage).
import {
  fitsWriteLimit,
  parseUrl,
  writeQuery,
  XLogQ,
  type XLogState,
} from '../../../state/urlState';

/** Most saved views (all applications together); the oldest goes first. */
export const VIEWS_MAX = 30;
/** Longest view name in characters. */
export const VIEW_NAME_MAX = 64;

/** Condition fields never kept in browser storage (user data, SEC-40). */
export const UNSAVED_FIELDS: ReadonlySet<string> = new Set(['user', 'remote_ip']);

export interface SavedView {
  readonly name: string;
  readonly appId: number;
  /** The explorer query string (no '?'). */
  readonly query: string;
  readonly savedAt: number;
}

function isSavedView(value: unknown): value is SavedView {
  if (typeof value !== 'object' || value === null) {
    return false;
  }
  const v = value as Record<string, unknown>;
  return (
    typeof v.name === 'string' &&
    v.name.length > 0 &&
    Array.from(v.name).length <= VIEW_NAME_MAX &&
    typeof v.appId === 'number' &&
    Number.isInteger(v.appId) &&
    v.appId > 0 &&
    typeof v.query === 'string' &&
    fitsWriteLimit(v.query) &&
    typeof v.savedAt === 'number'
  );
}

/** Every stored view (broken entries dropped), or none when storage fails. */
export function readViews(): SavedView[] {
  try {
    const raw = localStorage.getItem('argos.ui.exploreViews');
    if (raw === null) {
      return [];
    }
    const parsed: unknown = JSON.parse(raw);
    return Array.isArray(parsed) ? parsed.filter(isSavedView).slice(-VIEWS_MAX) : [];
  } catch {
    return [];
  }
}

/** Stores the views; false when storage fails (the views then live for this page only). */
export function writeViews(views: readonly SavedView[]): boolean {
  try {
    localStorage.setItem('argos.ui.exploreViews', JSON.stringify(views.slice(-VIEWS_MAX)));
    return true;
  } catch {
    return false;
  }
}

/** The query a view keeps of an explorer state, and whether conditions were left out. */
export function viewQuery(state: XLogState): { readonly query: string; readonly dropped: boolean } {
  const filters = state.filters.filter((f) => !UNSAVED_FIELDS.has(f.field));
  const query = writeQuery(XLogQ, {
    ...state,
    filters,
    alert: undefined,
    live: false,
    kiosk: false,
  });
  return { query, dropped: filters.length !== state.filters.length };
}

/** A view name as typed: trimmed, at most VIEW_NAME_MAX characters; null when empty. */
export function cleanViewName(name: string): string | null {
  const trimmed = name.trim();
  if (trimmed.length === 0) {
    return null;
  }
  return Array.from(trimmed).slice(0, VIEW_NAME_MAX).join('');
}

/**
 * The views with `view` saved: a view of the same application and name is replaced, the newest is
 * last, and the oldest views go when there are more than VIEWS_MAX.
 */
export function withView(views: readonly SavedView[], view: SavedView): SavedView[] {
  const kept = views.filter((v) => !(v.appId === view.appId && v.name === view.name));
  return [...kept, view].slice(-VIEWS_MAX);
}

/** The views without the one of `appId` named `name`. */
export function withoutView(views: readonly SavedView[], appId: number, name: string): SavedView[] {
  return views.filter((v) => !(v.appId === appId && v.name === name));
}

/** The views of one application, newest first. */
export function viewsOf(views: readonly SavedView[], appId: number): SavedView[] {
  return views.filter((v) => v.appId === appId).sort((a, b) => b.savedAt - a.savedAt);
}

/** The explorer URL of a view (its query re-read with the schema, so a stale value is refused). */
export function viewHref(view: SavedView): string {
  const parsed = parseUrl(XLogQ, view.query);
  const path = `/apps/${String(view.appId)}/explore`;
  return parsed.canonical === '' ? path : `${path}?${parsed.canonical}`;
}
