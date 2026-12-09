// SPDX-License-Identifier: Apache-2.0
//
// Desktop notifications of new alerts (docs/15 §9.9a, ADR-0011 C-313, 16 §8.9, SEC-129): the
// browser's Notification API of an open Argos tab, in a secure context only. No service worker,
// no push subscription, no relay: a closed tab shows nothing (docs/15 §18 #13). The permission is
// asked only from a click in the account settings (never on page load). Title and body are plain
// text built from the push (no HTML, no image, no request), at most 200 characters each; the tag is
// the transition's event id, so a second tab or a repeated push replaces the same notification.
// A click focuses the window and opens the alert.

/** The permission as the settings card shows it. */
export type DesktopPermission = 'granted' | 'denied' | 'default' | 'unsupported';

/** The parts of the Notification constructor used here (a test can put a fake in place). */
export interface NotificationLike {
  onclick: ((event: Event) => void) | null;
  close(): void;
}

export interface NotificationConstructorLike {
  readonly permission: NotificationPermission;
  requestPermission(): Promise<NotificationPermission>;
  new (title: string, options?: NotificationOptions): NotificationLike;
}

/** Longest title and body (docs/15 §9.9a). */
export const DESKTOP_TEXT_MAX = 200;

function notificationApi(): NotificationConstructorLike | null {
  const scope = globalThis as unknown as {
    Notification?: NotificationConstructorLike;
    isSecureContext?: boolean;
  };
  if (scope.Notification === undefined || scope.isSecureContext !== true) {
    return null;
  }
  return scope.Notification;
}

/** The current permission; `unsupported` without the API or outside a secure context. */
export function desktopPermission(): DesktopPermission {
  const api = notificationApi();
  if (api === null) {
    return 'unsupported';
  }
  const p = api.permission;
  return p === 'granted' || p === 'denied' ? p : 'default';
}

/**
 * Asks the browser for the permission. Call it only from a user's click (the account settings,
 * T-UI-368); resolves the permission afterwards.
 */
export async function requestDesktopPermission(): Promise<DesktopPermission> {
  const api = notificationApi();
  if (api === null) {
    return 'unsupported';
  }
  try {
    await api.requestPermission();
  } catch {
    // An old browser without the promise form, or a refusal: read the result below.
  }
  return desktopPermission();
}

/**
 * C0 and C1 controls, line and paragraph separators and the bidirectional controls (16 §8.7 text
 * rules): a collected name must not reorder or break the notification text.
 */
function isControl(code: number): boolean {
  return (
    code < 0x20 ||
    (code >= 0x7f && code <= 0x9f) ||
    code === 0x200e ||
    code === 0x200f ||
    code === 0x2028 ||
    code === 0x2029 ||
    (code >= 0x202a && code <= 0x202e) ||
    (code >= 0x2066 && code <= 0x2069)
  );
}

/** Plain one-line text of at most `max` characters (an ellipsis marks a cut). */
export function plainText(value: string, max: number = DESKTOP_TEXT_MAX): string {
  const cleaned = Array.from(value, (ch) => (isControl(ch.codePointAt(0) ?? 0) ? ' ' : ch)).join(
    '',
  );
  const flat = cleaned.replace(/\s+/g, ' ').trim();
  const chars = Array.from(flat);
  return chars.length > max ? chars.slice(0, max - 1).join('') + '…' : flat;
}

export interface DesktopMessage {
  readonly title: string;
  readonly body: string;
  /** The transition's event id (one notification per transition, shared by every tab). */
  readonly tag: string;
  /** Critical alerts stay until the user closes or clicks them. */
  readonly requireInteraction: boolean;
  /** Called on a click, after the window got the focus. */
  readonly onClick: () => void;
}

/**
 * Shows a desktop notification when the permission is granted; returns it, or null when nothing
 * was shown (no API, no permission, the browser refused).
 */
export function showDesktopNotification(message: DesktopMessage): NotificationLike | null {
  const api = notificationApi();
  if (api?.permission !== 'granted') {
    return null;
  }
  try {
    const n = new api(plainText(message.title), {
      body: plainText(message.body),
      tag: message.tag,
      requireInteraction: message.requireInteraction,
      silent: false,
    });
    n.onclick = (event) => {
      event.preventDefault();
      try {
        globalThis.focus();
      } catch {
        // The window may refuse the focus; the navigation still happens.
      }
      message.onClick();
      n.close();
    };
    return n;
  } catch {
    return null;
  }
}
