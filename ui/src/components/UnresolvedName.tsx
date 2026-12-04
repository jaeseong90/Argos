// SPDX-License-Identifier: Apache-2.0
//
// A name the server could not resolve (docs/11 §dictionary: after three requests it shows the key
// as `<unknown:hash>`, DictionaryNames). Users see "Unnamed · #a1b2" in muted italics, never the
// raw marker: the short key (the last four hex digits) tells rows apart (eight timeline rows of
// unresolved SQL no longer read alike) and the full key is in the tooltip for support. SafeText
// renders this for every collected string that is such a marker, so tables, the timeline,
// dependencies and the compare lists all show it the same way.
import { Tooltip } from 'antd';
import { useTranslation } from 'react-i18next';

import './safe.css';

/**
 * The server's marker of an unresolved key: `<unknown:` + 16 hex digits + `>` from the dictionary
 * lookups, or the unsigned decimal key (up to 20 digits) from the map's database and host nodes.
 */
const UNRESOLVED_MARKER = /^<unknown:([0-9a-f]{1,20})>$/i;

/** The key of an unresolved-name marker, or null when the value is an ordinary name. */
export function unresolvedNameId(value: string | null | undefined): string | null {
  if (value === null || value === undefined) {
    return null;
  }
  return UNRESOLVED_MARKER.exec(value)?.[1]?.toLowerCase() ?? null;
}

export interface UnresolvedNameProps {
  /** The key of the marker (hex digits, from unresolvedNameId). */
  readonly id: string;
  readonly className?: string;
  readonly 'data-testid'?: string;
}

/** Digits of the key shown next to "Unnamed": enough to tell the rows of one screen apart. */
const SHORT_KEY_DIGITS = 4;

/** The short form of an unresolved key: its last four hex digits ("a1b2"). */
export function shortUnresolvedKey(id: string): string {
  return id.slice(-SHORT_KEY_DIGITS);
}

/** "Unnamed · #a1b2" in muted italics with the full key in a tooltip. */
export function UnresolvedName({ id, className, 'data-testid': testId }: UnresolvedNameProps) {
  const { t } = useTranslation();
  return (
    <Tooltip title={t('component.unresolvedName.tooltip', { id })}>
      <span
        className={`unresolved-name${className === undefined ? '' : ` ${className}`}`}
        data-unresolved={id}
        data-testid={testId}
      >
        {t('component.unresolvedName.label', { short: shortUnresolvedKey(id) })}
      </span>
    </Tooltip>
  );
}
