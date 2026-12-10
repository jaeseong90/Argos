// SPDX-License-Identifier: Apache-2.0
//
// Notice (docs/15 §13.1, ADR-0010 C-271): the one style for a message on a screen, replacing the
// four notice styles (partial-result box, left-striped stats banner, yellow explore note, admin
// warning). A 16px line icon, an optional bold title, the text, optional actions and a dismiss
// button. Tones: info, warn, error, success; `muted` is a plain grey line for routine facts ("first
// 1,000 rows", "cut at the limit") that belong in a table toolbar rather than a coloured box.
// No left stripe (§13.1). Collected strings inside go through SafeText.
//
//   <Notice tone="warn" title={partialTitle} actions={<button …/>}>
//     {partialText}
//   </Notice>
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { NavIcon, type NavIconName } from './NavIcon';

import './surfaces.css';

export type NoticeTone = 'info' | 'warn' | 'error' | 'success' | 'muted';

export interface NoticeProps {
  readonly tone?: NoticeTone;
  /** A bold first line (optional). */
  readonly title?: ReactNode;
  readonly children?: ReactNode;
  /** Buttons or links at the right (e.g. "Retry", "Open active transactions"). */
  readonly actions?: ReactNode;
  /** Adds a close button. */
  readonly onDismiss?: () => void;
  /**
   * Announce the notice when it appears: 'polite' (status) or 'assertive' (alert). Default none,
   * for notices that are part of the page from the start.
   */
  readonly live?: 'polite' | 'assertive';
  readonly className?: string;
  readonly 'data-testid'?: string;
  /** The step of a notice that guides through steps (e.g. picking two devices on the map). */
  readonly 'data-step'?: string;
}

const ICONS: Readonly<Record<NoticeTone, NavIconName>> = {
  info: 'notice-info',
  warn: 'notice-warn',
  error: 'notice-error',
  success: 'notice-success',
  muted: 'notice-info',
};

/** A message with an icon; one style for every tone. */
export function Notice({
  tone = 'info',
  title,
  children,
  actions,
  onDismiss,
  live,
  className,
  'data-testid': testId,
  'data-step': step,
}: NoticeProps) {
  const { t } = useTranslation();
  const role = live === 'assertive' ? 'alert' : live === 'polite' ? 'status' : undefined;
  return (
    <div
      className={`notice notice--${tone}${className === undefined ? '' : ` ${className}`}`}
      role={role}
      data-tone={tone}
      data-testid={testId}
      data-step={step}
    >
      <span className="notice__icon" aria-hidden="true">
        <NavIcon name={ICONS[tone]} />
      </span>
      <div className="notice__body">
        {title === undefined ? null : <p className="notice__title">{title}</p>}
        {children === undefined ? null : <div className="notice__text">{children}</div>}
      </div>
      {actions === undefined ? null : <div className="notice__actions">{actions}</div>}
      {onDismiss === undefined ? null : (
        <button
          type="button"
          className="notice__dismiss"
          aria-label={t('component.notice.dismiss')}
          onClick={onDismiss}
          data-testid="notice-dismiss"
        >
          <NavIcon name="close" />
        </button>
      )}
    </div>
  );
}
