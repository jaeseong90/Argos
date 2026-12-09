// SPDX-License-Identifier: Apache-2.0
//
// Adapters from the database monitoring API (api/dbm.ts, the generated `Dbm*` types) to the
// screens' view models (ADR-0011 C-306): the only place that knows both shapes, so an API change
// touches this file and api/dbm.ts, not the components. Untrusted strings pass through unchanged;
// an empty collected string (the server's "not reported") becomes null, shown as the missing dash.
import type {
  DbmInstallSql,
  DbmOverview,
  DbmPlan,
  DbmQueryRow,
  DbmSample,
  DbmSetting,
  DbmSettingChange,
} from '../../../api/dbm';
import { untrusted, type Untrusted } from '../../../api/untrusted';

import type { InstallScript } from './collection';
import { parsePlan, planFromNodes, type PlanView } from './planTree';
import {
  ALL_ENGINE_COLUMNS,
  OTHER_SIGNATURE,
  type EngineColumn,
  type QueryMetricRow,
} from './queryMetrics';
import { parseSessionState, type ActiveSessionView } from './sessions';
import type { SettingChange, SettingRow } from './settings';
import { parseWaitGroup, WAIT_GROUPS, type WaitGroupKey, type WaitLoad } from './waitGroups';

const ENGINE_SET: ReadonlySet<string> = new Set(ALL_ENGINE_COLUMNS);

/** A collected string, or null when the server reported it empty. */
export function textOrNull(value: Untrusted | null | undefined): Untrusted | null {
  return value === null || value === undefined || value === '' ? null : value;
}

/** Engine column values by their lower-case names (the API may send either case). */
export function engineValues(
  columns: Readonly<Record<string, number | null>>,
): Partial<Record<EngineColumn, number | null>> {
  const out: Partial<Record<EngineColumn, number | null>> = {};
  for (const [name, value] of Object.entries(columns)) {
    const key = name.toLowerCase();
    if (ENGINE_SET.has(key)) {
      out[key as EngineColumn] = value;
    }
  }
  return out;
}

export function queryRowsOf(rows: readonly DbmQueryRow[]): QueryMetricRow[] {
  return rows.map((row) => ({
    signature: row.other ? OTHER_SIGNATURE : row.signature,
    text: row.text,
    textTruncated: row.truncated,
    procedure: textOrNull(row.procedure),
    database: textOrNull(row.database),
    user: textOrNull(row.user),
    calls: row.calls,
    totalTimeMs: row.total_time_ms,
    rows: row.rows,
    errors: row.errors,
    engine: engineValues(row.columns),
  }));
}

/** The wait load of an overview answer (groups by their fixed key; unknown names count as other). */
export function waitLoadFromOverview(overview: DbmOverview): WaitLoad {
  const ts = overview.buckets;
  const groups = Object.fromEntries(
    WAIT_GROUPS.map((g) => [g, ts.map((): number | null => null)]),
  ) as Record<WaitGroupKey, (number | null)[]>;
  for (const [name, values] of Object.entries(overview.load_by_wait_group)) {
    const group = groups[parseWaitGroup(name)];
    for (let i = 0; i < ts.length; i += 1) {
      const v = values[i];
      if (typeof v === 'number' && Number.isFinite(v)) {
        group[i] = (group[i] ?? 0) + Math.max(0, v);
      }
    }
  }
  return { ts, groups };
}

/**
 * The wait group of a session: `none` (the session reported no wait: on CPU when active, nothing
 * when idle) is no group; anything else is one of the six.
 */
export function sessionWaitGroup(raw: string | null | undefined): WaitGroupKey | null {
  return raw === null || raw === undefined || raw === '' || raw === 'none'
    ? null
    : parseWaitGroup(raw);
}

/** Session rows of an activity snapshot taken at `at` (elapsed times become start times). */
export function sessionsOf(sessions: readonly DbmSample[], at: number): ActiveSessionView[] {
  const start = (elapsed: number | null): number | null =>
    elapsed === null || !Number.isFinite(elapsed) ? null : at - Math.max(0, elapsed);
  return sessions.map((s) => ({
    id: s.session_id,
    database: textOrNull(s.database),
    user: textOrNull(s.user),
    application: textOrNull(s.application),
    client: textOrNull(s.client_addr),
    state: parseSessionState(s.state),
    background: s.background,
    waitGroup: sessionWaitGroup(s.wait_group),
    waitEvent: textOrNull(s.wait_event),
    transactionStart: start(s.transaction_elapsed_ms),
    statementStart: start(s.statement_elapsed_ms),
    stateSince: start(s.state_elapsed_ms ?? s.statement_elapsed_ms),
    signature: s.signature,
    text: s.text,
    textTruncated: s.truncated,
    blockedBy: s.blocked_by.filter((b) => b !== ''),
    app:
      s.matched_app === null
        ? null
        : { appId: s.matched_app.app_id, appName: s.matched_app.app_name },
  }));
}

export function settingsOf(rows: readonly DbmSetting[]): SettingRow[] {
  return rows.map((row) => ({
    name: row.name,
    value: row.value,
    unit: textOrNull(row.unit),
    defaultValue: row.default_value,
    source: textOrNull(row.source),
    pendingRestart: row.pending_restart,
    lastChangedAt: row.value_changed_at,
  }));
}

export function settingChangesOf(rows: readonly DbmSettingChange[]): SettingChange[] {
  return rows
    .filter((row) => Number.isFinite(row.changed_at))
    .map((row) => ({
      name: row.name,
      at: row.changed_at,
      from: row.old_value,
      to: row.new_value,
    }));
}

/**
 * The setup script of the answer. The server writes the reasons, the account to run as and the
 * notes itself, but they carry names the operator typed (account, databases): the screen shows
 * every part of the script as text, like the statements.
 */
export function installScriptOf(answer: DbmInstallSql): InstallScript {
  return {
    steps: answer.steps.map((step) => ({
      purpose: untrusted(step.purpose),
      sql: step.sql,
      connectAs: untrusted(step.connect_as),
      database: textOrNull(step.database),
      requiredFor: step.required_for,
    })),
    notes: answer.notes.map((note) => untrusted(note)),
  };
}

/**
 * The tree of a stored plan: the screen's own reading of the engine document (all its properties),
 * else the server's node rows (operation, object, index, rows, cost); null when neither reads.
 */
export function planViewOf(plan: DbmPlan): PlanView | null {
  return parsePlan(plan.format, plan.plan) ?? planFromNodes(plan.nodes, plan.format);
}
