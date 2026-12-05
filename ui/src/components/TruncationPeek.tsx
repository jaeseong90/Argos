// SPDX-License-Identifier: Apache-2.0
//
// The full value of clipped text (ADR-0010 C-283 (3)): a collected string cut by an ellipsis or a
// line clamp (SafeText) shows itself in full in a small card under the pointer, with a copy
// button, instead of a native `title` tooltip (which collected data never goes into: it cannot be
// read at 1366x768 in a long SQL statement, selected or copied). One instance sits at the root of
// the app (app/App.tsx) and listens on the document:
//   - hovering a clipped `.safe-text` for 400 ms opens the card next to it; the pointer can move
//     into the card (to select or copy) and it closes 150 ms after the pointer leaves both;
//   - keyboard focus on a clipped `.safe-text`, or on a control (a link, a table row) that holds
//     exactly one, opens it too; focus leaving, Escape or scrolling closes it.
// A SafeText with `peek={false}` (data-peek="off") never opens it (values shown elsewhere in full).
// The text is read from the element's own text node and rendered as one React text node (SEC-60).
import { useCallback, useEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { useTranslation } from 'react-i18next';

import './truncationPeek.css';

/** Elements that may open the peek. */
export const PEEK_SELECTOR = '.safe-text:not([data-peek="off"])';
/** Hover delay before the card opens, ms. */
export const PEEK_OPEN_DELAY_MS = 400;
/** Grace period for moving the pointer from the text into the card, ms. */
export const PEEK_CLOSE_DELAY_MS = 150;
/** Characters shown in the card (SafeText renders at most 4,096). */
const PEEK_MAX_CHARS = 4096;

/** True when the element's text is cut (ellipsis or line clamp). */
export function isClipped(element: Element): boolean {
  if (
    element.scrollWidth > element.clientWidth + 1 ||
    element.scrollHeight > element.clientHeight + 1
  ) {
    return true;
  }
  // A name cut in the middle (InstanceName): the head part carries the ellipsis.
  const cut = element.querySelector(':scope > .safe-text__cut');
  return cut !== null && cut.scrollWidth > cut.clientWidth + 1;
}

/** The clipped peekable element for an event target, or null. */
export function peekTarget(target: EventTarget | null): HTMLElement | null {
  if (!(target instanceof Element)) {
    return null;
  }
  const own = target.closest(PEEK_SELECTOR);
  if (own instanceof HTMLElement) {
    return isClipped(own) ? own : null;
  }
  return null;
}

/** The one clipped peekable element inside a focused control, or null (none or several). */
export function focusPeekTarget(target: EventTarget | null): HTMLElement | null {
  if (!(target instanceof HTMLElement)) {
    return null;
  }
  if (target.matches(PEEK_SELECTOR)) {
    return isClipped(target) ? target : null;
  }
  const inside = [...target.querySelectorAll(PEEK_SELECTOR)].filter(
    (el): el is HTMLElement => el instanceof HTMLElement && isClipped(el),
  );
  return inside.length === 1 ? (inside[0] ?? null) : null;
}

interface Peek {
  readonly source: HTMLElement;
  readonly text: string;
  readonly mono: boolean;
  readonly top: number | null;
  readonly bottom: number | null;
  readonly left: number;
}

const CARD_MAX_WIDTH = 560;
const CARD_ROOM_BELOW = 180;
const GAP = 4;

function place(source: HTMLElement): Peek {
  const rect = source.getBoundingClientRect();
  const width = Math.min(CARD_MAX_WIDTH, window.innerWidth - 16);
  const left = Math.max(8, Math.min(rect.left, window.innerWidth - width - 8));
  const below = window.innerHeight - rect.bottom >= CARD_ROOM_BELOW;
  const text = source.textContent.slice(0, PEEK_MAX_CHARS);
  return {
    source,
    text,
    mono: source.classList.contains('safe-text--mono'),
    top: below ? rect.bottom + GAP : null,
    bottom: below ? null : window.innerHeight - rect.top + GAP,
    left,
  };
}

export function TruncationPeek() {
  const { t } = useTranslation();
  const [peek, setPeek] = useState<Peek | null>(null);
  const [copied, setCopied] = useState<'idle' | 'copied' | 'failed'>('idle');
  const cardRef = useRef<HTMLDivElement | null>(null);
  const openTimer = useRef<number | null>(null);
  const closeTimer = useRef<number | null>(null);
  const current = useRef<HTMLElement | null>(null);

  const clearTimers = useCallback(() => {
    if (openTimer.current !== null) {
      window.clearTimeout(openTimer.current);
      openTimer.current = null;
    }
    if (closeTimer.current !== null) {
      window.clearTimeout(closeTimer.current);
      closeTimer.current = null;
    }
  }, []);

  const close = useCallback(() => {
    clearTimers();
    current.current = null;
    setPeek(null);
    setCopied('idle');
  }, [clearTimers]);

  const open = useCallback((source: HTMLElement) => {
    current.current = source;
    setCopied('idle');
    setPeek(place(source));
  }, []);

  useEffect(() => {
    const scheduleClose = () => {
      if (current.current === null || closeTimer.current !== null) {
        return;
      }
      closeTimer.current = window.setTimeout(() => {
        closeTimer.current = null;
        close();
      }, PEEK_CLOSE_DELAY_MS);
    };
    const onPointerOver = (event: PointerEvent) => {
      if (
        cardRef.current !== null &&
        event.target instanceof Node &&
        cardRef.current.contains(event.target)
      ) {
        if (closeTimer.current !== null) {
          window.clearTimeout(closeTimer.current);
          closeTimer.current = null;
        }
        return;
      }
      const target = peekTarget(event.target);
      if (target === null) {
        if (openTimer.current !== null) {
          window.clearTimeout(openTimer.current);
          openTimer.current = null;
        }
        scheduleClose();
        return;
      }
      if (target === current.current) {
        if (closeTimer.current !== null) {
          window.clearTimeout(closeTimer.current);
          closeTimer.current = null;
        }
        return;
      }
      if (openTimer.current !== null) {
        window.clearTimeout(openTimer.current);
      }
      openTimer.current = window.setTimeout(() => {
        openTimer.current = null;
        open(target);
      }, PEEK_OPEN_DELAY_MS);
    };
    const onFocusIn = (event: FocusEvent) => {
      if (
        cardRef.current !== null &&
        event.target instanceof Node &&
        cardRef.current.contains(event.target)
      ) {
        return;
      }
      const target = focusPeekTarget(event.target);
      if (target === null) {
        close();
      } else {
        clearTimers();
        open(target);
      }
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && current.current !== null) {
        close();
      }
    };
    const onScroll = (event: Event) => {
      // Scrolling the card's own long text keeps it open; any other scroll moves its anchor.
      if (
        cardRef.current !== null &&
        event.target instanceof Node &&
        cardRef.current.contains(event.target)
      ) {
        return;
      }
      if (current.current !== null) {
        close();
      }
    };
    document.addEventListener('pointerover', onPointerOver);
    document.addEventListener('focusin', onFocusIn);
    document.addEventListener('keydown', onKeyDown);
    window.addEventListener('scroll', onScroll, true);
    window.addEventListener('resize', onScroll);
    return () => {
      document.removeEventListener('pointerover', onPointerOver);
      document.removeEventListener('focusin', onFocusIn);
      document.removeEventListener('keydown', onKeyDown);
      window.removeEventListener('scroll', onScroll, true);
      window.removeEventListener('resize', onScroll);
      clearTimers();
    };
  }, [clearTimers, close, open]);

  if (peek === null) {
    return null;
  }
  const copy = async () => {
    const clipboard = typeof navigator === 'undefined' ? undefined : navigator.clipboard;
    try {
      if (clipboard === undefined) {
        throw new Error('no clipboard');
      }
      await clipboard.writeText(peek.text);
      setCopied('copied');
    } catch {
      setCopied('failed');
    }
  };
  return createPortal(
    <div
      ref={cardRef}
      role="group"
      aria-label={t('component.peek.label')}
      className="truncation-peek"
      data-testid="truncation-peek"
      // Position through the CSSOM (CSP style-src allows it, docs/16 §9.9).
      style={{
        left: peek.left,
        top: peek.top ?? undefined,
        bottom: peek.bottom ?? undefined,
      }}
      onPointerLeave={() => {
        closeTimer.current ??= window.setTimeout(() => {
          closeTimer.current = null;
          close();
        }, PEEK_CLOSE_DELAY_MS);
      }}
    >
      <p
        className={`truncation-peek__text${peek.mono ? ' truncation-peek__text--mono' : ''}`}
        data-testid="truncation-peek-text"
      >
        {peek.text}
      </p>
      <div className="truncation-peek__actions">
        <button
          type="button"
          className="truncation-peek__copy"
          data-testid="truncation-peek-copy"
          onClick={() => {
            void copy();
          }}
        >
          {copied === 'copied'
            ? t('component.codeBlock.copied')
            : copied === 'failed'
              ? t('component.codeBlock.copyFailed')
              : t('component.codeBlock.copy')}
        </button>
      </div>
    </div>,
    document.body,
  );
}
