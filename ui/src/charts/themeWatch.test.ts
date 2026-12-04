// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it, vi } from 'vitest';

import { watchTheme } from './themeWatch';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U16' };

describe('watchTheme (ADR-0010 C-271 (1))', () => {
  it('calls back when the root data-theme changes and stops when asked', async () => {
    const onChange = vi.fn();
    const stop = watchTheme(onChange);
    try {
      document.documentElement.setAttribute('data-theme', 'dark');
      await vi.waitFor(() => {
        expect(onChange).toHaveBeenCalledTimes(1);
      });
      stop();
      document.documentElement.setAttribute('data-theme', 'light');
      await Promise.resolve();
      await Promise.resolve();
      expect(onChange).toHaveBeenCalledTimes(1);
    } finally {
      stop();
      document.documentElement.removeAttribute('data-theme');
    }
  });

  it('follows the system colour scheme through matchMedia when it can', () => {
    const listeners: (() => void)[] = [];
    const media = {
      matches: false,
      addEventListener: (_type: string, listener: () => void) => {
        listeners.push(listener);
      },
      removeEventListener: vi.fn(),
    };
    // jsdom has no matchMedia: install a stand-in for this test.
    const previous = Object.getOwnPropertyDescriptor(window, 'matchMedia');
    Object.defineProperty(window, 'matchMedia', {
      configurable: true,
      value: () => media as unknown as MediaQueryList,
    });
    try {
      const onChange = vi.fn();
      const stop = watchTheme(onChange);
      listeners.forEach((listener) => {
        listener();
      });
      expect(onChange).toHaveBeenCalledTimes(1);
      stop();
      expect(media.removeEventListener).toHaveBeenCalledTimes(1);
    } finally {
      if (previous === undefined) {
        Reflect.deleteProperty(window, 'matchMedia');
      } else {
        Object.defineProperty(window, 'matchMedia', previous);
      }
    }
  });
});
