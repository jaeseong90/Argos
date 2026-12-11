// SPDX-License-Identifier: Apache-2.0
//
// Points of a data-space selection without the hit index (docs/15 §7.3 condition
// `t1 <= ts <= t2 && e1 <= elapsed <= e2`): used when the selection comes from the URL (`sel=`,
// a deep link, Back, a reload, or new data under an existing selection), where there is no drag on
// the current layout to query. One linear pass over the buffer, about 1 ms for 100,000 points.
// The y value is the perspective's column (ADR-0011 C-331 (1)); points without one are left out.
import type { YField } from './perspective';
import { inDataRect, type DataRect } from './scale';
import type { XLogBuffer } from './XLogBuffer';

/** Physical indices of the points inside `rect`, oldest first. */
export function scanDataRect(
  buffer: XLogBuffer,
  rect: DataRect,
  field: YField = 'elapsed',
): Uint32Array {
  const matches = new Uint32Array(buffer.size);
  let found = 0;
  const ts = buffer.ts;
  const values = buffer.column(field);
  for (let logical = 0; logical < buffer.size; logical += 1) {
    const p = buffer.physical(logical);
    const e = values[p] ?? 0;
    if (e >= 0 && inDataRect(rect, ts[p] ?? 0, e)) {
      matches[found] = p;
      found += 1;
    }
  }
  return matches.slice(0, found);
}
