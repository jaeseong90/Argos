// SPDX-License-Identifier: Apache-2.0
//
// Collection status and setup SQL of a monitored database (docs/21 §5.1, §5.2, ADR-0011 C-306):
// what each collection item can do on this server (available, reduced, unavailable), why, and the
// SQL a DBA runs to fix it. Two failures return empty results instead of errors (SQL Server without
// VIEW SERVER STATE sees only its own session; PostgreSQL without pg_read_all_stats shows
// "<insufficient privilege>"), so the collectors check them and report a reduced item: the screen
// must make "reduced" impossible to miss, next to the SQL that fixes it.
//
// The setup script comes from the server (spi/dbm InstallScript): ordered steps, each with why it
// is needed, who runs it and in which database, the items it enables and its SQL with the password
// as the placeholder `<password>`; Argos never runs it and the screen never asks for a password.
import type { Untrusted } from '../../../api/untrusted';

/** The item statuses of the monitoring API (0 ok, 1 warning, 2 critical, 3 unknown). */
export type ItemStatus = 'ok' | 'warning' | 'critical' | 'unknown';

/** What an item can collect on this server (docs/21 §5.2). */
export type Capability = 'available' | 'reduced' | 'unavailable';

/** The collection items in the order the screens list them (unknown items follow by name). */
export const ITEM_ORDER = [
  'connection',
  'query_metrics',
  'activity',
  'plans',
  'metrics',
  'settings',
  'indexes',
  'deadlocks',
  'cloudwatch',
] as const;

export interface CollectionItem {
  readonly item: string;
  readonly status: ItemStatus;
  /** The capability when the server states it; else derived from the status. */
  readonly capability: Capability | null;
  /** The reason code (integrations:reason.* or dbm:collection.reason.*), or null. */
  readonly reason: string | null;
  readonly lastRunAt: number | null;
  readonly lastOkAt: number | null;
}

/** The capability of an item: the stated one, else ok → available, warning → reduced, critical → unavailable. */
export function capabilityOf(
  item: Pick<CollectionItem, 'status' | 'capability'>,
): Capability | null {
  if (item.capability !== null) {
    return item.capability;
  }
  switch (item.status) {
    case 'ok':
      return 'available';
    case 'warning':
      return 'reduced';
    case 'critical':
      return 'unavailable';
    default:
      return null;
  }
}

/** Engine prefixes of item ids (`pg_query_metrics`, `sqlserver_deadlocks`, ...). */
const ENGINE_ITEM_PREFIX = /^(pg|postgresql|mysql|mssql|sqlserver|oracle)_/;

/** The engine-independent kind of an item id: `pg_query_metrics` → `query_metrics`. */
export function itemKind(item: string): string {
  return item.replace(ENGINE_ITEM_PREFIX, '');
}

/** The items in ITEM_ORDER (by kind), then the others by name. */
export function sortItems<T extends Pick<CollectionItem, 'item'>>(items: readonly T[]): T[] {
  const rank = (item: string): number => {
    const index = (ITEM_ORDER as readonly string[]).indexOf(itemKind(item));
    return index < 0 ? ITEM_ORDER.length : index;
  };
  return [...items].sort((a, b) => rank(a.item) - rank(b.item) || a.item.localeCompare(b.item));
}

/** The worst capability of a set of items (unavailable < reduced < available), or null. */
export function worstCapability(items: readonly CollectionItem[]): Capability | null {
  let worst: Capability | null = null;
  const order: Readonly<Record<Capability, number>> = { unavailable: 0, reduced: 1, available: 2 };
  for (const item of items) {
    const capability = capabilityOf(item);
    if (capability !== null && (worst === null || order[capability] < order[worst])) {
      worst = capability;
    }
  }
  return worst;
}

/** One step of the setup script. */
export interface InstallStep {
  /** Why it is needed (the server's English sentence). */
  readonly purpose: Untrusted;
  /** The statements, with `<password>` where the DBA types the password. */
  readonly sql: Untrusted;
  /** Who runs it ("a superuser", "the rds_superuser master user"). */
  readonly connectAs: Untrusted;
  /** The database to run it in, or null for any. */
  readonly database: Untrusted | null;
  /** The collection items that need it. */
  readonly requiredFor: readonly string[];
}

export interface InstallScript {
  readonly steps: readonly InstallStep[];
  /** What the script cannot do (a restart, a parameter group change). */
  readonly notes: readonly Untrusted[];
}

/** The placeholder the script uses for the monitoring account's password. */
export const PASSWORD_PLACEHOLDER = '<password>';

/** The steps an item needs (the fix SQL of a reduced or unavailable item). */
export function stepsFor(script: InstallScript | null, item: string): InstallStep[] {
  if (script === null) {
    return [];
  }
  const kind = itemKind(item);
  return script.steps.filter((step) =>
    step.requiredFor.some((r) => r === item || itemKind(r) === kind),
  );
}

/**
 * The whole script as one text to copy: each step's SQL after a comment line with why it is
 * needed and who runs it where, in order. Comment lines are SQL line comments (`-- `), which every
 * engine accepts; a newline inside a purpose cannot end the comment early (it is folded).
 */
export function scriptText(
  script: InstallScript,
  header: (step: InstallStep, index: number) => string,
): string {
  return script.steps
    .map((step, i) => {
      const comment = header(step, i)
        .split(/\r?\n/)
        .map((line) => `-- ${line}`)
        .join('\n');
      return `${comment}\n${step.sql.trim()}`;
    })
    .join('\n\n')
    .concat('\n');
}

/** Whether a script still contains the password placeholder (the DBA must replace it). */
export function needsPassword(script: InstallScript): boolean {
  return script.steps.some((step) => step.sql.includes(PASSWORD_PLACEHOLDER));
}
