// SPDX-License-Identifier: Apache-2.0
//
// required/topology.yaml and required/facility.yaml are valid and cover the proposed docs/05 §2.13
// (the network topology) and §2.14 (facilities and TV mode, ADR-0011 C-322) in order, numbered from
// 40. The decision C-322 is a running owner: every item has a route and exactly one check of
// required/viewsChecks.ts. The pure oracle of viewsChecks.ts (what the map should draw for an
// answer) is checked here too.
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { untrusted } from '../../src/api/untrusted';
import {
  campusAnswer,
  LINK_CORE_ACCESS,
  wireLink,
} from '../../src/features/topology/testing/wireFixtures';
import type { SeedManifest } from '../stack/manifest';

import { FACILITY_V2_CHECKS } from './facilityV2Checks';
import { parseRequiredFile, RUNNING_OWNERS, templateVariables, testTitle } from './schema';
import { expectedDrawing, FACILITY_CHECKS, TOPOLOGY_CHECKS, uniqueName } from './viewsChecks';

const DIR = dirname(fileURLToPath(import.meta.url));

const FILES = [
  {
    name: 'topology',
    section: '2.13',
    count: 9,
    checks: TOPOLOGY_CHECKS,
    operator: ['2.13-5', '2.13-9'],
  },
  {
    name: 'facility',
    section: '2.14',
    count: 10,
    // 2.14-9 and 2.14-10: the edit sessions (C-328), checks in facilityV2Checks.ts.
    checks: { ...FACILITY_CHECKS, ...FACILITY_V2_CHECKS },
    operator: ['2.14-4', '2.14-5', '2.14-9', '2.14-10'],
  },
] as const;

describe.each(FILES)('required/$name.yaml (docs/05 §$section, ADR-0011 C-322)', (file) => {
  const path = join(DIR, `${file.name}.yaml`);
  const spec = parseRequiredFile(readFileSync(path, 'utf8'), path);

  it('covers the items of the section in order, numbered from 40', () => {
    expect(spec.items.map((item) => item.id)).toEqual(
      Array.from({ length: file.count }, (_, i) => `${file.section}-${String(i + 1)}`),
    );
    expect(testTitle(spec, 0)).toMatch(new RegExp(`^T-E2E-${file.name}-40 `));
    expect(testTitle(spec, spec.items.length - 1)).toMatch(
      new RegExp(`^T-E2E-${file.name}-${String(39 + file.count)} `),
    );
  });

  it('runs under C-322: a fixed route and one existing check per item, the component tests named', () => {
    expect(RUNNING_OWNERS.has('C-322')).toBe(true);
    for (const item of spec.items) {
      // The map tools (2.13-8 and 2.13-9) run under C-327, also a running owner.
      expect(['C-322', 'C-327'], item.id).toContain(item.owner);
      expect(RUNNING_OWNERS.has(item.owner)).toBe(true);
      expect(item.coverage, item.id).toMatch(/T-UI-4[0-2]\d|T-UI-54\d|TvBoard/);
      expect(item.route, item.id).toBeDefined();
      expect(templateVariables(item.route ?? ''), `${item.id}: no seed variables`).toEqual([]);
      const checks = item.assert.flatMap((a) => ('check' in a ? [a.check] : []));
      expect(checks.length, `${item.id} has a named check`).toBe(1);
      for (const check of checks) {
        expect(Object.keys(file.checks), `${item.id}: check ${check}`).toContain(check);
      }
    }
  });

  it('opens the editing items as an operator, the others as a viewer', () => {
    expect(spec.items.filter((i) => i.role === 'operator').map((i) => i.id)).toEqual([
      ...file.operator,
    ]);
    expect(spec.items.filter((i) => i.role !== 'operator').every((i) => i.role === 'viewer')).toBe(
      true,
    );
  });
});

describe('viewsChecks oracles', () => {
  it('draws every node with its state and bundles parallel links with their member count', () => {
    const answer = campusAnswer();
    const drawing = expectedDrawing({
      ...answer,
      links: [
        ...answer.links,
        wireLink('00000000000000ff', '501', '502', { status: 'down', members: 2, members_down: 1 }),
      ],
    });
    expect(drawing.nodes.map((n) => n.id)).toEqual(['501', '502', '503', 'u:0000000000000abc']);
    expect(drawing.nodes.find((n) => n.id === '503')?.state).toBe('down');
    const core = drawing.bundles.find((b) => b.key === '501|502');
    // The campus link of core-1 and access-1 (one member) and the added one (two members).
    expect(core).toEqual({ key: '501|502', state: 'down', members: 3 });
    expect(answer.links.some((l) => l.id === LINK_CORE_ACCESS)).toBe(true);
  });

  it('names what a run creates uniquely', () => {
    const seed = { run_id: 'run-20261209-abcdef' } as unknown as SeedManifest;
    const a = uniqueName(seed, 'site');
    expect(a).toMatch(/^e2e site abcdef-[0-9a-z]+$/);
    expect(String(untrusted(a))).toBe(a);
  });
});
