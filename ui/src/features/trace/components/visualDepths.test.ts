// SPDX-License-Identifier: Apache-2.0
//
// The drawn indent of the trace rows (round 3 review P3 4): a callee transaction hangs one step
// under its caller's HTTP step row; the tree levels (aria-level) stay as they are.
import { describe, expect, it } from 'vitest';

import type { TraceRow } from '../model/traceTree';

import { visualDepths } from './TraceTimeline';

function row(
  kind: TraceRow['kind'],
  key: string,
  level: number,
  parentKey: string | null,
  called = false,
): TraceRow {
  return {
    kind,
    key,
    level,
    parentKey,
    item: { gap: called ? { callerStepMs: 10, calleeMs: 8 } : null },
  } as unknown as TraceRow;
}

describe('visualDepths', () => {
  it('nests a callee under its call row and its children one step further', () => {
    const rows = [
      row('tx', 'root', 1, null),
      row('call', 'call:b', 2, 'root'),
      row('tx', 'b', 2, 'root', true),
      row('external', 'ext', 3, 'b'),
      row('tx', 'c', 2, 'root'),
    ];
    const depths = visualDepths(rows);
    expect(rows.map((r) => [r.key, depths.get(r.key)])).toEqual([
      ['root', 0],
      ['call:b', 1],
      ['b', 2],
      ['ext', 3],
      ['c', 1],
    ]);
    // The tree levels are untouched: the call row and its callee share one level.
    expect(rows[1]?.level).toBe(rows[2]?.level);
  });
});
