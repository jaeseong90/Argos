// SPDX-License-Identifier: Apache-2.0
//
// A small copy button right after a value (design round 5, ADR-0010 C-283 functional UX): the
// transaction id, trace id or request URL an operator pastes into a ticket, a log search or a
// chat. Icon only (16px line icon), named "Copy <what>" for assistive technology and as its
// tooltip (translated text, never the value); the result is announced in a polite live region
// next to it and shown briefly as a check. The value is written with the Clipboard API only.
//
//   <SafeText value={detail.tx_id} mono /> <CopyValueButton value={detail.tx_id} label={t('tx:nav.copyIdLabel')} />
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';

import { NavIcon } from './NavIcon';

import './controls.css';

/** How long the copied / failed state shows, ms. */
const FEEDBACK_MS = 2000;

export interface CopyValueButtonProps {
  /** The text written to the clipboard (may be collected data; it is never rendered here). */
  readonly value: string;
  /** Translated name of what is copied ("transaction ID"), for the button's name and the result. */
  readonly label: string;
  readonly className?: string;
  readonly 'data-testid'?: string;
}

export function CopyValueButton({
  value,
  label,
  className,
  'data-testid': testId,
}: CopyValueButtonProps) {
  const { t } = useTranslation();
  const [state, setState] = useState<'idle' | 'copied' | 'failed'>('idle');
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  useEffect(
    () => () => {
      if (timer.current !== undefined) {
        clearTimeout(timer.current);
      }
    },
    [],
  );
  const finish = (next: 'copied' | 'failed'): void => {
    setState(next);
    if (timer.current !== undefined) {
      clearTimeout(timer.current);
    }
    timer.current = setTimeout(() => {
      setState('idle');
    }, FEEDBACK_MS);
  };
  const copy = (): void => {
    const clipboard = typeof navigator === 'undefined' ? undefined : navigator.clipboard;
    if (clipboard === undefined) {
      finish('failed');
      return;
    }
    clipboard.writeText(value).then(
      () => {
        finish('copied');
      },
      () => {
        finish('failed');
      },
    );
  };
  const name = t('component.codeBlock.copyValue', { label });
  return (
    <span className={`copy-value${className === undefined ? '' : ` ${className}`}`}>
      <button
        type="button"
        className="control-button control-button--dense control-button--icon copy-value__button"
        aria-label={name}
        title={name}
        onClick={copy}
        data-testid={testId}
        data-copy-state={state}
      >
        <span className={state === 'copied' ? 'copy-value__done' : undefined} aria-hidden="true">
          <NavIcon name={state === 'copied' ? 'notice-success' : 'copy'} />
        </span>
      </button>
      <span
        className="visually-hidden"
        role="status"
        aria-live="polite"
        data-testid={testId === undefined ? undefined : `${testId}-status`}
      >
        {state === 'copied'
          ? t('component.codeBlock.copiedValue', { label })
          : state === 'failed'
            ? t('component.codeBlock.copyValueFailed', { label })
            : ''}
      </span>
    </span>
  );
}
