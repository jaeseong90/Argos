// SPDX-License-Identifier: Apache-2.0
//
// Time composition bar (docs/15 §9.13, ADR-0010 C-265): where the time of a request (or of a set of
// requests) went, as a 100 % bar of SQL, external calls, connection wait and the rest (code). The
// parts are colour-coded with the step type tokens of docs/15 §13.1 (SQL --step-sql, external
// --step-http, connection wait --step-dbc, the rest neutral grey) and never only by colour: the
// bar is an image with an accessible name that lists every part, and screens show a legend with the
// values. clampComposition() makes the parts fit the total (overlapping async work can make
// SQL + external exceed the response time): each part is cut to what is left, the rest is the
// remainder, so the bar never overflows and no value is invented.
import './composition.css';

/** Colour role of a part: a step type token or the neutral rest. */
export type CompositionTone = 'sql' | 'ext' | 'wait' | 'rest';

export interface CompositionInput {
  readonly key: string;
  readonly tone: CompositionTone;
  /** Measured time of the part, ms (negative values count as 0). */
  readonly ms: number;
}

export interface CompositionPart extends CompositionInput {
  /** Share of the total, 0..1. */
  readonly share: number;
}

/**
 * The parts cut to the total in order (each takes at most what the earlier ones left), followed by
 * the remainder as `rest` (omitted when the parts fill the total). A total of 0 or less gives no
 * parts.
 */
export function clampComposition(
  totalMs: number,
  parts: readonly CompositionInput[],
  restKey = 'rest',
): CompositionPart[] {
  if (!Number.isFinite(totalMs) || totalMs <= 0) {
    return [];
  }
  let left = totalMs;
  const out: CompositionPart[] = [];
  for (const part of parts) {
    const ms = Math.min(Math.max(0, Number.isFinite(part.ms) ? part.ms : 0), left);
    left -= ms;
    out.push({ ...part, ms, share: ms / totalMs });
  }
  if (left > 0) {
    out.push({ key: restKey, tone: 'rest', ms: left, share: left / totalMs });
  }
  return out;
}

export interface CompositionBarProps {
  readonly parts: readonly CompositionPart[];
  /** Accessible name: every part with its value (translated by the caller). */
  readonly label: string;
  /** Bar height: `sm` 8px (table rows), `md` 10px (summary), `lg` 14px (detail header). */
  readonly size?: 'sm' | 'md' | 'lg';
  /**
   * Width of the whole bar as a share of its box (0..1), e.g. the request's response time against
   * the slowest of a list; default the full width.
   */
  readonly scale?: number;
  readonly 'data-testid'?: string;
}

/** A horizontal 100 % bar of the parts (an image with `label` as its name). */
export function CompositionBar({
  parts,
  label,
  size = 'md',
  scale = 1,
  'data-testid': testId,
}: CompositionBarProps) {
  const width = Math.min(1, Math.max(0, Number.isFinite(scale) ? scale : 1));
  return (
    <span
      className={`composition composition--${size}`}
      role="img"
      aria-label={label}
      data-testid={testId}
    >
      <span className="composition__track" style={{ width: `${String(width * 100)}%` }}>
        {parts.map((part) =>
          part.share <= 0 ? null : (
            <span
              key={part.key}
              className={`composition__part composition__part--${part.tone}`}
              style={{ width: `${String(part.share * 100)}%` }}
              data-part={part.key}
              data-ms={part.ms}
            />
          ),
        )}
      </span>
    </span>
  );
}

/** The legend swatch of a tone (decorative; the legend text names the part). */
export function CompositionSwatch({ tone }: { readonly tone: CompositionTone }) {
  return (
    <span
      className={`composition__swatch composition__part--${tone}`}
      aria-hidden="true"
      data-tone={tone}
    />
  );
}
