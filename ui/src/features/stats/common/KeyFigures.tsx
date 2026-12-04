// SPDX-License-Identifier: Apache-2.0
//
// Key-figure tiles at the top of the analysis screens (round 3 review P3 1): one row of 4-5 tiles,
// each a label, the figure (KpiValue, 22px 700) and one line under it: the change against the
// previous range of the same length (DeltaValue, muted on few samples) or a short muted note. The
// sentence headline that used to stand alone follows as a muted subtitle (only the parts the tiles
// do not show: the biggest item, the biggest rise). Figures come from data the screen already has.
import type { ReactNode } from 'react';

import { KpiValue } from '../../../components/KpiValue';
import type { ValueUnit } from '../../../utils/format';

import './headline.css';

export interface KeyFigure {
  /** Stable key, also the tile's `data-figure`. */
  readonly key: string;
  readonly label: string;
  /** The figure (formatted in `unit`), null for no data. Ignored when `text` is given. */
  readonly value?: number | null;
  readonly unit?: ValueUnit;
  /** A figure formatted by the caller ("3/5"). */
  readonly text?: string;
  readonly measured?: boolean | null;
  /** The line under the figure: a change (DeltaValue) and/or a short muted note. */
  readonly change?: ReactNode;
  readonly note?: ReactNode;
  /** A small trend of the range under the line (Sparkline), when the screen has its series. */
  readonly spark?: ReactNode;
  /** A tile that needs attention (e.g. regressed groups > 0): the figure in the error colour. */
  readonly tone?: 'default' | 'bad';
  readonly 'data-testid'?: string;
}

export interface KeyFiguresProps {
  /** Accessible name of the region ("Summary of the selected range"). */
  readonly label: string;
  readonly figures: readonly KeyFigure[];
  /** The muted sentence under the tiles (StatsHeadline variant="subtitle"). */
  readonly subtitle?: ReactNode;
  readonly 'data-testid'?: string;
}

/** A row of key-figure tiles with an optional muted subtitle. */
export function KeyFigures({
  label,
  figures,
  subtitle,
  'data-testid': testId = 'stats-key-figures',
}: KeyFiguresProps) {
  if (figures.length === 0) {
    return null;
  }
  return (
    <section className="key-figures" aria-label={label} data-testid={testId}>
      <dl className="key-figures__grid" data-count={figures.length}>
        {figures.map((figure) => (
          <div
            key={figure.key}
            className="key-figure"
            data-figure={figure.key}
            data-tone={figure.tone ?? 'default'}
            data-testid={figure['data-testid'] ?? `key-figure-${figure.key}`}
          >
            <dt className="key-figure__label">{figure.label}</dt>
            <dd className="key-figure__body">
              <KpiValue
                value={figure.value ?? null}
                unit={figure.unit ?? 'none'}
                {...(figure.text === undefined ? {} : { text: figure.text })}
                {...(figure.measured === undefined ? {} : { measured: figure.measured })}
                className="key-figure__value"
              />
              {figure.change === undefined && figure.note === undefined ? null : (
                <span className="key-figure__line">
                  {figure.change}
                  {figure.note === undefined ? null : (
                    <span className="key-figure__note">{figure.note}</span>
                  )}
                </span>
              )}
              {figure.spark === undefined || figure.spark === null ? null : (
                <span className="key-figure__spark">{figure.spark}</span>
              )}
            </dd>
          </div>
        ))}
      </dl>
      {subtitle === undefined || subtitle === null ? null : (
        <div className="key-figures__subtitle">{subtitle}</div>
      )}
    </section>
  );
}
