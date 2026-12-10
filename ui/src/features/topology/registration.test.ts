// SPDX-License-Identifier: Apache-2.0
//
// T-UI-429 (ADR-0011 C-322): the topology and facility screens are registered like every screen —
// routes with their page, owner and the viewer permission, their lazy texts, the operator
// permission to change maps and facilities, the audit words of their changes in both languages,
// and the same keys in English and Korean.
import { describe, expect, it } from 'vitest';

import { createI18n } from '../../i18n';
import { routeNamespaces } from '../../i18n/routeNamespaces';
import enTopology from '../../locales/en/topology.json';
import koTopology from '../../locales/ko/topology.json';
import { SCREENS } from '../../routes/screens';
import { can } from '../../state/permissions';
import { auditActionLabel, AUDIT_ACTION_CODES, auditTargetTypeLabel } from '../admin/audit/labels';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'docs/25 §5' };

const VIEW_ROUTES = {
  'network-topology': 'network/topology',
  'network-topology-map': 'network/topology/:mapId',
  'network-facility': 'network/facility',
  'network-facility-room': 'network/facility/rooms/:roomId',
  'network-facility-rack': 'network/facility/racks/:rackId',
} as const;

/** Of these, the screens in the side menu (ADR-0011 C-325, C-327). */
const MENU_ITEMS: ReadonlySet<string> = new Set(['network-topology', 'network-facility']);

function keysOf(value: unknown, prefix = ''): string[] {
  if (typeof value !== 'object' || value === null) {
    return [prefix];
  }
  return Object.entries(value as Record<string, unknown>).flatMap(([key, inner]) =>
    keysOf(inner, prefix === '' ? key : `${prefix}.${key}`),
  );
}

/** Plural forms differ by language (Korean has "other" only): compare the base keys. */
function baseKeys(catalog: unknown): string[] {
  return [
    ...new Set(keysOf(catalog).map((key) => key.replace(/_(zero|one|two|few|many|other)$/, ''))),
  ].sort();
}

describe('T-UI-429 registration of the topology and facility screens', () => {
  it('T-UI-429 the five routes load a page, belong to C-322, open to viewers and load the topology texts', () => {
    for (const [id, path] of Object.entries(VIEW_ROUTES)) {
      const screen = SCREENS.find((s) => s.id === id);
      expect(screen, id).toBeDefined();
      expect(screen?.path).toBe(path);
      expect(screen?.owner).toBe('C-322');
      expect(screen?.permission).toBe('view');
      // The two lists are items of the network area menu since C-325 and C-327 (docs/15 §3.3,
      // docs/26 chapter 1); one map, room or rack opens from them.
      expect(screen?.menu, id).toBe(MENU_ITEMS.has(id));
      expect(typeof screen?.load).toBe('function');
      expect(routeNamespaces(id)).toEqual(expect.arrayContaining(['topology', 'network']));
    }
    // The dashboards draw the view widgets with the topology texts.
    expect(routeNamespaces('custom-dashboard')).toContain('topology');
    expect(routeNamespaces('dashboards-tv')).toContain('topology');
  });

  it('T-UI-429 changing maps and facilities needs the operator role (SEC-133)', () => {
    for (const permission of ['topology.edit', 'facility.edit'] as const) {
      expect(can(permission, 'viewer', [])).toBe(false);
      expect(can(permission, 'operator', [])).toBe(true);
      expect(can(permission, 'admin', [])).toBe(true);
      expect(can(permission, null, [])).toBe(false);
    }
  });

  it('T-UI-429 the audit log names the changes and their targets in English and Korean', () => {
    const codes = ['TOPOLOGY_MAP_CHANGED', 'FACILITY_CHANGED', 'FACILITY_IMPORTED'];
    const targets = [
      'topology_map',
      'manual_link',
      'facility_site',
      'facility_room',
      'facility_rack',
      'facility_structure',
      'facility_rack_item',
    ];
    for (const lang of ['en', 'ko'] as const) {
      const t = createI18n(lang).getFixedT(lang);
      for (const code of codes) {
        expect(AUDIT_ACTION_CODES).toContain(code);
        const label = auditActionLabel(t, code);
        expect(label, `${lang} ${code}`).not.toBeNull();
        expect(label).not.toContain('audit.action');
      }
      for (const target of targets) {
        const label = auditTargetTypeLabel(t, target);
        expect(label, `${lang} ${target}`).not.toBe(target);
        expect(label).not.toContain('targetType');
      }
    }
  });

  it('T-UI-429 the topology texts have the same keys in English and Korean', () => {
    expect(baseKeys(koTopology)).toEqual(baseKeys(enTopology));
  });
});
