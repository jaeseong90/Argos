// SPDX-License-Identifier: Apache-2.0
//
// T-UI-094b: the full value of clipped collected text (ADR-0010 C-283 (3)) opens in the
// truncation peek on hover or keyboard focus, with a copy button, instead of a title attribute.
import { act, fireEvent, render, screen } from '@testing-library/react';
import type { ReactElement } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { SafeLink } from './SafeLink';
import { SafeText } from './SafeText';
import { withI18n } from './testing/withI18n';
import { XSS_PAYLOADS, findInjectedMarkup, xssFired } from './testing/xssPayloads';
import { focusPeekTarget, isClipped, PEEK_OPEN_DELAY_MS, TruncationPeek } from './TruncationPeek';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U16' };

const SQL =
  'SELECT o.order_id, o.member_id, o.status, o.total_amount FROM orders o INNER JOIN order_items oi ON oi.order_id = o.order_id WHERE o.member_id = ? ORDER BY o.created_at DESC';

/** jsdom has no layout: make an element report a clipped (or fitting) box. */
function clip(element: Element, clipped = true): void {
  Object.defineProperty(element, 'clientWidth', { configurable: true, value: 100 });
  Object.defineProperty(element, 'scrollWidth', { configurable: true, value: clipped ? 400 : 100 });
  Object.defineProperty(element, 'clientHeight', { configurable: true, value: 20 });
  Object.defineProperty(element, 'scrollHeight', { configurable: true, value: 20 });
}

beforeEach(() => {
  vi.useFakeTimers();
});

afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
  Reflect.deleteProperty(window, '__xss');
});

function setup(ui: ReactElement) {
  return render(
    <>
      {ui}
      <TruncationPeek />
    </>,
    { wrapper: withI18n('en') },
  );
}

describe('TruncationPeek (C-283 (3))', () => {
  it('T-UI-094b opens the full value of a clipped SafeText on hover, never a title attribute', () => {
    setup(<SafeText value={SQL} mono data-testid="sql" />);
    const text = screen.getByTestId('sql');
    clip(text);
    expect(text).not.toHaveAttribute('title');
    fireEvent.pointerOver(text);
    expect(screen.queryByTestId('truncation-peek')).toBeNull();
    act(() => {
      vi.advanceTimersByTime(PEEK_OPEN_DELAY_MS);
    });
    const peek = screen.getByTestId('truncation-peek');
    expect(peek).toHaveAccessibleName('Full value');
    expect(screen.getByTestId('truncation-peek-text')).toHaveTextContent(SQL);
    expect(screen.getByTestId('truncation-peek-text')).toHaveClass('truncation-peek__text--mono');
    expect(screen.getByTestId('truncation-peek-copy')).toHaveTextContent('Copy');
    // Scrolling the card's own text keeps it open; Escape closes it.
    fireEvent.scroll(screen.getByTestId('truncation-peek-text'));
    expect(screen.getByTestId('truncation-peek')).toBeInTheDocument();
    fireEvent.keyDown(document, { key: 'Escape' });
    expect(screen.queryByTestId('truncation-peek')).toBeNull();
    // A page scroll closes it too.
    fireEvent.pointerOver(text);
    act(() => {
      vi.advanceTimersByTime(PEEK_OPEN_DELAY_MS);
    });
    expect(screen.getByTestId('truncation-peek')).toBeInTheDocument();
    fireEvent.scroll(window);
    expect(screen.queryByTestId('truncation-peek')).toBeNull();
  });

  it('T-UI-094b stays closed for text that fits and for peek={false}', () => {
    setup(
      <>
        <SafeText value="order-api" data-testid="fits" />
        <SafeText value={SQL} peek={false} data-testid="off" />
      </>,
    );
    const fits = screen.getByTestId('fits');
    const off = screen.getByTestId('off');
    clip(fits, false);
    clip(off);
    expect(off).toHaveAttribute('data-peek', 'off');
    expect(isClipped(fits)).toBe(false);
    fireEvent.pointerOver(fits);
    fireEvent.pointerOver(off);
    act(() => {
      vi.advanceTimersByTime(PEEK_OPEN_DELAY_MS * 2);
    });
    expect(screen.queryByTestId('truncation-peek')).toBeNull();
  });

  it('T-UI-094b opens for keyboard focus on a link that holds one clipped value, and copies it', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
    setup(
      <SafeLink href="/apps/1/stats/sql/1">
        <SafeText value={SQL} data-testid="linked" />
      </SafeLink>,
    );
    clip(screen.getByTestId('linked'));
    const link = screen.getByRole('link');
    expect(focusPeekTarget(link)).toBe(screen.getByTestId('linked'));
    act(() => {
      link.focus();
    });
    expect(screen.getByTestId('truncation-peek-text')).toHaveTextContent(SQL);
    await act(async () => {
      fireEvent.click(screen.getByTestId('truncation-peek-copy'));
      await Promise.resolve();
    });
    expect(writeText).toHaveBeenCalledWith(SQL);
    expect(screen.getByTestId('truncation-peek-copy')).toHaveTextContent('Copied');
  });

  it.each(XSS_PAYLOADS)('T-UI-094b renders %j in the peek as text only', (payload) => {
    const { container } = setup(<SafeText value={payload} data-testid="x" />);
    clip(screen.getByTestId('x'));
    fireEvent.pointerOver(screen.getByTestId('x'));
    act(() => {
      vi.advanceTimersByTime(PEEK_OPEN_DELAY_MS);
    });
    expect(screen.getByTestId('truncation-peek-text').textContent).toBe(payload);
    expect(findInjectedMarkup(container)).toEqual([]);
    expect(findInjectedMarkup(document.body)).toEqual([]);
    expect(xssFired()).toBe(false);
  });
});
