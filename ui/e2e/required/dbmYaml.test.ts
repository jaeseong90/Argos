// SPDX-License-Identifier: Apache-2.0
//
// required/dbm.yaml is valid and covers docs/21 §8 (1) to (5) (the database monitoring screens,
// ADR-0011 C-306, with the additions of C-323) in order, numbered from 30 (specs/dbm.spec.ts uses
// T-E2E-dbm-1 .. 14). The items run under C-306 on the stack's monitored PostgreSQL target: each has
// a route of manifest variables and named checks of required/dbmChecks.ts. The two parts the stack
// cannot produce (a cluster failover, a SQL Server deadlock graph) stay owned by C-323, not a running
// owner, and name the component tests that prove them.
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import type { SeedManifest } from '../stack/manifest';

import { DBM_CHECKS, POSTGRES_TABS } from './dbmChecks';
import {
  fillTemplate,
  parseRequiredFile,
  RUNNING_OWNERS,
  templateVariables,
  testTitle,
} from './schema';
import { manifestVariables } from './variables';

const FILE = join(dirname(fileURLToPath(import.meta.url)), 'dbm.yaml');

const SEED = {
  generator: { range: { start: '2030-01-01T00:00:00Z', end: '2030-01-01T00:43:00Z' } },
  apps: [],
  primary_app_id: 3,
  secondary_app_id: 4,
  traffic: { app_id: 11 },
  windows: [],
  tx: {},
  dbm: {
    target_id: '5',
    entity_id: '9007199254740993',
    name: 'e2e-postgres',
    vendor: 'postgresql',
    database: 'shop',
    container: 'argos-e2e-x-dbm',
    monitor_user: 'argos_monitor',
    busy_signature: '18446744073709551615',
    registered_at: '2030-01-01T00:30:00Z',
    ready_at: '2030-01-01T00:32:00Z',
  },
} as unknown as SeedManifest;

describe('required/dbm.yaml (docs/21 §8, ADR-0011 C-306 and C-323)', () => {
  const spec = parseRequiredFile(readFileSync(FILE, 'utf8'), FILE);

  it('covers every part of docs/21 §8 in order, numbered from 30', () => {
    const parts = spec.items.map((item) => item.id.split('-')[0]);
    expect([...new Set(parts)]).toEqual(['8.1', '8.2', '8.3', '8.4', '8.5']);
    expect(testTitle(spec, 0)).toMatch(/^T-E2E-dbm-30 /);
    expect(testTitle(spec, spec.items.length - 1)).toMatch(/^T-E2E-dbm-53 /);
    expect(new Set(spec.items.map((item) => item.id)).size).toBe(spec.items.length);
  });

  it('runs under C-306: a route of manifest variables and existing checks per item', () => {
    expect(RUNNING_OWNERS.has('C-306')).toBe(true);
    const vars = manifestVariables(SEED);
    expect(vars['dbm.entity_id']).toBe('9007199254740993');
    expect(vars['dbm.busy_signature']).toBe('18446744073709551615');
    const running = spec.items.filter((item) => item.owner === 'C-306');
    expect(running).toHaveLength(spec.items.length - 2);
    for (const item of running) {
      expect(item.coverage, item.id).toMatch(/T-(UI|E2E)-(dbm-)?\d+/);
      expect(item.route, item.id).toBeDefined();
      for (const name of templateVariables(item.route ?? '')) {
        expect(vars, `${item.id} variable ${name}`).toHaveProperty([name]);
      }
      expect(fillTemplate(item.route ?? '', vars)).not.toContain('{');
      expect(item.assert.length, `${item.id} asserts`).toBeGreaterThan(0);
      for (const assertion of item.assert) {
        if ('check' in assertion) {
          expect(Object.keys(DBM_CHECKS), `${item.id}: check ${assertion.check}`).toContain(
            assertion.check,
          );
        }
      }
    }
    // Every check is used by an item.
    const used = new Set(
      spec.items.flatMap((item) => item.assert.flatMap((a) => ('check' in a ? [a.check] : []))),
    );
    expect([...used].sort()).toEqual(Object.keys(DBM_CHECKS).sort());
  });

  it('leaves to component tests only the failover and the SQL Server deadlock graph (C-323)', () => {
    const waiting = spec.items.filter((item) => !RUNNING_OWNERS.has(item.owner));
    expect(waiting.map((item) => [item.id, item.owner])).toEqual([
      ['8.2-8', 'C-323'],
      ['8.2-12', 'C-323'],
    ]);
    for (const item of waiting) {
      expect(item.coverage, item.id).toMatch(/component T-UI-4[3-4]\d/);
      expect(item.coverage, item.id).toMatch(/cannot fail over|no deadlock graph/);
    }
  });

  it('opens the setup SQL item as an administrator, the others as a viewer', () => {
    const admin = spec.items.filter((item) => item.role === 'admin').map((item) => item.id);
    expect(admin).toEqual(['8.5-2']);
  });

  it('expects every tab of a monitored PostgreSQL, recommendations and events always among them', () => {
    expect(POSTGRES_TABS).toContain('samples');
    expect(POSTGRES_TABS).toContain('recommendations');
    expect(POSTGRES_TABS).toContain('events');
    expect(POSTGRES_TABS).not.toContain('deadlocks');
  });
});
