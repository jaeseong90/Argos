// SPDX-License-Identifier: Apache-2.0
//
// T-UI-368~371 desktop notifications (docs/15 §9.9a, 16 §8.9, SEC-129) with a recording fake
// Notification: the permission states (secure context only), the permission asked only when
// called (the settings click), title and body as plain text of at most 200 characters with the
// event id as tag, critical alerts waiting for the user, and the click.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { XSS_PAYLOADS } from '../../../components/testing/xssPayloads';

import {
  DESKTOP_TEXT_MAX,
  desktopPermission,
  plainText,
  requestDesktopPermission,
  showDesktopNotification,
} from './desktop';
import { FakeNotification } from './testing/fakes';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-313' };
export const REQ_SEC = { type: 'req', description: 'SEC-129' };

beforeEach(() => {
  FakeNotification.reset();
  vi.stubGlobal('Notification', FakeNotification);
  vi.stubGlobal('isSecureContext', true);
});

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('T-UI-368 permission', () => {
  it('T-UI-368 reports the browser permission and asks only when called', async () => {
    expect(desktopPermission()).toBe('default');
    expect(FakeNotification.requests).toBe(0);
    await expect(requestDesktopPermission()).resolves.toBe('granted');
    expect(FakeNotification.requests).toBe(1);
    FakeNotification.permission = 'denied';
    expect(desktopPermission()).toBe('denied');
  });

  it('T-UI-368 unsupported without the API or outside a secure context', async () => {
    vi.stubGlobal('isSecureContext', false);
    expect(desktopPermission()).toBe('unsupported');
    await expect(requestDesktopPermission()).resolves.toBe('unsupported');
    expect(FakeNotification.requests).toBe(0);
    vi.stubGlobal('isSecureContext', true);
    vi.stubGlobal('Notification', undefined);
    expect(desktopPermission()).toBe('unsupported');
  });
});

describe('T-UI-369 title, body, tag and interaction', () => {
  it('T-UI-369 shows nothing without the permission', () => {
    expect(
      showDesktopNotification({
        title: 't',
        body: 'b',
        tag: 'e-1',
        requireInteraction: true,
        onClick: () => undefined,
      }),
    ).toBeNull();
    expect(FakeNotification.shown).toHaveLength(0);
  });

  it('T-UI-369 tag = event id, critical waits for the user, texts at most 200 characters', () => {
    FakeNotification.permission = 'granted';
    const long = 'x'.repeat(500);
    showDesktopNotification({
      title: long,
      body: long,
      tag: 'e-critical',
      requireInteraction: true,
      onClick: () => undefined,
    });
    showDesktopNotification({
      title: 'Warning · shop (prod)',
      body: 'Error rate high: 1.2%',
      tag: 'e-warn',
      requireInteraction: false,
      onClick: () => undefined,
    });
    const [critical, warn] = FakeNotification.shown;
    expect(Array.from(critical?.title ?? '')).toHaveLength(DESKTOP_TEXT_MAX);
    expect(Array.from(critical?.options?.body ?? '')).toHaveLength(DESKTOP_TEXT_MAX);
    expect(critical?.title.endsWith('…')).toBe(true);
    expect(critical?.options?.tag).toBe('e-critical');
    expect(critical?.options?.requireInteraction).toBe(true);
    expect(warn?.options?.tag).toBe('e-warn');
    expect(warn?.options?.requireInteraction).toBe(false);
    // No image of any origin (the page has no bundled icon).
    expect(critical?.options?.icon).toBeUndefined();
    expect((critical?.options as Record<string, unknown> | undefined)?.image).toBeUndefined();
  });
});

describe('T-UI-370 click', () => {
  it('T-UI-370 a click focuses the window, runs the deep link and closes the notification', () => {
    FakeNotification.permission = 'granted';
    const focus = vi.fn();
    vi.stubGlobal('focus', focus);
    const onClick = vi.fn();
    showDesktopNotification({
      title: 't',
      body: 'b',
      tag: 'e-1',
      requireInteraction: true,
      onClick,
    });
    const shown = FakeNotification.shown[0];
    shown?.instance.click();
    expect(focus).toHaveBeenCalledTimes(1);
    expect(onClick).toHaveBeenCalledTimes(1);
    expect(shown?.instance.closed).toBe(true);
  });
});

describe('T-UI-371 text only', () => {
  it('T-UI-371 controls and direction marks become spaces; markup stays literal text', () => {
    expect(plainText('a\u0000b\nc‮d⁦e\u0085f')).toBe('a b c d e f');
    const RLO = String.fromCharCode(0x202e);
    const NUL = String.fromCharCode(0);
    for (const payload of XSS_PAYLOADS) {
      const text = plainText(payload, 10_000);
      // The same characters (controls as spaces, whitespace folded): no markup is parsed or removed.
      const expected = payload
        .split(RLO)
        .join(' ')
        .split(NUL)
        .join(' ')
        .replace(/\s+/g, ' ')
        .trim();
      expect(text).toBe(expected);
    }
    expect(Array.from(plainText('😀'.repeat(300)))).toHaveLength(DESKTOP_TEXT_MAX);
  });
});
