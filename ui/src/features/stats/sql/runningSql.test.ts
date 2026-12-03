// SPDX-License-Identifier: Apache-2.0
//
// T-UI-052: "running now" of the SQL statistics (docs/15 §9.13, ADR-0010 C-265 (4)): the requests
// of an active snapshot in state SQL grouped by statement, with count, longest elapsed time and
// instances, and the "possible lock wait" rule (≥ 3 concurrent requests and ≥ 3 s, both bounds
// included). Other states never count.
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';
import { activeInstance, activeItem, activeSnapshot } from '../../active/testing/fixtures';

import { isLockWait, runningSql } from './runningSql';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U06' };

const SELECT = 'SELECT * FROM stock WHERE item = ? FOR UPDATE';
const UPDATE = 'UPDATE orders SET status = ? WHERE id = ?';

function sql(instance: number, tx: string, elapsed: number, text: string | null) {
  return activeItem(instance, tx, elapsed, {
    state: 'SQL',
    state_detail: text === null ? null : untrusted(text),
  });
}

describe('T-UI-052 running SQL of the active snapshot', () => {
  it('T-UI-052 groups the SQL requests by statement with count, longest and instances', () => {
    const snapshot = activeSnapshot(
      [activeInstance(1, 'order-1'), activeInstance(2, 'order-2'), activeInstance(3, null)],
      [
        sql(1, '101', 3200, SELECT),
        sql(2, '201', 900, SELECT),
        sql(2, '202', 4100, SELECT),
        sql(1, '102', 500, UPDATE),
        sql(3, '301', 200, null),
        activeItem(1, '103', 9000, { state: 'HTTP', state_detail: untrusted('pay.example') }),
        activeItem(2, '203', 9000),
      ],
    );
    const running = runningSql(snapshot);
    expect(running.requests).toBe(5);
    expect(running.groups.map((group) => [group.sql, group.count, group.longestMs])).toEqual([
      [SELECT, 3, 4100],
      [UPDATE, 1, 500],
      [null, 1, 200],
    ]);
    expect(running.groups[0]?.instances).toEqual([
      { instanceId: 2, name: 'order-2', count: 2 },
      { instanceId: 1, name: 'order-1', count: 1 },
    ]);
    expect(running.groups[2]?.instances).toEqual([{ instanceId: 3, name: null, count: 1 }]);
    expect(running.groups.map((group) => group.lockWait)).toEqual([true, false, false]);
  });

  it('T-UI-052 suspects a lock wait from 3 requests and 3 s, bounds included', () => {
    expect(isLockWait(3, 3000)).toBe(true);
    expect(isLockWait(2, 60_000)).toBe(false);
    expect(isLockWait(10, 2999)).toBe(false);
  });

  it('T-UI-052 is empty without a snapshot or without SQL requests, and reads the state in any case', () => {
    expect(runningSql(null)).toEqual({ groups: [], requests: 0 });
    const snapshot = activeSnapshot(
      [activeInstance(1, 'order-1')],
      [activeItem(1, '101', 4000), activeItem(1, '102', 200, { state: 'sql' })],
    );
    const running = runningSql(snapshot);
    expect(running.requests).toBe(1);
    expect(running.groups[0]?.sql).toBeNull();
  });
});
