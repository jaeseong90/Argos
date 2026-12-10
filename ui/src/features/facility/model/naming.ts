// SPDX-License-Identifier: Apache-2.0
//
// Rack names of the floor plan editor (docs/26 4.3, 4.4, ADR-0011 C-328): the rack row rule
// (prefix + row letter or number + a number of fixed digits, `A01` .. `A10`), the row letters of a
// room template (A .. Z, AA ..), the next free names of copied racks (the trailing number goes up;
// with a known prefix it continues after the highest number in use) and the checks the server
// applies to a name (1 to 32 characters, unique in the room ignoring case, not starting with `~`,
// no control character).
import { hasControlCharacter } from '../../../state/urlState';

/** Most characters of a rack name (V040 `facility_racks.name`). */
export const RACK_NAME_MAX = 32;
/** Most digits of the number part of a generated name. */
export const NAME_DIGITS_MAX = 4;

export interface SplitName {
  /** Everything before the trailing number (the whole name when there is none). */
  readonly stem: string;
  /** The trailing number, or null. */
  readonly number: number | null;
  /** How many digits the trailing number was written with (0 when there is none). */
  readonly digits: number;
}

/** A name split into its stem and trailing number (`A09` → `A`, 9, 2 digits). */
export function splitName(name: string): SplitName {
  const match = /^(.*?)(\d{1,9})$/.exec(name);
  if (match === null) return { stem: name, number: null, digits: 0 };
  const digits = match[2] ?? '';
  return { stem: match[1] ?? '', number: Number(digits), digits: digits.length };
}

/** A stem and a number written with at least `digits` digits (`A`, 3, 2 → `A03`). */
export function formatName(stem: string, number: number, digits: number): string {
  const text = String(number).padStart(Math.max(1, digits), '0');
  const room = RACK_NAME_MAX - text.length;
  return `${stem.slice(0, Math.max(0, room))}${text}`;
}

/** The name of rack `n` of a row: prefix + row label + n with `digits` digits. */
export function rackName(prefix: string, row: string, digits: number, n: number): string {
  return formatName(`${prefix}${row}`, n, digits);
}

/** The label of row `index` of a template: A .. Z, then AA, AB, ... */
export function rowLabel(index: number): string {
  let n = Math.max(0, Math.floor(index));
  let out = '';
  do {
    out = String.fromCharCode(65 + (n % 26)) + out;
    n = Math.floor(n / 26) - 1;
  } while (n >= 0);
  return out;
}

/**
 * The names of copies of `sources`, none of them in `taken` (compared ignoring case) nor among
 * each other: the trailing number goes up from the highest number the same stem already has
 * (`A03` with `A01` .. `A10` in the room → `A11`); a name without a number gets `-2`, `-3`, ...
 */
export function nextNames(taken: Iterable<string>, sources: readonly string[]): string[] {
  const used = new Set<string>();
  const highest = new Map<string, number>();
  for (const name of taken) {
    used.add(name.toLowerCase());
    const split = splitName(name);
    if (split.number !== null) {
      const key = split.stem.toLowerCase();
      highest.set(key, Math.max(highest.get(key) ?? 0, split.number));
    }
  }
  return sources.map((source) => {
    const split = splitName(source);
    const stem = split.number === null ? `${source}-` : split.stem;
    const digits = split.number === null ? 1 : split.digits;
    const key = stem.toLowerCase();
    let n = Math.max(highest.get(key) ?? 1, split.number ?? 1) + 1;
    let name = formatName(stem, n, digits);
    while (used.has(name.toLowerCase())) {
      n += 1;
      name = formatName(stem, n, digits);
    }
    used.add(name.toLowerCase());
    highest.set(key, n);
    return name;
  });
}

export type NameProblem = 'required' | 'tooLong' | 'tilde' | 'control' | 'taken';

/**
 * Why a rack name is refused (null: it is fine): empty, longer than 32 characters, starting with
 * `~` (kept for the server's own temporary names), with a control character, or used by another
 * rack of the room (`others`, compared ignoring case).
 */
export function nameProblem(name: string, others: Iterable<string>): NameProblem | null {
  if (name.trim() === '') return 'required';
  if (Array.from(name).length > RACK_NAME_MAX) return 'tooLong';
  if (name.startsWith('~')) return 'tilde';
  if (hasControlCharacter(name)) return 'control';
  const lower = name.toLowerCase();
  for (const other of others) {
    if (other.toLowerCase() === lower) return 'taken';
  }
  return null;
}
