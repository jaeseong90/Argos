// SPDX-License-Identifier: Apache-2.0
//
// T-UI-095g: the XLog offers the log axis when the slowest point is at least 100 times the
// median (readability audit A-11), and not for few points or a narrow spread.
import { describe, expect, it } from 'vitest';

import { XLogBuffer } from '../../xlog/XLogBuffer';

import { LOG_AXIS_MIN_POINTS, suggestLogAxis } from './logAxisHint';

/** Requirement of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'F-U02' };

function bufferOf(elapsed: readonly number[], capacity = 10_000): XLogBuffer {
  const buffer = new XLogBuffer(capacity);
  buffer.append(
    elapsed.map((ms, i) => ({
      ts: 1_000_000 + i,
      elapsed: ms,
      status: 0,
      instance: 0,
      service: 0,
      txIdLo: i,
      txIdHi: 0,
      kind: 0,
      httpStatus: 200,
      errorClass: 0,
    })),
  );
  return buffer;
}

describe('suggestLogAxis (A-11)', () => {
  it('T-UI-095g offers the log axis when a few slow requests stretch the axis', () => {
    // 300 requests of about 200 ms and two of 80 s: ratio 400.
    const elapsed = [...Array.from({ length: 300 }, (_, i) => 180 + (i % 40)), 80_000, 79_000];
    expect(suggestLogAxis(bufferOf(elapsed))).toBe(true);
  });

  it('T-UI-095g keeps quiet for a narrow spread and for few points', () => {
    const narrow = Array.from({ length: 500 }, (_, i) => 100 + (i % 900));
    expect(suggestLogAxis(bufferOf(narrow))).toBe(false);
    const few = [...Array.from({ length: LOG_AXIS_MIN_POINTS - 2 }, () => 10), 90_000];
    expect(suggestLogAxis(bufferOf(few))).toBe(false);
  });

  it('T-UI-095g reads the ring buffer in logical order after it wrapped', () => {
    // Capacity 400: the first 400 points (fast) are overwritten by 300 fast + 100 very slow ones.
    const elapsed = [
      ...Array.from({ length: 400 }, () => 5),
      ...Array.from({ length: 300 }, () => 50),
      ...Array.from({ length: 100 }, () => 60_000),
    ];
    const buffer = bufferOf(elapsed, 400);
    expect(buffer.size).toBe(400);
    expect(suggestLogAxis(buffer)).toBe(true);
  });
});
