// SPDX-License-Identifier: Apache-2.0
//
// required/network-area.yaml is valid and covers docs/26 chapter 3 (the network area, ADR-0011
// C-327): every item runs under C-327 on the stack's SNMP devices with a route of manifest
// variables and named checks of required/networkAreaChecks.ts, and every check of that file is
// used by an item. The overview tiles of the checks are the tiles of the screen.
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import type { SeedManifest } from '../stack/manifest';

import { INFRA_AREA_MENU, NETWORK_AREA_CHECKS, OVERVIEW_TILES } from './networkAreaChecks';
import {
  fillTemplate,
  parseRequiredFile,
  RUNNING_OWNERS,
  templateVariables,
  testTitle,
} from './schema';
import { manifestVariables } from './variables';

const HERE = dirname(fileURLToPath(import.meta.url));
const FILE = join(HERE, 'network-area.yaml');
const OVERVIEW = join(HERE, '..', '..', 'src', 'features', 'network', 'OverviewPage.tsx');

const DEVICE = {
  entity_id: '9007199254741001',
  device_id: 'd-1',
  name: 'e2e-router',
  address: '172.30.0.10',
  port: 161,
  recording: 'router',
  version: 'v3',
  container: 'argos-e2e-x-router',
  credential_id: 'c-1',
  interface_entity_id: '9007199254741002',
};

const SEED = {
  generator: { range: { start: '2030-01-01T00:00:00Z', end: '2030-01-01T00:43:00Z' } },
  apps: [],
  primary_app_id: 3,
  secondary_app_id: 4,
  traffic: { app_id: 11 },
  windows: [],
  tx: {},
  ndm: {
    subnet: '172.30.0.0/24',
    server_trap_target: '172.30.0.2:1162',
    devices: [
      { ...DEVICE, key: 'router' },
      { ...DEVICE, key: 'firewall', entity_id: '9007199254741003', version: 'v2c' },
      { ...DEVICE, key: 'xss', entity_id: '9007199254741005', interface_entity_id: null },
    ],
    traps: null,
    ready_at: '2030-01-01T00:32:00Z',
  },
} as unknown as SeedManifest;

describe('required/network-area.yaml (docs/26 §3, ADR-0011 C-327)', () => {
  const spec = parseRequiredFile(readFileSync(FILE, 'utf8'), FILE);

  it('numbers its tests T-E2E-network-area-1 .. with unique docs/26 item ids', () => {
    expect(testTitle(spec, 0)).toMatch(/^T-E2E-network-area-1 3\.1-1 /);
    expect(new Set(spec.items.map((item) => item.id)).size).toBe(spec.items.length);
  });

  it('runs every item under C-327 with a route of manifest variables and existing checks', () => {
    expect(RUNNING_OWNERS.has('C-327')).toBe(true);
    const vars = manifestVariables(SEED);
    const names = new Set(Object.keys(NETWORK_AREA_CHECKS));
    for (const item of spec.items) {
      expect(item.owner, item.id).toBe('C-327');
      expect(item.coverage, item.id).toMatch(/T-(UI|E2E)-/);
      expect(item.route, item.id).toBeDefined();
      for (const name of templateVariables(item.route ?? '')) {
        expect(vars, `${item.id} variable ${name}`).toHaveProperty([name]);
      }
      expect(fillTemplate(item.route ?? '', vars)).not.toContain('{');
      for (const a of item.assert) {
        if ('check' in a) {
          expect(names.has(a.check), `${item.id} check ${a.check}`).toBe(true);
        }
      }
    }
    const used = new Set(
      spec.items.flatMap((item) => item.assert.flatMap((a) => ('check' in a ? [a.check] : []))),
    );
    for (const name of names) {
      expect(used.has(name), `check ${name} is used`).toBe(true);
    }
  });

  it('checks the tiles of the overview and the screens of the area menu', () => {
    const source = readFileSync(OVERVIEW, 'utf8');
    for (const [id, field] of OVERVIEW_TILES) {
      expect(source, id).toContain(`id: '${id}'`);
      expect(source, field).toContain(`tiles.${field}`);
    }
    // The registry is read as text (like e2e/specs/routes.test.ts), so this test needs no React.
    const registry = readFileSync(join(HERE, '..', '..', 'src', 'routes', 'screens.ts'), 'utf8');
    const entry = /\{\s*id: '([^']+)',[^{}]*?area: '([^']+)',[^{}]*?menu: (true|false)/g;
    const menu = [...registry.matchAll(entry)]
      .filter((m) => m[2] === 'infrastructure' && m[3] === 'true')
      .map((m) => m[1]);
    expect(menu).toEqual([...INFRA_AREA_MENU]);
  });
});
