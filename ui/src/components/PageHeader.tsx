// SPDX-License-Identifier: Apache-2.0
//
// The header of a screen (docs/15 §13.1 "글자 위계", ADR-0010 C-271): the one h1 of the screen
// at 20px 700, the same size and position everywhere, followed by meta pills (status, version,
// "IP capture: masked") and the screen's actions on the right; an optional muted line under it.
//
//   <PageHeader title={title} meta={<StatusPill … />}
//     actions={<button className="control-button">…</button>} />
//
// A collected name as the title (service, SQL, host) is passed as <SafeText value=… mono />.
import type { ReactNode } from 'react';

import './surfaces.css';

export interface PageHeaderProps {
  /** The screen title: translated text or a SafeText node. Rendered as the screen's h1. */
  readonly title: ReactNode;
  /** Pills and short facts right after the title. */
  readonly meta?: ReactNode;
  /** Buttons and links at the right edge (one primary action per screen at most). */
  readonly actions?: ReactNode;
  /** One muted line under the title row. */
  readonly description?: ReactNode;
  /**
   * Monitoring screens (visual language v2, docs/15 §13.2 "화면 머리"): the description joins the
   * title row as one muted line between the title and the actions (ellipsis when it does not fit,
   * the whole text in its tooltip and for assistive technology), so the first panel starts one or
   * two lines higher. The other screens keep it under the title row.
   */
  readonly inlineDescription?: boolean;
  /** id of the h1 (for aria-labelledby of the screen's main region). */
  readonly titleId?: string;
  readonly className?: string;
  readonly 'data-testid'?: string;
}

/** Screen title row: h1, meta pills, actions. */
export function PageHeader({
  title,
  meta,
  actions,
  description,
  inlineDescription = false,
  titleId,
  className,
  'data-testid': testId,
}: PageHeaderProps) {
  const classes = ['page-header'];
  if (inlineDescription) {
    classes.push('page-header--inline-description');
  }
  if (className !== undefined) {
    classes.push(className);
  }
  return (
    <header className={classes.join(' ')} data-testid={testId}>
      <h1 id={titleId} className="page-header__title">
        {title}
      </h1>
      {meta === undefined ? null : <div className="page-header__meta">{meta}</div>}
      {actions === undefined ? null : <div className="page-header__actions">{actions}</div>}
      {description === undefined ? null : (
        <p
          className="page-header__description"
          title={inlineDescription && typeof description === 'string' ? description : undefined}
        >
          {description}
        </p>
      )}
    </header>
  );
}
