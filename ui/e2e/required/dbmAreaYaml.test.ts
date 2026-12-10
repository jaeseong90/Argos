// SPDX-License-Identifier: Apache-2.0
//
// required/dbm-area.yaml is valid and covers docs/26 chapter 2 (the database monitoring area,
// ADR-0011 C-326): every item runs under C-326 on the stack's monitored PostgreSQL target with a
// route of manifest variables and named checks of required/dbmAreaChecks.ts, and every check of
// that file is used by an item. DB-ANALYSIS adds its items to the same file.
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import type { SeedManifest } from '../stack/manifest';

import { CHANGE_BAND, DBM_AREA_CHECKS, STATUS_KEYS } from './dbmAreaChecks';
import {
  fillTemplate,
  parseRequiredFile,
  RUNNING_OWNERS,
  templateVariables,
  testTitle,
} from './schema';
import { manifestVariables } from './variables';

const FILE = join(dirname(fileURLToPath(import.meta.url)), 'dbm-area.yaml');
const CHANGES = join(
  dirname(fileURLToPath(import.meta.url)),
  '..',
  '..',
  'src',
  'features',
  'databases',
  'area',
  'changes.ts',
);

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

describe('required/dbm-area.yaml (docs/26 §2, ADR-0011 C-326)', () => {
  const spec = parseRequiredFile(readFileSync(FILE, 'utf8'), FILE);

  it('numbers its tests T-E2E-dbm-area-1 .. with unique docs/26 item ids', () => {
    expect(testTitle(spec, 0)).toMatch(/^T-E2E-dbm-area-1 2\.1-1 /);
    expect(new Set(spec.items.map((item) => item.id)).size).toBe(spec.items.length);
    const parts = spec.items.map((item) => item.id.split('-')[0]);
    for (const part of ['2.1', '2.2', '2.3', '2.4']) {
      expect(parts, part).toContain(part);
    }
  });

  it('runs every DB-FLEET item under C-326 with a route of manifest variables and existing checks', () => {
    expect(RUNNING_OWNERS.has('C-326')).toBe(true);
    const vars = manifestVariables(SEED);
    const fleetChecks = new Set(Object.keys(DBM_AREA_CHECKS));
    const fleet = spec.items.filter((item) =>
      item.assert.some((a) => 'check' in a && fleetChecks.has(a.check)),
    );
    expect(fleet.length).toBe(Object.keys(DBM_AREA_CHECKS).length);
    for (const item of fleet) {
      expect(item.owner, item.id).toBe('C-326');
      expect(item.coverage, item.id).toMatch(/T-(UI|E2E)-/);
      expect(item.route, item.id).toBeDefined();
      for (const name of templateVariables(item.route ?? '')) {
        expect(vars, `${item.id} variable ${name}`).toHaveProperty([name]);
      }
      expect(fillTemplate(item.route ?? '', vars)).not.toContain('{');
    }
    const used = new Set(
      spec.items.flatMap((item) => item.assert.flatMap((a) => ('check' in a ? [a.check] : []))),
    );
    for (const name of fleetChecks) {
      expect(used.has(name), `check ${name} is used`).toBe(true);
    }
  });

  it('checks the status band and the change band with the keys of the screen', () => {
    expect(STATUS_KEYS).toEqual(['critical', 'warning', 'collection_failed', 'ok']);
    // The change band of the checks is the screen's own list (ui/src/.../area/changes.ts).
    const source = readFileSync(CHANGES, 'utf8');
    for (const [field, type] of CHANGE_BAND) {
      expect(source, `${field} → ${type}`).toContain(`['${field}', '${type}']`);
    }
  });
});
