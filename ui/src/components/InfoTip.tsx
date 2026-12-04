// SPDX-License-Identifier: Apache-2.0
//
// InfoTip (docs/15 §13.1 "문구", ADR-0010 C-271): a small muted info icon whose tooltip carries a
// developer-level explanation that used to be body text ("Source: raw data", the raw-window
// sentence, why previous/next is unavailable). The explanation is also in the accessibility tree
// (a visually hidden description of the button), so screen readers and keyboard users get it
// without hovering. Collected strings inside go through SafeText.
//
//   <InfoTip label={aboutSourceLabel}>{sourceSentence}</InfoTip>
import { useId, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';

import { Hint } from './Hint';
import { NavIcon } from './NavIcon';

import './infoTip.css';

export interface InfoTipProps {
  /** The explanation shown in the tooltip (and read as the button's description). */
  readonly children: ReactNode;
  /** Accessible name of the icon button; default "More information". */
  readonly label?: string;
  readonly placement?: 'top' | 'bottom' | 'left' | 'right';
  readonly className?: string;
  readonly 'data-testid'?: string;
}

/** A muted (i) icon with a tooltip explanation. */
export function InfoTip({
  children,
  label,
  placement = 'top',
  className,
  'data-testid': testId,
}: InfoTipProps) {
  const { t } = useTranslation();
  const id = useId();
  return (
    <span
      className={className === undefined ? 'info-tip' : `info-tip ${className}`}
      data-testid={testId}
    >
      <Hint title={children} placement={placement}>
        <button
          type="button"
          className="info-tip__button"
          aria-label={label ?? t('component.infoTip.label')}
          aria-describedby={id}
        >
          <NavIcon name="notice-info" />
        </button>
      </Hint>
      <span id={id} className="visually-hidden">
        {children}
      </span>
    </span>
  );
}
