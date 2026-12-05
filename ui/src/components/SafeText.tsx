// SPDX-License-Identifier: Apache-2.0
//
// Collected strings (service names, URLs, SQL, exception messages, header values, user ids, ...;
// docs/16 §9.1, src/security/untrusted.md) reach the DOM only through SafeText, SafeLink and
// CodeBlock (SEC-60, SEC-61, docs/15 §6.6). SafeText renders the value as one React text node:
// no markup is ever built from it, so `<img onerror>` stays the literal text "<img onerror>". The
// server's marker of an unresolved name (`<unknown:hash>`) renders as "Unnamed · #<short key>"
// (UnresolvedName). `mark` wraps a searched text in <mark>: the value is cut into text nodes only.
import { useTranslation } from 'react-i18next';

import { MISSING_DASH } from '../utils/missing';

import { markParts } from './markParts';
import { UnresolvedName, unresolvedNameId } from './UnresolvedName';

import './safe.css';

/** Longest text rendered as is; longer values end in an ellipsis. */
export const SAFE_TEXT_MAX_CHARS = 4096;
const ELLIPSIS = '…';

export interface SafeTextProps {
  /** The collected string. null/undefined render the missing dash with the "No data" tooltip. */
  readonly value: string | null | undefined;
  /** Lines shown before clamping with an ellipsis (CSS line clamp); 0 = no clamp. Default 1. */
  readonly maxLines?: number;
  /** Monospace font (SQL, ids, paths). */
  readonly mono?: boolean;
  /**
   * Offer the full value when the text is clipped (TruncationPeek: a card with the whole text and
   * a copy button on hover or focus, ADR-0010 C-283 (3)). Default true; false where the full value
   * is shown elsewhere. Collected values never go into a `title` attribute.
   */
  readonly peek?: boolean;
  readonly className?: string;
  /**
   * A searched text to mark in the value (UI review round 4): its case-insensitive occurrences
   * are wrapped in <mark>. The value is only cut into text nodes; no markup is built from it.
   */
  readonly mark?: string | undefined;
  readonly 'data-testid'?: string;
}

function truncate(value: string, max: number): string {
  return value.length > max ? value.slice(0, max) + ELLIPSIS : value;
}

/**
 * Renders a collected string as a text node with an optional line clamp; a clipped value opens
 * its full text in the truncation peek. Never pass the value to anything that parses markup (SEC-60).
 */
export function SafeText({
  value,
  maxLines = 1,
  mono = false,
  peek = true,
  className,
  mark,
  'data-testid': testId,
}: SafeTextProps) {
  const { t } = useTranslation();
  if (value === null || value === undefined) {
    return (
      <span
        className="safe-text safe-text--missing"
        title={t('component.missing.noData')}
        data-testid={testId}
      >
        {MISSING_DASH}
      </span>
    );
  }
  // The server's `<unknown:hash>` marker is not a name: say so in words (UnresolvedName).
  const unresolved = unresolvedNameId(value);
  if (unresolved !== null) {
    return (
      <UnresolvedName
        id={unresolved}
        className={`safe-text${maxLines === 1 ? ' safe-text--single' : ''}${className === undefined ? '' : ` ${className}`}`}
        data-testid={testId}
      />
    );
  }
  const classes = ['safe-text'];
  if (mono) {
    classes.push('safe-text--mono');
  }
  if (maxLines === 1) {
    classes.push('safe-text--single');
  } else if (maxLines > 1) {
    classes.push('safe-text--clamp');
  }
  if (className !== undefined) {
    classes.push(className);
  }
  return (
    <span
      className={classes.join(' ')}
      // React sets style through the CSSOM, which CSP style-src allows (docs/16 §9.9).
      style={maxLines > 1 ? { WebkitLineClamp: maxLines, lineClamp: maxLines } : undefined}
      data-peek={peek ? undefined : 'off'}
      data-testid={testId}
    >
      {mark === undefined || mark.trim() === ''
        ? truncate(value, SAFE_TEXT_MAX_CHARS)
        : markParts(truncate(value, SAFE_TEXT_MAX_CHARS), mark).map((part, index) =>
            part.match ? (
              <mark key={index} className="safe-text__mark">
                {part.text}
              </mark>
            ) : (
              part.text
            ),
          )}
    </span>
  );
}
