// SPDX-License-Identifier: Apache-2.0
//
// Error issue status on the error screens (docs/15 §9.7, ADR-0010 C-266): what a group's status
// shows (the chip and the regressed badge) and which actions an operator gets. The server decides
// the status on read (`status`, `regressed`: a resolved group that occurred again after it was
// resolved, in the resolved version or later when one is set, is regressed and open again); the
// UI never recomputes it. Actions:
//
//   open (never set or reopened)  → Resolve, Ignore
//   regressed (open again)        → Resolve again, Keep open, Ignore
//   resolved                      → Reopen
//   ignored                       → Stop ignoring (reopen)
import type { IssueStatus } from '../../../../api/errorIssues';
import { roleAtLeast, useAuthStore } from '../../../../state/authStore';

/** The status of a group as the server reports it. */
export interface IssueState {
  readonly status: IssueStatus;
  readonly regressed: boolean;
}

/** What a user can do to a group: the status the action sets and its label key. */
export type IssueAction = 'resolve' | 'ignore' | 'reopen' | 'keepOpen' | 'unignore';

/** The status an action sets. */
export function actionStatus(action: IssueAction): IssueStatus {
  switch (action) {
    case 'resolve':
      return 'resolved';
    case 'ignore':
      return 'ignored';
    case 'reopen':
    case 'keepOpen':
    case 'unignore':
      return 'open';
  }
}

/** The actions of a status, the main one first. */
export function issueActions(state: IssueState): readonly IssueAction[] {
  if (state.regressed) {
    return ['resolve', 'keepOpen', 'ignore'];
  }
  switch (state.status) {
    case 'open':
      return ['resolve', 'ignore'];
    case 'resolved':
      return ['reopen'];
    case 'ignored':
      return ['unignore'];
  }
}

/** The chip of a status: regressed groups show the regressed chip (open again). */
export type IssueChip = 'open' | 'regressed' | 'resolved' | 'ignored';

export function issueChip(state: IssueState): IssueChip {
  return state.regressed ? 'regressed' : state.status;
}

/** Operators and administrators set statuses (docs/16 §7.10); viewers read them. */
export function useCanSetIssueStatus(): boolean {
  const role = useAuthStore((s) => s.role);
  return roleAtLeast(role, 'operator');
}

/** Whether a query key belongs to the error list or detail of an application (cache refresh). */
export function isErrorQueryKey(key: readonly unknown[], appId: number): boolean {
  return (key[0] === 'stats-errors' || key[0] === 'stats-error-detail') && key[1] === appId;
}
