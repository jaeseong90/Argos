// SPDX-License-Identifier: Apache-2.0
//
// Escalation steps of a notification policy (at most 3) and of a team's notification settings (at
// most 2) (ADR-0010 C-285 (3)): when an alert has been FIRING for `after_minutes` without an
// acknowledgement or a recovery, the step's channels, teams and users get an escalation notice
// (critical alerts only unless the step includes warn). The form rows and their checks mirror the
// server's (5 to 1,440 minutes, rising from step to step, 10 channels, 10 teams, 20 users).

/** One step as the editors keep it. */
export interface EscalationRow {
  readonly afterMinutes: string;
  readonly includeWarn: boolean;
  readonly channels: readonly string[];
  readonly teams: readonly string[];
  readonly users: readonly string[];
}

/** The API shape of a step (request and response alike). */
export interface EscalationStepBody {
  readonly after_minutes: number;
  readonly include_warn?: boolean | null;
  readonly channels?: readonly string[] | null;
  readonly teams?: readonly string[] | null;
  readonly users?: readonly string[] | null;
}

export const ESCALATION_LIMITS = {
  policySteps: 3,
  teamSteps: 2,
  minMinutes: 5,
  maxMinutes: 1440,
  channels: 10,
  teams: 10,
  users: 20,
} as const;

export type EscalationError = 'outOfRange' | 'notAscending' | 'tooMany';

/** A new step after the last one (15 minutes later, critical only). */
export function nextRow(rows: readonly EscalationRow[]): EscalationRow {
  const last = rows.at(-1);
  const after = last === undefined ? 15 : Math.min(1440, (Number(last.afterMinutes) || 0) + 15);
  return { afterMinutes: String(after), includeWarn: false, channels: [], teams: [], users: [] };
}

/** The rows of stored steps. */
export function rowsOf(steps: readonly EscalationStepBody[] | null | undefined): EscalationRow[] {
  return (steps ?? []).map((s) => ({
    afterMinutes: String(s.after_minutes),
    includeWarn: s.include_warn === true,
    channels: [...(s.channels ?? [])],
    teams: [...(s.teams ?? [])],
    users: [...(s.users ?? [])],
  }));
}

/** The request body of the rows (call after checkRows). */
export function stepsOf(rows: readonly EscalationRow[]): {
  after_minutes: number;
  include_warn: boolean;
  channels: string[];
  teams: string[];
  users: string[];
}[] {
  return rows.map((r) => ({
    after_minutes: Number(r.afterMinutes),
    include_warn: r.includeWarn,
    channels: [...r.channels],
    teams: [...r.teams],
    users: [...r.users],
  }));
}

/** The problems of the rows by field (`escalation[1].after_minutes`), empty when none. */
export function checkRows(
  rows: readonly EscalationRow[],
  maxSteps: number,
): Record<string, EscalationError> {
  const errors: Record<string, EscalationError> = {};
  if (rows.length > maxSteps) {
    errors.escalation = 'tooMany';
  }
  let last = 0;
  rows.forEach((r, i) => {
    const at = `escalation[${String(i)}]`;
    const minutes = Number(r.afterMinutes);
    if (
      !/^\d{1,4}$/.test(r.afterMinutes.trim()) ||
      minutes < ESCALATION_LIMITS.minMinutes ||
      minutes > ESCALATION_LIMITS.maxMinutes
    ) {
      errors[`${at}.after_minutes`] = 'outOfRange';
    } else if (minutes <= last) {
      errors[`${at}.after_minutes`] = 'notAscending';
    }
    last = Math.max(last, Number.isNaN(minutes) ? last : minutes);
    if (r.channels.length > ESCALATION_LIMITS.channels) {
      errors[`${at}.channels`] = 'tooMany';
    }
    if (r.teams.length > ESCALATION_LIMITS.teams) {
      errors[`${at}.teams`] = 'tooMany';
    }
    if (r.users.length > ESCALATION_LIMITS.users) {
      errors[`${at}.users`] = 'tooMany';
    }
  });
  return errors;
}
