// SPDX-License-Identifier: Apache-2.0
//
// Where a searched text occurs in a collected string (SafeText `mark`, UI review round 4: search
// results did not show the matched text). Pure: the string is only cut into pieces, each piece is
// still rendered as a text node by SafeText.

/** Most matches marked in one value (the rest of the value is plain text). */
const MAX_MARKS = 20;

/** A piece of a value: plain text or an occurrence of the searched text. */
export interface MarkPart {
  readonly text: string;
  readonly match: boolean;
}

/**
 * The value cut into plain and matched pieces: case-insensitive occurrences of `query` (trimmed),
 * in order, without overlaps, at most MAX_MARKS. One plain piece when there is nothing to mark,
 * also when lower-casing changes the length (rare scripts: the marks would be misplaced).
 */
export function markParts(value: string, query: string | undefined): MarkPart[] {
  const needle = (query ?? '').trim().toLocaleLowerCase();
  const haystack = value.toLocaleLowerCase();
  if (needle === '' || value === '' || haystack.length !== value.length) {
    return [{ text: value, match: false }];
  }
  const parts: MarkPart[] = [];
  let from = 0;
  for (let marks = 0; marks < MAX_MARKS; marks += 1) {
    const at = haystack.indexOf(needle, from);
    if (at === -1) {
      break;
    }
    if (at > from) {
      parts.push({ text: value.slice(from, at), match: false });
    }
    parts.push({ text: value.slice(at, at + needle.length), match: true });
    from = at + needle.length;
  }
  if (from < value.length) {
    parts.push({ text: value.slice(from), match: false });
  }
  return parts;
}
