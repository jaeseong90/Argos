// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';

import { groupByType } from './searchModel';

describe('search results grouped by type (docs/15 §9.12, round 3)', () => {
  it('keeps the types in first-appearance order and the matches of a type in answer order', () => {
    const matches = [
      { type: 'service', id: 's1' },
      { type: 'sql', id: 'q1' },
      { type: 'service', id: 's2' },
      { type: 'instance', id: 'i1' },
      { type: 'sql', id: 'q2' },
    ];
    expect(groupByType(matches).map((m) => m.id)).toEqual(['s1', 's2', 'q1', 'q2', 'i1']);
    expect(groupByType([])).toEqual([]);
  });
});
