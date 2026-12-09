// SPDX-License-Identifier: Apache-2.0
//
// Status pill of the redesigned monitoring screens (docs/15 §13.1 "상태 알약(● 라벨)", §9.13): a
// dot and a label on the faint tone of the status, optionally followed by the reason ("● Warning ·
// Clock skew"). The label is always text next to the dot, so the colour never carries the meaning
// alone (docs/15 §13). The caller translates the label and the reason (this module uses no
// screen catalog, so the overview and the dashboard can both render it); reasons that come from
// collected data must be passed already rendered as text (SafeText).
import type { ReactNode } from 'react';

import { normalizeStatus } from '../../components/StatusBadge';

import './statusPill.css';

/** The tone of a pill: a status of docs/14 §4.2, or neutral (counts that carry no signal). */
export type PillTone = 'up' | 'warn' | 'down' | 'stale' | 'busy' | 'unknown' | 'neutral';

/** The tone of an API status string (anything outside the four is unknown). */
export function statusTone(status: string | null | undefined): Exclude<PillTone, 'neutral'> {
  switch (normalizeStatus(status)) {
    case 'UP':
      return 'up';
    case 'WARN':
      return 'warn';
    case 'DOWN':
      return 'down';
    case 'STALE':
      return 'stale';
    case 'BUSY':
      return 'busy';
    case 'UNKNOWN':
      return 'unknown';
  }
}

export interface StatusPillProps {
  readonly tone: PillTone;
  readonly label: ReactNode;
  /**
   * Shown after the label, separated by a middle dot. A string reason (translated UI text, never
   * collected data) is also the tooltip of the reason, so a cut reason can still be read.
   */
  readonly reason?: ReactNode;
  /** Without the dot (count pills of the summary). */
  readonly dot?: boolean;
  /** Plain-language explanation (constant UI text, never collected data). */
  readonly description?: string;
  readonly className?: string;
  readonly 'data-testid'?: string;
  readonly 'data-value'?: string;
}

export function StatusPill({
  tone,
  label,
  reason,
  dot = true,
  description,
  className,
  'data-testid': testId,
  'data-value': value,
}: StatusPillProps) {
  return (
    <span
      className={`status-pill status-pill--${tone}${className === undefined ? '' : ` ${className}`}`}
      title={description}
      data-tone={tone}
      data-testid={testId}
      data-value={value}
    >
      {dot ? <span className="status-pill__dot" aria-hidden="true" /> : null}
      <span className="status-pill__label">{label}</span>
      {reason === undefined || reason === null ? null : (
        <span
          className="status-pill__reason"
          title={typeof reason === 'string' ? reason : undefined}
        >
          <span aria-hidden="true"> · </span>
          {reason}
        </span>
      )}
      {description === undefined ? null : <span className="visually-hidden">{description}</span>}
    </span>
  );
}
