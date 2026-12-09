// SPDX-License-Identifier: Apache-2.0
//
// required/ndm.yaml is valid and covers the proposed docs/05 §2.12 (the network device screens,
// ADR-0011 C-307) in order, numbered from 40 (T-E2E-ndm-1 .. 18 are the end-to-end specs and
// 30 .. 33 the visual baselines). Since the E2E stack seeds SNMP devices (e2e/stack/seed/
// ndmDevices.ts) the decision C-307 is a running owner: every item has a route whose variables the
// seed manifest provides and exactly one check of required/ndmChecks.ts. The pure oracles of
// ndmChecks.ts are checked here too.
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import type { NetworkSummary } from '../../src/api/network';
import type { SeedManifest } from '../stack/manifest';

import { NDM_CHECKS, networkLineTone, summaryTiles, XSS_STRINGS } from './ndmChecks';
import {
  fillTemplate,
  parseRequiredFile,
  RUNNING_OWNERS,
  templateVariables,
  testTitle,
} from './schema';
import { manifestVariables } from './variables';

const FILE = join(dirname(fileURLToPath(import.meta.url)), 'ndm.yaml');

const device = (key: 'router' | 'firewall' | 'xss', n: number, iface: string | null) => ({
  key,
  entity_id: String(1000 + n),
  device_id: `dev-${key}`,
  name: `e2e-${key}`,
  address: `172.18.0.${String(n)}`,
  port: 1161,
  recording: key,
  version: key === 'router' ? 'v3' : 'v2c',
  container: `argos-e2e-x-snmp-${key}`,
  credential_id: `cred-${key}`,
  interface_entity_id: iface,
});

const SEED = {
  generator: { range: { start: '2030-01-01T00:00:00Z', end: '2030-01-01T00:43:00Z' } },
  apps: [],
  primary_app_id: 3,
  secondary_app_id: 4,
  traffic: { app_id: 11 },
  windows: [],
  tx: {},
  ndm: {
    subnet: '172.18.0.0/16',
    server_trap_target: 'argos-e2e-x-server:9162',
    devices: [device('router', 2, '2001'), device('firewall', 3, null), device('xss', 4, '2002')],
    traps: null,
    ready_at: '2030-01-01T00:40:00Z',
  },
} as unknown as SeedManifest;

const summary = (patch: Partial<NetworkSummary>): NetworkSummary => ({
  collection_errors: 0,
  critical_links_down: 0,
  devices_by_state: { up: 3 },
  devices_total: 3,
  down_devices: [],
  traps_1h: 4,
  ...patch,
});

describe('required/ndm.yaml (docs/05 §2.12, ADR-0011 C-307)', () => {
  const spec = parseRequiredFile(readFileSync(FILE, 'utf8'), FILE);

  it('covers the 13 items of docs/05 §2.12 in order, numbered from 40', () => {
    expect(spec.items.map((item) => item.id)).toEqual(
      Array.from({ length: 13 }, (_, i) => `2.12-${String(i + 1)}`),
    );
    expect(testTitle(spec, 0)).toMatch(/^T-E2E-ndm-40 /);
    expect(testTitle(spec, spec.items.length - 1)).toMatch(/^T-E2E-ndm-52 /);
  });

  it('runs under C-307: a route of manifest variables and one existing check per item', () => {
    expect(RUNNING_OWNERS.has('C-307')).toBe(true);
    const vars = manifestVariables(SEED);
    for (const item of spec.items) {
      expect(item.owner).toBe('C-307');
      expect(item.coverage, item.id).toMatch(/T-UI-ndm-\d+/);
      expect(item.route, item.id).toBeDefined();
      for (const name of templateVariables(item.route ?? '')) {
        expect(vars, `${item.id} variable ${name}`).toHaveProperty([name]);
      }
      expect(fillTemplate(item.route ?? '', vars)).not.toContain('{');
      const checks = item.assert.flatMap((a) => ('check' in a ? [a.check] : []));
      expect(checks.length, `${item.id} has a named check`).toBe(1);
      for (const check of checks) {
        expect(Object.keys(NDM_CHECKS), `${item.id}: check ${check}`).toContain(check);
      }
    }
  });

  it('opens the administrator items as an administrator, the others as a viewer', () => {
    const admin = spec.items.filter((i) => i.role === 'admin').map((i) => i.id);
    expect(admin).toEqual(['2.12-7', '2.12-11']);
  });
});

describe('ndmChecks oracles', () => {
  it('reads the six tiles from the summary (down and not answering from devices_by_state)', () => {
    expect(
      summaryTiles(
        summary({ devices_by_state: { up: 1, down: 2 }, critical_links_down: 1, traps_1h: null }),
      ),
    ).toEqual([
      ['devices', 3],
      ['down', 2],
      ['unresponsive', 0],
      ['critical-links', 1],
      ['collection-errors', 0],
      ['traps', null],
    ]);
  });

  it('colours the overview line by the worst (docs/24 §12.8)', () => {
    expect(networkLineTone(summary({}))).toBe('ok');
    expect(networkLineTone(summary({ collection_errors: 1 }))).toBe('warn');
    expect(networkLineTone(summary({ devices_by_state: { unresponsive: 1 } }))).toBe('warn');
    expect(networkLineTone(summary({ critical_links_down: 1, collection_errors: 1 }))).toBe(
      'critical',
    );
    expect(networkLineTone(summary({ devices_by_state: { down: 1 } }))).toBe('critical');
  });

  it('looks for every seed string of the XSS recording, each a distinct payload', () => {
    expect(XSS_STRINGS).toHaveLength(8);
    expect(new Set(XSS_STRINGS).size).toBe(8);
    for (const value of XSS_STRINGS) {
      expect(value).toMatch(/__xss|<|javascript:/);
    }
  });
});
