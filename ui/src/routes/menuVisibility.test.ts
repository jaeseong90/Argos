// SPDX-License-Identifier: Apache-2.0
//
// Menu visibility rules (docs/15 §3.3, ADR-0011 C-332): which areas and screens can be hidden, what
// a setting hides, the Beta badge from the registry and from the server, and what the
// administrator's card may save (T-UI-562). The live console is the first screen of the overview
// area and a kiosk screen (T-UI-567).
import { describe, expect, it } from 'vitest';

import type { UiMenu } from '../api/uiMenu';

import {
  areaHideable,
  hiddenFromMenu,
  isBeta,
  menuChoices,
  menuUpdate,
  screenHideable,
} from './menuVisibility';
import { kioskApplies, screenById, SCREENS } from './screens';
import { menuItems } from './SideMenu';

/** Requirements of every titled test in this file (test/README.md §5). */
export const REQ = { type: 'req', description: 'C-332' };

const NONE: UiMenu = { hidden_areas: [], hidden_screens: [], beta_screens: [] };

describe('menu visibility (T-UI-562)', () => {
  it('T-UI-562 never hides the overview and administration areas, the live console, the overview or an administration screen', () => {
    expect(areaHideable('overview')).toBe(false);
    expect(areaHideable('admin')).toBe(false);
    expect(areaHideable('infrastructure')).toBe(true);
    expect(screenHideable(screenById('live'))).toBe(false);
    expect(screenHideable(screenById('overview'))).toBe(false);
    for (const screen of SCREENS.filter((s) => s.menu && s.area === 'admin')) {
      expect(screenHideable(screen)).toBe(false);
    }
    expect(screenHideable(screenById('xlog'))).toBe(true);
    // A setting that names them anyway changes nothing.
    const menu: UiMenu = {
      hidden_areas: ['overview', 'admin'],
      hidden_screens: ['live', 'overview', 'admin-apps'],
      beta_screens: [],
    };
    expect(hiddenFromMenu(screenById('live'), menu)).toBe(false);
    expect(hiddenFromMenu(screenById('admin-apps'), menu)).toBe(false);
    expect(menuUpdate(menu.hidden_areas, menu.hidden_screens)).toEqual({
      hidden_areas: [],
      hidden_screens: [],
    });
  });

  it('T-UI-562 hides a listed screen and every screen of a listed area; nothing before the setting is read', () => {
    const menu: UiMenu = { ...NONE, hidden_areas: ['logs'], hidden_screens: ['xlog'] };
    expect(hiddenFromMenu(screenById('xlog'), menu)).toBe(true);
    expect(hiddenFromMenu(screenById('dashboard'), menu)).toBe(false);
    const logScreens = SCREENS.filter((s) => s.menu && s.area === 'logs');
    expect(logScreens.length).toBeGreaterThan(0);
    for (const screen of logScreens) {
      expect(hiddenFromMenu(screen, menu)).toBe(true);
    }
    expect(hiddenFromMenu(screenById('xlog'), undefined)).toBe(false);
    // The side menu's item list follows the setting.
    const all = () => true;
    expect(menuItems('apm', all, menu).map((s) => s.id)).not.toContain('xlog');
    expect(menuItems('apm', all).map((s) => s.id)).toContain('xlog');
    expect(menuItems('logs', all, menu)).toEqual([]);
  });

  it('T-UI-562 shows Beta for the registry beta screens (Network, SLO) and for those the server lists', () => {
    const network = SCREENS.filter((s) => s.menu && s.area === 'infrastructure');
    expect(network.length).toBeGreaterThan(0);
    for (const screen of network) {
      expect(isBeta(screen, undefined)).toBe(true);
    }
    expect(isBeta(screenById('slos'), undefined)).toBe(true);
    expect(isBeta(screenById('dashboard'), undefined)).toBe(false);
    expect(isBeta(screenById('dashboard'), { ...NONE, beta_screens: ['dashboard'] })).toBe(true);
  });

  it('T-UI-562 lists every area with its menu screens for the card, the fixed ones marked', () => {
    const choices = menuChoices();
    expect(choices[0]?.area).toBe('overview');
    expect(choices[0]?.hideable).toBe(false);
    expect(choices[0]?.screens.map((s) => [s.id, s.hideable])).toEqual([
      ['live', false],
      ['overview', false],
    ]);
    const admin = choices.find((c) => c.area === 'admin');
    expect(admin?.screens.every((s) => !s.hideable)).toBe(true);
    const network = choices.find((c) => c.area === 'infrastructure');
    expect(network?.screens.every((s) => s.beta && s.hideable)).toBe(true);
    // Saved names are sorted and unique, unknown ones dropped.
    expect(menuUpdate(['logs', 'logs', 'nope'], ['xlog', 'dashboard', 'xlog', 'ghost'])).toEqual({
      hidden_areas: ['logs'],
      hidden_screens: ['dashboard', 'xlog'],
    });
  });
});

describe('live console registry (T-UI-567)', () => {
  it('T-UI-567 puts the live console first in the overview area, before the overview, and opens it in kiosk mode', () => {
    const overviewArea = SCREENS.filter((s) => s.menu && s.area === 'overview').map((s) => s.id);
    expect(overviewArea).toEqual(['live', 'overview']);
    const live = screenById('live');
    expect(live.path).toBe('live');
    expect(live.scope).toBe('global');
    expect(live.permission).toBe('view');
    expect(kioskApplies(true, live)).toBe(true);
    expect(kioskApplies(false, live)).toBe(false);
  });
});
