// SPDX-License-Identifier: Apache-2.0
//
// A collected or operator-typed name inside an SVG drawing (the topology map, the floor plan, the
// rack elevation; docs/25 SEC-131): one <text> element whose only child is one React text node, so
// `<img onerror>` stays the literal text. Never through innerHTML, a `title` attribute or an
// aria-label built from the value; long names are cut to `maxChars` with an ellipsis (the full
// name is shown as SafeText in the side panel). The ESLint rule argos/untrusted-text allows the
// Untrusted `value` of this component only (eslint-rules/untrusted-text.mjs).
import type { SVGProps } from 'react';

const ELLIPSIS = '…';

export interface SafeSvgTextProps extends Omit<
  SVGProps<SVGTextElement>,
  'children' | 'dangerouslySetInnerHTML' | 'title' | 'href' | 'xlinkHref'
> {
  /** The name; null or undefined draws the missing dash. */
  readonly value: string | null | undefined;
  /** Characters drawn before the ellipsis (default 24). */
  readonly maxChars?: number;
}

/** The text drawn for a value: cut to `maxChars` characters (code points) with an ellipsis. */
export function svgTextOf(value: string | null | undefined, maxChars = 24): string {
  if (value === null || value === undefined || value === '') {
    return '—';
  }
  const chars = Array.from(value);
  return chars.length > maxChars
    ? chars.slice(0, Math.max(1, maxChars - 1)).join('') + ELLIPSIS
    : value;
}

export function SafeSvgText({ value, maxChars = 24, ...rest }: SafeSvgTextProps) {
  return <text {...rest}>{svgTextOf(value, maxChars)}</text>;
}
