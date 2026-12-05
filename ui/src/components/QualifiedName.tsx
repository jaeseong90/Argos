// SPDX-License-Identifier: Apache-2.0
//
// An exception or class name shown by its simple name (readability audit A-08): in a narrow
// column `org.springframework.web.client.ResourceAccessException` read "or…" or "ja…"; the simple
// name `ResourceAccessException` is what tells two errors apart. The package stays in the
// element's text (collapsed to no width on screen), so screen readers read the whole name and the
// truncation peek opens on hover or focus with the full name and a copy button. Names without a
// package render as a plain SafeText. Collected data: text nodes only, never a title attribute.
//
//   <QualifiedName name={row.error_class} mono />
import { SafeText } from './SafeText';
import { unresolvedNameId } from './UnresolvedName';

import './safe.css';

export interface QualifiedNameProps {
  /** The fully qualified name (collected). null/undefined render the missing dash. */
  readonly name: string | null | undefined;
  readonly mono?: boolean;
  readonly className?: string;
  readonly 'data-testid'?: string;
}

/** The package part (up to and including the last '.') and the simple name. */
export function splitQualifiedName(name: string): {
  readonly qualifier: string;
  readonly simple: string;
} {
  const dot = name.lastIndexOf('.');
  // No package, a trailing dot or a leading dot only: nothing worth collapsing.
  if (dot <= 0 || dot === name.length - 1) {
    return { qualifier: '', simple: name };
  }
  return { qualifier: name.slice(0, dot + 1), simple: name.slice(dot + 1) };
}

export function QualifiedName({
  name,
  mono = false,
  className,
  'data-testid': testId,
}: QualifiedNameProps) {
  const parts =
    name === null || name === undefined || unresolvedNameId(name) !== null
      ? null
      : splitQualifiedName(name);
  if (parts === null || parts.qualifier === '') {
    return (
      <SafeText
        value={name}
        mono={mono}
        className={className === undefined ? 'qualified-name' : `qualified-name ${className}`}
        data-testid={testId}
      />
    );
  }
  const classes = ['safe-text', 'safe-text--single', 'safe-text--split', 'qualified-name'];
  if (mono) {
    classes.push('safe-text--mono');
  }
  if (className !== undefined) {
    classes.push(className);
  }
  return (
    <span className={classes.join(' ')} data-testid={testId}>
      <span className="safe-text__cut safe-text__cut--collapsed">{parts.qualifier}</span>
      <span className="safe-text__tail safe-text__tail--shrink">{parts.simple}</span>
    </span>
  );
}
