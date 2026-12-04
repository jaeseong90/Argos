// SPDX-License-Identifier: Apache-2.0
//
// SafeText `mark` (UI review round 4: search results mark the searched text): the value is cut
// into text nodes around case-insensitive occurrences, a collected payload stays inert text, and
// the whole value still reads as one string.
import { render } from '@testing-library/react';
import { describe, expect, it } from 'vitest';

import { markParts } from './markParts';
import { SafeText } from './SafeText';
import { findInjectedMarkup, XSS_PAYLOADS, xssFired } from './testing/xssPayloads';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'SEC-60' };

describe('markParts', () => {
  it('cuts a value around case-insensitive occurrences, in order and without overlaps', () => {
    expect(markParts('GET /Orders/order-1', 'order')).toEqual([
      { text: 'GET /', match: false },
      { text: 'Order', match: true },
      { text: 's/', match: false },
      { text: 'order', match: true },
      { text: '-1', match: false },
    ]);
    expect(markParts('aaaa', 'aa')).toEqual([
      { text: 'aa', match: true },
      { text: 'aa', match: true },
    ]);
  });

  it('leaves the value whole without a query, without a match or with an empty value', () => {
    expect(markParts('checkout', '')).toEqual([{ text: 'checkout', match: false }]);
    expect(markParts('checkout', '   ')).toEqual([{ text: 'checkout', match: false }]);
    expect(markParts('checkout', undefined)).toEqual([{ text: 'checkout', match: false }]);
    expect(markParts('checkout', 'zzz')).toEqual([{ text: 'checkout', match: false }]);
    expect(markParts('', 'a')).toEqual([{ text: '', match: false }]);
  });
});

describe('SafeText mark (SEC-60)', () => {
  it('T-UI-005 marks the searched text and keeps a payload inert text', () => {
    for (const payload of XSS_PAYLOADS) {
      const { container, unmount } = render(
        <SafeText value={`x ${payload} img`} mark="img" data-testid="marked" />,
      );
      const root = container.querySelector('[data-testid="marked"]');
      expect(root?.textContent).toBe(`x ${payload} img`);
      const marks = [...(root?.querySelectorAll('mark') ?? [])];
      expect(marks.length).toBeGreaterThan(0);
      expect(marks.every((m) => m.textContent.toLowerCase() === 'img')).toBe(true);
      expect(findInjectedMarkup(container)).toEqual([]);
      unmount();
    }
    expect(xssFired()).toBe(false);
  });

  it('renders one text node and no mark without a match', () => {
    const { container } = render(<SafeText value="checkout" mark="pay" />);
    expect(container.querySelector('mark')).toBeNull();
    expect(container.textContent).toBe('checkout');
  });
});
