// SPDX-License-Identifier: Apache-2.0
//
// The one-line headline at the top of the Services, SQL and service hub screens (ADR-0010 C-271,
// review P3 #1): "p95 441ms, +13% vs the previous 15 min · errors 0.99%, stable · biggest cost:
// <SQL>, 45 min". Each part is computed by the screen from data it already has; this component
// only lays the parts out on one line with a separator. A part's `tone` colours its change words
// (good / bad); figures inside a part are <strong>. Collected names go through SafeText.
import { Fragment, type ReactNode } from 'react';

import './headline.css';

export type HeadlineTone = 'good' | 'bad' | 'neutral';

export interface HeadlinePart {
  readonly key: string;
  readonly content: ReactNode;
}

export interface StatsHeadlineProps {
  /** Accessible name of the region (e.g. "Summary of the selected range"). */
  readonly label: string;
  readonly parts: readonly HeadlinePart[];
  /** 'subtitle': the muted line under key-figure tiles (no frame of its own). */
  readonly variant?: 'strip' | 'subtitle';
  readonly 'data-testid'?: string;
}

/** A coloured change inside a headline part ("+13% vs the previous 15 min"). */
export function HeadlineChange({
  tone,
  children,
}: {
  readonly tone: HeadlineTone;
  readonly children: ReactNode;
}) {
  return (
    <span className="stats-headline__change" data-tone={tone}>
      {children}
    </span>
  );
}

/**
 * Splits a translated template at its `[[slot]]` markers and puts the given nodes in their place
 * ("[[count]] requests" / "요청 [[count]]건"), so the word order stays the translator's while the
 * figures are bold elements and collected names SafeText nodes (never interpolated strings).
 */
export function fillSlots(
  template: string,
  slots: Readonly<Record<string, ReactNode>>,
): ReactNode[] {
  return template.split(/\[\[(\w+)\]\]/).map((part, index) => (
    // The parts of one template never reorder: the index is a stable key.
    <Fragment key={index}>{index % 2 === 0 ? part : (slots[part] ?? null)}</Fragment>
  ));
}

/** One line of key facts, separated by middle dots; nothing when there are no parts. */
export function StatsHeadline({
  label,
  parts,
  variant = 'strip',
  'data-testid': testId,
}: StatsHeadlineProps) {
  if (parts.length === 0) {
    return null;
  }
  return (
    <section
      className={`stats-headline${variant === 'subtitle' ? ' stats-headline--subtitle' : ''}`}
      aria-label={label}
      data-testid={testId ?? 'stats-headline'}
    >
      <p className="stats-headline__text">
        {parts.map((part, index) => (
          <Fragment key={part.key}>
            {index === 0 ? null : (
              <span className="stats-headline__sep" aria-hidden="true">
                ·
              </span>
            )}
            <span className="stats-headline__part" data-part={part.key}>
              {part.content}
            </span>
          </Fragment>
        ))}
      </p>
    </section>
  );
}
