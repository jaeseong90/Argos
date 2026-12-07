// SPDX-License-Identifier: Apache-2.0
//
// The firing panel's counts line through the real catalogs (en, ko): every placeholder is filled,
// so a severity that fires alone reads "Warning 1", never the raw "{{warn, number}}" (the line
// passed `count` to strings that name `critical` and `warn`).
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';

import { createI18n } from '../../i18n/createI18n';

import { firingSummaryText } from './FiringPanel';

function tFor(language: 'en' | 'ko'): TFunction<['common', 'overview']> {
  return createI18n(language).t;
}

describe('firing summary line (05 §2.10, round 4)', () => {
  it('names only the severities that fire, with their counts filled in (en)', () => {
    const t = tFor('en');
    expect(firingSummaryText(t, 0, 1)).toBe('Warning 1');
    expect(firingSummaryText(t, 2, 0)).toBe('Critical 2');
    expect(firingSummaryText(t, 1, 1234)).toBe('Critical 1 · warning 1,234');
    expect(firingSummaryText(t, 0, 0)).toBeNull();
  });

  it('fills every placeholder in Korean too', () => {
    const t = tFor('ko');
    for (const [critical, warn] of [
      [0, 3],
      [4, 0],
      [5, 6],
    ] as const) {
      const text = firingSummaryText(t, critical, warn) ?? '';
      expect(text).not.toMatch(/\{\{|\}\}/);
      expect(text).toMatch(/\d/);
    }
  });
});
