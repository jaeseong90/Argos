// SPDX-License-Identifier: Apache-2.0
//
// The team filter (docs/15 §3.2, §9.1, ADR-0010 C-284 (3)): one viewer choice, "All teams", "My
// teams" or one team, that narrows the application selector, the overview, the alert history of
// every application and the report list to the team's applications (the server intersects it
// with what the user may see; it never widens it). Kept per viewer in this browser
// (`argos.ui.teamFilter`, docs/15 §4.1); without a stored choice a member of a team starts on "My
// teams" when those teams cover at least one application it can see, and everybody else on "All
// teams" (a member of a team without applications would otherwise land on empty screens). A stored
// team that no longer exists, or "My teams" for a user without teams, falls back to that default.
// Storage reads and writes never throw.
import { useMemo, useSyncExternalStore } from 'react';

import { useTeams, type Team } from '../api/teams';

/** The filter: `all` (every team), `mine` (the caller's teams) or one team id. */
export type TeamFilterValue = string;

const listeners = new Set<() => void>();

/** The last choice, for a browser whose storage is unavailable. */
let memory: string | null = null;

function readStored(): string | null {
  try {
    return localStorage.getItem('argos.ui.teamFilter');
  } catch {
    return null;
  }
}

/** Stores the viewer's choice and tells every user of the filter. */
export function writeTeamFilter(value: TeamFilterValue): void {
  memory = value;
  try {
    localStorage.setItem('argos.ui.teamFilter', value);
  } catch {
    // Storage disabled or full: the choice lasts for this page only.
  }
  for (const listener of [...listeners]) {
    listener();
  }
}

function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

function snapshot(): string | null {
  return readStored() ?? memory;
}

/**
 * The effective filter of a stored choice: valid choices stay; otherwise "My teams" for a member of
 * a team whose teams cover an application, "All teams" for anybody else (also while the team list
 * is not known yet: `teams` null). An explicit "My teams" stays even when it covers nothing.
 */
export function resolveTeamFilter(
  stored: string | null,
  teams: readonly Team[] | null,
): TeamFilterValue {
  if (teams === null) {
    return stored === 'all' || stored === null ? 'all' : stored;
  }
  const member = teams.some((team) => team.mine);
  const mineHasApps = teams.some((team) => team.mine && team.app_ids.length > 0);
  if (stored === 'all') {
    return 'all';
  }
  if (stored === 'mine') {
    return member ? 'mine' : 'all';
  }
  if (stored !== null && teams.some((team) => team.id === stored)) {
    return stored;
  }
  return mineHasApps ? 'mine' : 'all';
}

/**
 * The applications a filter keeps (from `GET /teams`, already limited to what the caller sees),
 * or null for "All teams" (no narrowing).
 */
export function teamAppIds(
  value: TeamFilterValue,
  teams: readonly Team[] | null,
): ReadonlySet<number> | null {
  if (value === 'all' || teams === null) {
    return null;
  }
  const chosen = teams.filter((team) => (value === 'mine' ? team.mine : team.id === value));
  return new Set(chosen.flatMap((team) => team.app_ids));
}

export interface TeamFilter {
  /** The effective choice. */
  readonly value: TeamFilterValue;
  /** Stores a new choice. */
  readonly set: (value: TeamFilterValue) => void;
  /** Every team (empty while loading or when there are none). */
  readonly teams: readonly Team[];
  /**
   * Whether the team list request has settled (answered or failed): filtered screens wait for it,
   * so a team member never sees the unfiltered list first.
   */
  readonly ready: boolean;
  /** The `team` query parameter of the filtered APIs; undefined for "All teams". */
  readonly param: string | undefined;
  /** The applications kept, or null for "All teams". */
  readonly appIds: ReadonlySet<number> | null;
}

/** The viewer's team filter. */
export function useTeamFilter(): TeamFilter {
  const stored = useSyncExternalStore(subscribe, snapshot, () => null);
  const query = useTeams();
  const teams = query.data?.data ?? null;
  return useMemo(() => {
    const value = resolveTeamFilter(stored, teams);
    return {
      value,
      set: writeTeamFilter,
      teams: teams ?? [],
      ready: !query.isPending,
      param: value === 'all' || teams === null ? undefined : value,
      appIds: teamAppIds(value, teams),
    };
  }, [stored, teams, query.isPending]);
}
