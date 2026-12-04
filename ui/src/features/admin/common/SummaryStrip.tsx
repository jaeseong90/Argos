// SPDX-License-Identifier: Apache-2.0
//
// The summary strip at the top of an administration list (round 3 review P3 6, an operations
// console): a few counts from the rows the page already has ("11 applications · 4/51 agents up ·
// last data 2 min ago"), each a label and a 22px figure (KpiValue), the ones that need attention
// in their status colour. No request of its own.
import type { ReactNode } from 'react';

import { KpiValue } from '../../../components/KpiValue';

import './admin.css';

export interface SummaryItem {
  readonly key: string;
  readonly label: string;
  /** A count (formatted by KpiValue), or a pre-formatted `text`. */
  readonly value?: number | null;
  readonly text?: string;
  readonly suffix?: string;
  /** A muted line under the figure. */
  readonly note?: ReactNode;
  /** The figure in a status colour (a count that needs attention). */
  readonly tone?: 'default' | 'up' | 'warn' | 'down';
}

export function SummaryStrip({
  label,
  items,
  'data-testid': testId,
}: {
  /** Accessible name of the strip. */
  readonly label: string;
  readonly items: readonly SummaryItem[];
  readonly 'data-testid'?: string;
}) {
  return (
    <section className="admin-summary" aria-label={label} data-testid={testId}>
      <dl className="admin-summary__grid">
        {items.map((item) => (
          <div
            key={item.key}
            className="admin-summary__item"
            data-tone={item.tone ?? 'default'}
            data-testid={`${testId ?? 'admin-summary'}-${item.key}`}
          >
            <dt className="admin-summary__label">{item.label}</dt>
            <dd className="admin-summary__value">
              {item.text === undefined ? (
                <KpiValue value={item.value ?? null} unit="count" />
              ) : (
                <KpiValue
                  text={item.text}
                  {...(item.suffix === undefined ? {} : { suffix: item.suffix })}
                />
              )}
              {item.note === undefined ? null : (
                <span className="admin-summary__note">{item.note}</span>
              )}
            </dd>
          </div>
        ))}
      </dl>
    </section>
  );
}
