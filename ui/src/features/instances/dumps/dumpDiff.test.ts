// SPDX-License-Identifier: Apache-2.0
//
// T-UI-041 (docs/15 §9.8 "두 덤프 비교", ADR-0010 C-266): the comparison model of two thread dumps:
// identity across dumps (id and name; position among nameless-id threads), state count changes,
// threads that kept the same stack (emphasised when BLOCKED, RUNNABLE or on the same transaction;
// idle waiting threads only counted), state moves, new and gone threads, lock holder and waiter
// changes with lasting contention first, and the cut flag.
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';
import { dumpResult, frames, thread } from '../commands/testing/fixtures';

import { diffDumps, threadIdentity } from './dumpDiff';
import { buildDumpModel } from './dumpModel';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U08' };

const LOCK_A = untrusted('<0x00000000000000a1> (a java.lang.Object)');
const LOCK_B = untrusted('<0x00000000000000b2> (a java.lang.Object)');
const IDLE = frames('jdk.internal.misc.Unsafe.park(Native Method)', 'x.Pool.take(Pool.java:1)');

describe('diffDumps (T-UI-041)', () => {
  it('counts per state and their changes, and the total change', () => {
    const before = dumpResult([
      thread({ id: 1, state: untrusted('RUNNABLE') }),
      thread({ id: 2, name: 'b', state: untrusted('BLOCKED'), frames: frames('a.B.c(B.java:1)') }),
    ]);
    const after = dumpResult([
      thread({ id: 2, name: 'b', state: untrusted('BLOCKED'), frames: frames('a.B.c(B.java:1)') }),
      thread({ id: 3, name: 'c', state: untrusted('BLOCKED'), frames: frames('a.B.c(B.java:1)') }),
      thread({ id: 4, name: 'd', state: untrusted('WAITING'), frames: IDLE }),
    ]);
    const diff = diffDumps(before, after);
    const byGroup = Object.fromEntries(diff.states.map((s) => [s.group, s]));
    expect(byGroup.BLOCKED).toEqual({ group: 'BLOCKED', before: 1, after: 2, change: 1 });
    expect(byGroup.RUNNABLE).toEqual({ group: 'RUNNABLE', before: 1, after: 0, change: -1 });
    expect(byGroup.WAITING?.change).toBe(1);
    expect(diff.totalChange).toBe(1);
  });

  it('emphasises same-stack BLOCKED, same-transaction and RUNNABLE threads, counts idle ones', () => {
    const stuck = frames(
      'java.net.SocketInputStream.read(Native Method)',
      'a.Pay.charge(P.java:4)',
    );
    const threads = [
      thread({ id: 1, name: 'run', frames: frames('a.Loop.spin(L.java:1)') }),
      thread({ id: 2, name: 'tx', state: untrusted('WAITING'), tx_id: '42', frames: stuck }),
      thread({
        id: 3,
        name: 'blk',
        state: untrusted('BLOCKED'),
        frames: frames('a.C.d(C.java:2)'),
      }),
      thread({ id: 4, name: 'idle', state: untrusted('WAITING'), frames: IDLE }),
      thread({ id: 5, name: 'empty', frames: [] }),
    ];
    const diff = diffDumps(dumpResult(threads), dumpResult(threads));
    expect(diff.suspects.map((s) => [s.after.name, s.reason])).toEqual([
      ['blk', 'blocked'],
      ['tx', 'transaction'],
      ['run', 'runnable'],
    ]);
    expect(diff.unchanged.map((s) => s.after.name)).toEqual(['idle']);
    // A thread without frames has no comparable stack: it moved (nothing to say it is stuck).
    expect(diff.moved.map((m) => m.after.name)).toEqual(['empty']);
    expect(diff.appeared).toEqual([]);
    expect(diff.disappeared).toEqual([]);
  });

  it('a different transaction on the same waiting stack is not emphasised', () => {
    const stack = frames('a.Q.poll(Q.java:1)');
    const before = dumpResult([
      thread({ id: 7, name: 'w', state: untrusted('WAITING'), tx_id: '1', frames: stack }),
    ]);
    const after = dumpResult([
      thread({ id: 7, name: 'w', state: untrusted('WAITING'), tx_id: '2', frames: stack }),
    ]);
    const diff = diffDumps(before, after);
    expect(diff.suspects).toEqual([]);
    expect(diff.unchanged).toHaveLength(1);
  });

  it('matches threads by id and name: a reused id with another name is a new thread', () => {
    const before = dumpResult([thread({ id: 9, name: 'old-name' })]);
    const after = dumpResult([thread({ id: 9, name: 'new-name' })]);
    const diff = diffDumps(before, after);
    expect(diff.appeared.map((t) => t.name)).toEqual(['new-name']);
    expect(diff.disappeared.map((t) => t.name)).toEqual(['old-name']);
  });

  it('threads without an id match by name and position among that name', () => {
    const noId = (name: string, state: string) =>
      thread({ id: undefined as unknown as number, name, state: untrusted(state) });
    const before = dumpResult([noId('x', 'RUNNABLE'), noId('x', 'WAITING')]);
    const after = dumpResult([noId('x', 'RUNNABLE')]);
    const first = buildDumpModel(before).threads[0];
    if (first === undefined) {
      throw new Error('fixture');
    }
    expect(threadIdentity(first, 0)).toBe('name:x#0');
    const diff = diffDumps(before, after);
    expect(diff.disappeared).toHaveLength(1);
    expect(diff.disappeared[0]?.group).toBe('WAITING');
  });

  it('lists lock changes: lasting contention first, new and gone locks, holder changes', () => {
    const before = dumpResult([
      thread({ id: 1, name: 'h1', locks_held: [LOCK_A] }),
      thread({ id: 2, name: 'w1', state: untrusted('BLOCKED'), waiting_on: LOCK_A }),
      thread({ id: 3, name: 'h2', locks_held: [LOCK_B] }),
      thread({ id: 4, name: 'w2', state: untrusted('BLOCKED'), waiting_on: LOCK_B }),
    ]);
    const after = dumpResult([
      thread({ id: 1, name: 'h1', locks_held: [LOCK_A] }),
      thread({ id: 2, name: 'w1', state: untrusted('BLOCKED'), waiting_on: LOCK_A }),
      thread({ id: 5, name: 'w3', state: untrusted('BLOCKED'), waiting_on: LOCK_A }),
      thread({ id: 4, name: 'w2', state: untrusted('BLOCKED'), locks_held: [LOCK_B] }),
    ]);
    const diff = diffDumps(before, after);
    const a = diff.locks.find((l) => l.lock === '0x00000000000000a1');
    expect(a).toMatchObject({
      waitersBefore: 1,
      waitersAfter: 2,
      persistent: true,
      kind: 'waiters',
    });
    expect(a?.holderAfter?.name).toBe('h1');
    // LOCK_B: nobody waits any more in the later dump: the relation is gone.
    const b = diff.locks.find((l) => l.lock === '0x00000000000000b2');
    expect(b).toMatchObject({ kind: 'gone', waitersBefore: 1, waitersAfter: 0, persistent: false });
    expect(diff.locks[0]?.lock).toBe('0x00000000000000a1');
  });

  it('flags a cut result from either side', () => {
    const cut = dumpResult([thread()], { truncated: true });
    expect(diffDumps(cut, dumpResult([thread()])).truncated).toBe(true);
    expect(diffDumps(dumpResult([thread()]), dumpResult([thread()])).truncated).toBe(false);
  });
});
