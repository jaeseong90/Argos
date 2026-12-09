// SPDX-License-Identifier: Apache-2.0
//
// required/dbm.yaml is valid and covers docs/21 §8 (1) to (5) (the database monitoring screens,
// ADR-0011 C-306) in order, numbered from 30 (specs/dbm.spec.ts uses T-E2E-dbm-1 .. 6), every item
// owned by the decision C-306 (not a running owner: each is a test.fixme naming its coverage).
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { parseRequiredFile, RUNNING_OWNERS, testTitle } from './schema';

const FILE = join(dirname(fileURLToPath(import.meta.url)), 'dbm.yaml');

describe('required/dbm.yaml (docs/21 §8, ADR-0011 C-306)', () => {
  const spec = parseRequiredFile(readFileSync(FILE, 'utf8'), FILE);

  it('covers every part of docs/21 §8 in order, numbered from 30', () => {
    const parts = spec.items.map((item) => item.id.split('-')[0]);
    expect([...new Set(parts)]).toEqual(['8.1', '8.2', '8.3', '8.4', '8.5']);
    expect(testTitle(spec, 0)).toMatch(/^T-E2E-dbm-30 /);
    expect(new Set(spec.items.map((item) => item.id)).size).toBe(spec.items.length);
  });

  it('is owned by C-306 and names where each item is proven until a work order takes it', () => {
    for (const item of spec.items) {
      expect(item.owner).toBe('C-306');
      expect(RUNNING_OWNERS.has(item.owner)).toBe(false);
      expect(item.coverage).toMatch(/T-(UI|E2E)-dbm-\d+/);
    }
  });
});
