// SPDX-License-Identifier: Apache-2.0
//
// T-UI-095a: an instance name keeps its distinguishing tail when it is cut (readability audit
// X-01, ADR-0010 C-283 (3)); the whole name stays the element's text, so the truncation peek shows
// and copies it, and nothing goes into a title attribute.
import { act, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { instanceNameParts } from '../utils/instanceName';

import { InstanceName } from './InstanceName';
import { withI18n } from './testing/withI18n';
import { XSS_PAYLOADS, findInjectedMarkup } from './testing/xssPayloads';
import { PEEK_OPEN_DELAY_MS, TruncationPeek } from './TruncationPeek';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U16' };

beforeEach(() => {
  vi.useFakeTimers();
});

afterEach(() => {
  vi.useRealTimers();
});

describe('instanceNameParts (X-01)', () => {
  it.each([
    // Kubernetes pod names, with and without the default ":port".
    ['order-api-7d9f8c6b5-x2k4p', 'order-api-7d9f8c6b5', '-x2k4p'],
    ['order-api-7d9f8c6b5-x2k4p:8080', 'order-api-7d9f8c6b5', '-x2k4p:8080'],
    ['order-api-1', 'order-api', '-1'],
    // A pod suffix without a digit is still five characters.
    ['member-auth-hwnbq', 'member-auth', '-hwnbq'],
    ['batch_worker_03', 'batch_worker', '_03'],
    ['12345@order-host-07', '12345@order-host', '-07'],
    // An address keeps its last octet; a DNS name keeps its start (only the port is kept).
    ['10.0.1.23:8080', '10.0.1', '.23:8080'],
    ['app01.prod.example.com:8080', 'app01.prod.example.com', ':8080'],
  ])('T-UI-095a splits %s into a cut head and a kept tail', (name, head, tail) => {
    expect(instanceNameParts(name)).toEqual({ head, tail });
  });

  it.each([
    // The last word is part of the name, not a suffix.
    'order-api',
    'payment-gateway-service',
    'localhost',
    // A last segment longer than 12 characters is not a suffix worth keeping whole.
    'order-api-averyveryverylongsuffix',
    ':8080',
    '-x2k4p',
    '',
  ])('T-UI-095a leaves %j to the plain end ellipsis', (name) => {
    const parts = instanceNameParts(name);
    expect(parts.tail).toBe('');
    expect(parts.head).toBe(name);
  });

  it('T-UI-095a always keeps head + tail equal to the name', () => {
    for (const name of [
      'a-b',
      'x:1',
      '1.2.3.4',
      'host-01:65535',
      'pod-abc-def-ghi',
      'name@host/1',
      '<img src=x onerror=1>-1',
    ]) {
      const parts = instanceNameParts(name);
      expect(parts.head + parts.tail).toBe(name);
    }
  });
});

describe('InstanceName (X-01)', () => {
  function setup(name: string | null) {
    return render(
      <>
        <InstanceName name={name} data-testid="name" />
        <TruncationPeek />
      </>,
      { wrapper: withI18n('en') },
    );
  }

  it('T-UI-095a renders the head and the tail as text with the whole name as the element text', () => {
    setup('order-api-7d9f8c6b5-x2k4p:8080');
    const element = screen.getByTestId('name');
    expect(element).toHaveClass('safe-text', 'safe-text--split', 'instance-name');
    expect(element.textContent).toBe('order-api-7d9f8c6b5-x2k4p:8080');
    expect(element.querySelector('.safe-text__cut')).toHaveTextContent('order-api-7d9f8c6b5');
    expect(element.querySelector('.safe-text__tail')).toHaveTextContent('-x2k4p:8080');
    expect(element).not.toHaveAttribute('title');
  });

  it('T-UI-095a opens the whole name in the peek when the head is cut', () => {
    setup('order-api-7d9f8c6b5-x2k4p');
    const element = screen.getByTestId('name');
    const cut = element.querySelector('.safe-text__cut');
    expect(cut).not.toBeNull();
    if (cut === null) {
      return;
    }
    // jsdom has no layout: the wrapper fits, the head reports a clipped box.
    Object.defineProperty(cut, 'clientWidth', { configurable: true, value: 40 });
    Object.defineProperty(cut, 'scrollWidth', { configurable: true, value: 160 });
    fireEvent.pointerOver(cut);
    act(() => {
      vi.advanceTimersByTime(PEEK_OPEN_DELAY_MS);
    });
    expect(screen.getByTestId('truncation-peek-text')).toHaveTextContent(
      'order-api-7d9f8c6b5-x2k4p',
    );
  });

  it('T-UI-095a falls back to SafeText for names without a tail and for missing names', () => {
    const { unmount } = setup('order-api');
    expect(screen.getByTestId('name')).toHaveClass('safe-text', 'instance-name');
    expect(screen.getByTestId('name').querySelector('.safe-text__cut')).toBeNull();
    unmount();
    setup(null);
    expect(screen.getByTestId('name')).toHaveTextContent('—');
  });

  it('T-UI-095a keeps markup in a name as text (SEC-60)', () => {
    for (const payload of XSS_PAYLOADS) {
      const { container, unmount } = setup(`${payload}-x2k4p`);
      expect(findInjectedMarkup(container)).toEqual([]);
      expect(screen.getByTestId('name').textContent).toBe(`${payload}-x2k4p`);
      unmount();
    }
  });
});
