// SPDX-License-Identifier: Apache-2.0
//
// Card and Section (docs/15 §13.1 "카드", ADR-0010 C-271): the one way a screen puts data on the
// page canvas. A card is a white block (border, 8px radius, card shadow, 12-16px padding) with an
// optional header (title 14px 700, one muted line, actions on the right) and an optional toolbar
// row under it (a table's row count and column chooser, filters); a status card takes the faint
// tint of its status instead of a coloured stripe. A section is a titled group without a frame.
//
//   <Card title={sqlTitle} actions={<SafeLink …/>} toolbar={<RowCount …/>} flush>
//     <DataTable … />
//   </Card>
//
// Titles and descriptions are translated text or React nodes; a collected name inside one goes
// through SafeText like everywhere else.
import { useId, type ReactNode } from 'react';

import './surfaces.css';

export type CardTone = 'default' | 'up' | 'warn' | 'stale' | 'down';

export interface CardProps {
  /** The card title (h2 by default). Without it the card has no header row. */
  readonly title?: ReactNode;
  /** Heading level of the title: h2 for a card on the page, h3 inside a section. */
  readonly titleAs?: 'h2' | 'h3';
  /** One muted line under the title. */
  readonly description?: ReactNode;
  /** Controls at the right of the header (links, buttons, a select). */
  readonly actions?: ReactNode;
  /** A row between the header and the body (filters, the table's row count and columns). */
  readonly toolbar?: ReactNode;
  /** Status tint of the whole card (docs/15 §13.1): face and border, no stripe. */
  readonly tone?: CardTone;
  /** Body without side and bottom padding: a table or chart edge to edge. */
  readonly flush?: boolean;
  /** 12px padding instead of 16px (dense tiles). */
  readonly compact?: boolean;
  readonly children?: ReactNode;
  readonly className?: string;
  readonly id?: string;
  /** Accessible name when the card has no title (the title names the card otherwise). */
  readonly 'aria-label'?: string;
  readonly 'data-testid'?: string;
}

function classNames(...names: readonly (string | false | undefined)[]): string {
  return names.filter((name): name is string => typeof name === 'string' && name !== '').join(' ');
}

/** A white data card with an optional header, toolbar and status tint. */
export function Card({
  title,
  titleAs: Title = 'h2',
  description,
  actions,
  toolbar,
  tone = 'default',
  flush = false,
  compact = false,
  children,
  className,
  id,
  'aria-label': ariaLabel,
  'data-testid': testId,
}: CardProps) {
  const generated = useId();
  const titleId = id === undefined ? generated : `${id}-title`;
  const hasHeader = title !== undefined || actions !== undefined || description !== undefined;
  return (
    <section
      id={id}
      className={classNames(
        'card',
        tone !== 'default' && `card--${tone}`,
        flush && 'card--flush',
        compact && 'card--compact',
        className,
      )}
      aria-labelledby={title !== undefined && ariaLabel === undefined ? titleId : undefined}
      aria-label={ariaLabel}
      data-tone={tone === 'default' ? undefined : tone}
      data-testid={testId}
    >
      {hasHeader ? (
        <header className="card__header">
          <div className="card__heading">
            {title === undefined ? null : (
              <Title id={titleId} className="card__title">
                {title}
              </Title>
            )}
            {description === undefined ? null : <p className="card__description">{description}</p>}
          </div>
          {actions === undefined ? null : <div className="card__actions">{actions}</div>}
        </header>
      ) : null}
      {toolbar === undefined ? null : <div className="card__toolbar">{toolbar}</div>}
      <div className="card__body">{children}</div>
    </section>
  );
}

export interface SectionProps {
  readonly title: ReactNode;
  readonly titleAs?: 'h2' | 'h3';
  readonly description?: ReactNode;
  readonly actions?: ReactNode;
  readonly children?: ReactNode;
  readonly className?: string;
  readonly id?: string;
  readonly 'data-testid'?: string;
}

/** A titled group without a frame: section title 14px 700, the content below. */
export function Section({
  title,
  titleAs: Title = 'h2',
  description,
  actions,
  children,
  className,
  id,
  'data-testid': testId,
}: SectionProps) {
  const generated = useId();
  const titleId = id === undefined ? generated : `${id}-title`;
  return (
    <section
      id={id}
      className={classNames('section', className)}
      aria-labelledby={titleId}
      data-testid={testId}
    >
      <header className="section__header">
        <div className="section__heading">
          <Title id={titleId} className="section__title">
            {title}
          </Title>
          {description === undefined ? null : <p className="section__description">{description}</p>}
        </div>
        {actions === undefined ? null : <div className="section__actions">{actions}</div>}
      </header>
      {children}
    </section>
  );
}
