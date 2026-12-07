// SPDX-License-Identifier: Apache-2.0
//
// T-UI-098b: the viewer's team filter (ADR-0010 C-284 (3), docs/15 §3.2): "My teams" by default
// for a member of a team, "All teams" otherwise, a stored choice kept while it is valid, a deleted
// team or "My teams" without teams falling back, and the applications a choice keeps.
import { afterEach, describe, expect, it } from 'vitest';

import type { Team } from '../api/teams';
import { untrusted } from '../api/untrusted';

import { resolveTeamFilter, teamAppIds, writeTeamFilter } from './teamFilter';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'SEC-95' };

function team(id: string, mine: boolean, appIds: number[]): Team {
  return {
    id,
    name: untrusted(`team ${id}`),
    description: null,
    member_count: 1,
    mine,
    app_ids: appIds,
  };
}

const A = 'a0000000-0000-4000-8000-000000000001';
const B = 'b0000000-0000-4000-8000-000000000002';

afterEach(() => {
  localStorage.removeItem('argos.ui.teamFilter');
});

describe('T-UI-098b team filter (ADR-0010 C-284 (3))', () => {
  it('defaults to My teams for a member and All teams otherwise', () => {
    expect(resolveTeamFilter(null, [team(A, true, [1])])).toBe('mine');
    expect(resolveTeamFilter(null, [team(A, false, [1])])).toBe('all');
    expect(resolveTeamFilter(null, [])).toBe('all');
    expect(resolveTeamFilter(null, null)).toBe('all');
    // A member whose teams cover no application starts on All teams (empty screens otherwise);
    // an explicit My teams stays.
    expect(resolveTeamFilter(null, [team(A, true, []), team(B, false, [2])])).toBe('all');
    expect(resolveTeamFilter('mine', [team(A, true, [])])).toBe('mine');
  });

  it('keeps a valid stored choice and falls back from a stale one', () => {
    const teams = [team(A, true, [1]), team(B, false, [2])];
    expect(resolveTeamFilter('all', teams)).toBe('all');
    expect(resolveTeamFilter(B, teams)).toBe(B);
    expect(resolveTeamFilter('mine', [team(B, false, [2])])).toBe('all');
    expect(resolveTeamFilter('c0000000-0000-4000-8000-000000000003', teams)).toBe('mine');
  });

  it('keeps the applications of the chosen teams, none for All teams', () => {
    const teams = [team(A, true, [1, 2]), team(B, true, [3]), team(B + 'x', false, [4])];
    expect(teamAppIds('all', teams)).toBeNull();
    expect([...(teamAppIds('mine', teams) ?? [])].sort()).toEqual([1, 2, 3]);
    expect([...(teamAppIds(A, teams) ?? [])]).toEqual([1, 2]);
    expect(teamAppIds(A, null)).toBeNull();
  });

  it('stores the choice under argos.ui.teamFilter', () => {
    writeTeamFilter(B);
    expect(localStorage.getItem('argos.ui.teamFilter')).toBe(B);
  });
});
