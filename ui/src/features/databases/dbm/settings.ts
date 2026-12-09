// SPDX-License-Identifier: Apache-2.0
//
// Server settings of a database (docs/21 §1 "설정(서버 파라미터)", §2 dbm_settings, ADR-0011 C-306):
// the values that differ from the engine's built-in default first (what someone changed, the first
// suspect after "it was fine yesterday"), then all of them on request, and the change history.
//
// "Differs" compares the texts the database reports after normalising what engines spell several
// ways: surrounding spaces, case of on/off/true/false/yes/no, numbers written with a decimal point
// or a sign, and the empty value. A setting without a known default is "unknown", never "changed".
import type { Untrusted } from '../../../api/untrusted';

export interface SettingRow {
  readonly name: Untrusted;
  readonly value: Untrusted | null;
  readonly unit: Untrusted | null;
  readonly defaultValue: Untrusted | null;
  /** Where the value comes from (PostgreSQL `source`: configuration file, command line, ...). */
  readonly source: Untrusted | null;
  /** A changed value waits for a restart. */
  readonly pendingRestart: boolean;
  /** When its value last changed, as Argos saw it (epoch ms), or null. */
  readonly lastChangedAt: number | null;
}

export interface SettingChange {
  readonly name: Untrusted;
  readonly at: number;
  readonly from: Untrusted | null;
  readonly to: Untrusted | null;
}

const BOOLEAN_WORDS: Readonly<Record<string, string>> = {
  on: 'true',
  true: 'true',
  yes: 'true',
  off: 'false',
  false: 'false',
  no: 'false',
};

function normalise(value: string | null): string | null {
  if (value === null) {
    return null;
  }
  const trimmed = value.trim();
  if (trimmed === '') {
    return '';
  }
  const lower = trimmed.toLowerCase();
  const word = BOOLEAN_WORDS[lower];
  if (word !== undefined) {
    return word;
  }
  const n = Number(trimmed);
  if (Number.isFinite(n) && /^[+-]?\d+(\.\d+)?([eE][+-]?\d+)?$/.test(trimmed)) {
    return `n:${String(n)}`;
  }
  return lower;
}

/** Whether a setting differs from its default: true, false, or null when the default is unknown. */
export function differsFromDefault(
  row: Pick<SettingRow, 'value' | 'defaultValue'>,
): boolean | null {
  if (row.defaultValue === null) {
    return null;
  }
  return normalise(row.value) !== normalise(row.defaultValue);
}

/** The rows a view shows: the changed ones (or all), matching a name filter, by name. */
export function visibleSettings(
  rows: readonly SettingRow[],
  mode: 'changed' | 'all',
  q = '',
): SettingRow[] {
  const needle = q.trim().toLowerCase();
  return rows
    .filter((row) => mode === 'all' || differsFromDefault(row) === true || row.pendingRestart)
    .filter((row) => needle === '' || row.name.toLowerCase().includes(needle))
    .sort((a, b) => a.name.localeCompare(b.name));
}

/** Counts for the view switch. */
export function settingCounts(rows: readonly SettingRow[]): {
  readonly all: number;
  readonly changed: number;
  readonly pendingRestart: number;
  readonly unknownDefault: number;
} {
  let changed = 0;
  let pending = 0;
  let unknown = 0;
  for (const row of rows) {
    const differs = differsFromDefault(row);
    if (differs === true || row.pendingRestart) {
      changed += 1;
    }
    if (row.pendingRestart) {
      pending += 1;
    }
    if (differs === null) {
      unknown += 1;
    }
  }
  return { all: rows.length, changed, pendingRestart: pending, unknownDefault: unknown };
}

/** The history newest first, within a window when given (epoch ms). */
export function recentChanges(
  changes: readonly SettingChange[],
  from?: number,
  to?: number,
): SettingChange[] {
  return changes
    .filter((c) => (from === undefined || c.at >= from) && (to === undefined || c.at <= to))
    .sort((a, b) => b.at - a.at || a.name.localeCompare(b.name));
}
