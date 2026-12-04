// SPDX-License-Identifier: Apache-2.0
//
// The identifying names of the statistics tables, laid out so that the part that tells rows apart
// comes first (round 3 review P1 2): an exception class shows its simple name first and its
// package after it, muted ("HttpServerErrorException  org.springframework.web.client"); a host of
// an external call shows its scheme as a muted prefix ("https://" + "api-05.partner.example:443")
// so that the host itself is what is cut last. Both parts are collected text (SafeText).
import type { ReactNode } from 'react';

import { SafeText } from '../../../components/SafeText';

const JAVA_NAME = /^[\p{L}_$][\p{L}\p{N}_$]*(?:\.[\p{L}_$][\p{L}\p{N}_$]*)+$/u;

/**
 * An exception class as its simple name and its package (null without a package). The parts keep
 * the type of the value (a collected string stays Untrusted and goes to SafeText only).
 */
export function splitClassName<T extends string>(
  fqcn: T,
): { readonly simple: T; readonly pkg: T | null } {
  const dot = fqcn.lastIndexOf('.');
  // Only a Java binary name (identifiers joined by dots) is split; any other text stays whole.
  if (dot <= 0 || !JAVA_NAME.test(fqcn)) {
    return { simple: fqcn, pkg: null };
  }
  return { simple: fqcn.slice(dot + 1) as T, pkg: fqcn.slice(0, dot) as T };
}

const SCHEME = /^([a-z][a-z0-9+.-]*:\/\/)(.+)$/i;

/** A host as its scheme ("https://", null without one) and the rest ("api.example:443"). */
export function splitScheme<T extends string>(
  host: T,
): { readonly scheme: T | null; readonly rest: T } {
  const match = SCHEME.exec(host);
  if (match === null) {
    return { scheme: null, rest: host };
  }
  return { scheme: (match[1] ?? null) as T | null, rest: (match[2] ?? host) as T };
}

/**
 * An exception class: the simple name (in `link` when given) and the package after it, muted;
 * `after` sits between the two (badges belong to the name). A render function (not a component)
 * so that the collected value is only ever handed to SafeText (argos/untrusted-text).
 */
export function renderClassName(
  value: string | null,
  options: {
    /** Wraps the simple name (a SafeLink). */
    readonly link?: (name: ReactNode) => ReactNode;
    readonly after?: ReactNode;
  } = {},
): ReactNode {
  if (value === null) {
    return <SafeText value={null} />;
  }
  const { simple, pkg } = splitClassName(value);
  const name = <SafeText value={simple} mono className="stats-name__main" />;
  return (
    <span className="stats-name" data-testid="stats-class-name">
      {options.link === undefined ? name : options.link(name)}
      {options.after}
      {pkg === null ? null : <SafeText value={pkg} mono className="stats-name__muted" />}
    </span>
  );
}

/** A host with its scheme as a muted prefix; the host itself in `link` when given. */
export function renderHostName(
  value: string | null,
  options: { readonly link?: (name: ReactNode) => ReactNode } = {},
): ReactNode {
  if (value === null) {
    return <SafeText value={null} />;
  }
  const { scheme, rest } = splitScheme(value);
  const name = <SafeText value={rest} mono className="stats-name__main" />;
  return (
    <span className="stats-name stats-name--host">
      {scheme === null ? null : (
        <SafeText value={scheme} mono showTitle={false} className="stats-name__prefix" />
      )}
      {options.link === undefined ? name : options.link(name)}
    </span>
  );
}
