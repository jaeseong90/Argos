// SPDX-License-Identifier: Apache-2.0
//
// T-UI-072 (docs/15 §9.13, ADR-0010 C-265 (3)): the critical path of a profile computed in the
// browser from the steps' start and end (the chain that decided when the request ended: last-ending
// child first, then the one ending before its start, recursively; parallel children clipped; point
// events and SUMMARY steps never on it), the SQL executions per statement behind the N+1 badge
// (repeat counts and SQL summaries included, >= 10 is a suspect), and the time composition of the
// header (server totals cut to the response time, connection wait only when present, the rest code).
// Requirements (test/README.md §5): { type: 'req', description: 'F-U02' }
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';
import {
  profileFixture,
  sqlStepFixture,
  stepFixture,
  transactionDetailFixture,
} from '../data/testing/fixtures';

import { distinctStatements, transactionComposition } from './composition';
import { criticalPath, isNPlusOne, N_PLUS_ONE_MIN, sqlExecutions } from './criticalPath';

const method = (seq: number, start: number, elapsed: number, parent = 0) =>
  stepFixture({
    seq,
    type: 'METHOD',
    start_offset_ms: start,
    elapsed_ms: elapsed,
    parent_seq: parent,
    name: untrusted(`m${String(seq)}`),
  });

describe('T-UI-072 critical path (docs/15 §9.13 "임계 경로 강조")', () => {
  it('follows the chain that ends the request, not the longest single step', () => {
    // 1: 0..300, 2: 300..900 (with child 3: 350..850), 4: 100..250 overlaps 1 and ends earlier.
    const steps = [
      method(1, 0, 300),
      method(2, 300, 600),
      method(3, 350, 500, 2),
      method(4, 100, 150),
    ];
    const path = criticalPath(steps, 1000);
    expect([...path].sort()).toEqual([1, 2, 3]);
  });

  it('walks inside a chosen step and clips a parallel child at the point reached', () => {
    // Children of 1 (0..1000): 2 ends at 1000, 3 runs in parallel 0..800 and overlaps 2's start.
    const steps = [method(1, 0, 1000), method(2, 600, 400, 1), method(3, 0, 800, 1)];
    const path = criticalPath(steps, 1000);
    expect(path.has(1)).toBe(true);
    expect(path.has(2)).toBe(true);
    // 3 ends after 2 starts: clipped and taken (it occupies the time before 2).
    expect(path.has(3)).toBe(true);
  });

  it('a step starting after the point reached is not on the path', () => {
    // 3 ends last (960), then 2 ends before 3 starts, then 1 ends where 2 starts.
    const steps = [method(1, 0, 100), method(2, 100, 800), method(3, 950, 10)];
    const path = criticalPath(steps, 1000);
    expect([...path].sort()).toEqual([1, 2, 3]);
    const late = criticalPath([method(1, 0, 900), method(2, 200, 100)], 1000);
    // 2 lies inside 1's time and ends before 1: never reached once the point moved to 1's start.
    expect([...late]).toEqual([1]);
  });

  it('point events (STACK, ERROR) and SUMMARY steps are never on the path', () => {
    const steps = [
      method(1, 0, 500),
      stepFixture({ seq: 2, type: 'STACK', start_offset_ms: 600, elapsed_ms: 0 }),
      stepFixture({ seq: 3, type: 'ERROR', start_offset_ms: 700, elapsed_ms: 0 }),
      stepFixture({
        seq: 4,
        type: 'SUMMARY',
        start_offset_ms: 0,
        elapsed_ms: 900,
        summary: { count: 10, failures: 0, max_ms: 90, step_type: 'SQL', total_ms: 900 },
      }),
    ];
    expect([...criticalPath(steps, 1000)]).toEqual([1]);
  });

  it('an orphan step is walked under the transaction; no steps give an empty path', () => {
    expect([...criticalPath([method(5, 0, 400, 99)], 400)]).toEqual([5]);
    expect(criticalPath([], 100).size).toBe(0);
  });
});

describe('T-UI-072 N+1 executions per statement', () => {
  it('counts repeats and SQL summaries per sql_id; 10 or more is a suspect', () => {
    const steps = [
      sqlStepFixture(1, { sql_id: '11', repeat: 4 }),
      sqlStepFixture(2, { sql_id: '11', repeat: 1 }),
      sqlStepFixture(3, { sql_id: '22' }),
      stepFixture({
        seq: 4,
        type: 'SUMMARY',
        sql_id: '11',
        summary: { count: 5, failures: 0, max_ms: 3, step_type: 'SQL', total_ms: 10 },
      }),
      stepFixture({ seq: 5, type: 'METHOD', name_id: '11' }),
    ];
    const executions = sqlExecutions(steps);
    expect(executions.get('11')).toBe(10);
    expect(executions.get('22')).toBe(1);
    expect(isNPlusOne(executions, '11')).toBe(true);
    expect(isNPlusOne(executions, '22')).toBe(false);
    expect(isNPlusOne(executions, undefined)).toBe(false);
    expect(N_PLUS_ONE_MIN).toBe(10);
  });
});

describe('T-UI-072 time composition of the detail header', () => {
  it('SQL, external, connection wait and code add up to the response time', () => {
    const parts = transactionComposition(
      transactionDetailFixture({
        elapsed_ms: 3120,
        sql: { count: 56, time_ms: 1400, wait_ms: 120 },
        ext: { count: 1, time_ms: 660 },
      }),
    );
    expect(parts.map((p) => [p.key, p.ms])).toEqual([
      ['sql', 1400],
      ['ext', 660],
      ['wait', 120],
      ['code', 940],
    ]);
    expect(parts.reduce((sum, p) => sum + p.share, 0)).toBeCloseTo(1);
  });

  it('no connection wait part without wait; overlapping calls are cut to the response time', () => {
    const parts = transactionComposition(
      transactionDetailFixture({
        elapsed_ms: 100,
        sql: { count: 2, time_ms: 80, wait_ms: 0 },
        ext: { count: 1, time_ms: 70 },
      }),
    );
    expect(parts.map((p) => [p.key, p.ms])).toEqual([
      ['sql', 80],
      ['ext', 20],
    ]);
    expect(transactionComposition(transactionDetailFixture({ elapsed_ms: 0 }))).toEqual([]);
  });

  it('counts distinct statements of the profiled SQL steps', () => {
    expect(
      distinctStatements(
        profileFixture({
          steps: [
            sqlStepFixture(1, { sql_id: '1' }),
            sqlStepFixture(2, { sql_id: '1' }),
            sqlStepFixture(3, { sql_id: '2' }),
          ],
        }).steps,
      ),
    ).toBe(2);
    expect(distinctStatements([stepFixture({ seq: 1, type: 'METHOD' })])).toBeNull();
  });
});
