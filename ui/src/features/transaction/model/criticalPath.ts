// SPDX-License-Identifier: Apache-2.0
//
// The critical path of a transaction profile (docs/15 §9.13 "임계 경로 강조", ADR-0010 C-265 (3)):
// the chain of steps that decides when the transaction ends, computed in the browser from the
// steps' start and end offsets (the server sends no critical path for a single transaction).
//
// Walk from the end of the transaction backwards: among the children of a span, the child that ends
// last (at or before the current point) is on the path; the point moves to that child's start and
// the next child that ends before it joins the path, and so on; each chosen child is walked the same
// way inside its own interval (clipped to the point it was chosen at). Children that overlap the
// point (parallel work) are clipped and taken too. Point events (STACK captures, ERROR records) and
// SUMMARY steps (summary mode, ADR-0010 C-141: no position on the time axis) are never on the path.
// Pure functions over the server's steps; seq numbers identify the steps.
import type { TransactionStep } from '../data/transactionApi';

import { isPointEventType } from './selfTime';
import { isSummaryStep } from './timeline';
import { buildTree, type RawNode } from './tree';

/** True when the step is an interval of the time axis (it can be on the critical path). */
function onAxis(step: TransactionStep): boolean {
  return !isPointEventType(step.type) && !isSummaryStep(step) && step.elapsed_ms > 0;
}

function endOf(step: TransactionStep): number {
  return step.start_offset_ms + Math.max(0, step.elapsed_ms);
}

/**
 * The seq numbers of the steps on the critical path of a profile whose transaction lasted
 * `elapsedMs` (the end the walk starts from; a step ending later still counts, clipped).
 */
export function criticalPath(
  steps: readonly TransactionStep[],
  elapsedMs: number,
): ReadonlySet<number> {
  const path = new Set<number>();
  const walk = (children: readonly RawNode[], low: number, high: number): void => {
    const candidates = children
      .filter((child) => onAxis(child.step))
      .sort(
        (a, b) =>
          endOf(b.step) - endOf(a.step) ||
          a.step.start_offset_ms - b.step.start_offset_ms ||
          a.step.seq - b.step.seq,
      );
    let cursor = high;
    for (const child of candidates) {
      if (cursor <= low) {
        break;
      }
      const start = child.step.start_offset_ms;
      if (start >= cursor) {
        // Starts after the point the path has reached: it did not delay the end.
        continue;
      }
      path.add(child.step.seq);
      walk(child.children, start, Math.min(endOf(child.step), cursor));
      cursor = start;
    }
  };
  const roots = buildTree(steps);
  const end = Math.max(Math.max(0, elapsedMs), ...steps.filter(onAxis).map((step) => endOf(step)));
  walk(roots, 0, end);
  return path;
}

/** Same SQL executed this many times or more in one request is an N+1 suspect (docs/15 §9.13). */
export const N_PLUS_ONE_MIN = 10;

/**
 * Executions per SQL statement (`sql_id`) in the profile: the sum of the steps' `repeat` (an
 * agent-folded step counts its repeats) and of SQL SUMMARY counts. Statements without a key are
 * not counted.
 */
export function sqlExecutions(steps: readonly TransactionStep[]): ReadonlyMap<string, number> {
  const counts = new Map<string, number>();
  for (const step of steps) {
    const type = step.type.toUpperCase();
    const sqlSummary = type === 'SUMMARY' && step.summary?.step_type.toUpperCase() === 'SQL';
    if ((type !== 'SQL' && !sqlSummary) || step.sql_id === undefined) {
      continue;
    }
    const executions = sqlSummary ? (step.summary?.count ?? 1) : Math.max(1, step.repeat);
    counts.set(step.sql_id, (counts.get(step.sql_id) ?? 0) + executions);
  }
  return counts;
}

/** True when the statement ran N_PLUS_ONE_MIN times or more in the request. */
export function isNPlusOne(executions: ReadonlyMap<string, number>, sqlId: string | undefined) {
  return sqlId !== undefined && (executions.get(sqlId) ?? 0) >= N_PLUS_ONE_MIN;
}
