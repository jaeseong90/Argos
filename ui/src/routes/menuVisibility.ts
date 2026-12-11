// SPDX-License-Identifier: Apache-2.0
//
// Menu visibility rules (docs/15 §3.3, ADR-0011 C-332): an administrator may hide areas and menu
// screens from the side menu (PG setting `ui.menu`, GET /ui/menu). The overview and administration
// areas, the live console, the overview and every administration screen cannot be hidden. Hiding
// changes the menu only: the route still opens (a small "hidden from the menu" note says so) and
// permissions stay what they are (SEC-139). Beta screens carry a "Beta" badge in the menu: those
// the registry marks (`beta`, shown before the setting is read) and those the server lists.
import type { UiMenu } from '../api/uiMenu';

import { AREAS, type Area } from './areas';
import { SCREENS, type ScreenDef } from './screens';

/** Areas that cannot be hidden (C-332 (1)). */
export const FIXED_AREAS: ReadonlySet<Area> = new Set<Area>(['overview', 'admin']);

/** The fields of a screen the visibility rules need. */
export type MenuScreen = Pick<ScreenDef, 'id' | 'area' | 'menu'> & { readonly beta?: boolean };

/** True when an area may be hidden. */
export function areaHideable(area: Area): boolean {
  return !FIXED_AREAS.has(area);
}

/**
 * True when a menu screen may be hidden: a menu screen of a hideable area (the live console and the
 * overview are in the overview area, the administration screens in the administration area).
 */
export function screenHideable(screen: MenuScreen): boolean {
  return screen.menu && screen.area !== null && areaHideable(screen.area);
}

/** The hidden areas of a setting that the menu honours (known and hideable). */
export function hiddenAreas(menu: UiMenu | undefined): ReadonlySet<Area> {
  const known = new Set<string>(AREAS);
  return new Set(
    (menu?.hidden_areas ?? []).filter(
      (name): name is Area => known.has(name) && areaHideable(name as Area),
    ),
  );
}

/**
 * True when the menu leaves the screen out: it may be hidden and the setting hides it or its area.
 * Without a setting (not read yet, or the read failed) nothing is hidden.
 */
export function hiddenFromMenu(screen: MenuScreen, menu: UiMenu | undefined): boolean {
  if (menu === undefined || !screenHideable(screen) || screen.area === null) {
    return false;
  }
  return hiddenAreas(menu).has(screen.area) || menu.hidden_screens.includes(screen.id);
}

/** True when the menu shows the "Beta" badge next to the screen. */
export function isBeta(screen: MenuScreen, menu: UiMenu | undefined): boolean {
  return screen.beta === true || (menu?.beta_screens.includes(screen.id) ?? false);
}

/** One row of the administrator's card: an area and its menu screens. */
export interface MenuChoiceArea {
  readonly area: Area;
  readonly hideable: boolean;
  readonly screens: readonly MenuChoiceScreen[];
}

export interface MenuChoiceScreen {
  readonly id: string;
  readonly label: ScreenDef['label'];
  readonly hideable: boolean;
  readonly beta: boolean;
}

/** Every area with its menu screens in menu order (the card lists all, whatever the role). */
export function menuChoices(screens: readonly ScreenDef[] = SCREENS): MenuChoiceArea[] {
  return AREAS.map((area) => ({
    area,
    hideable: areaHideable(area),
    screens: screens
      .filter((screen) => screen.menu && screen.area === area)
      .map((screen) => ({
        id: screen.id,
        label: screen.label,
        hideable: screenHideable(screen),
        beta: screen.beta === true,
      })),
  })).filter((entry) => entry.screens.length > 0);
}

/** What the card saves: only hideable names, sorted, without duplicates. */
export function menuUpdate(
  hiddenAreaNames: Iterable<string>,
  hiddenScreenIds: Iterable<string>,
  screens: readonly ScreenDef[] = SCREENS,
): { hidden_areas: string[]; hidden_screens: string[] } {
  const areas = [...new Set(hiddenAreaNames)]
    .filter((name) => (AREAS as readonly string[]).includes(name) && areaHideable(name as Area))
    .sort();
  const byId = new Map(screens.map((screen) => [screen.id, screen]));
  const ids = [...new Set(hiddenScreenIds)]
    .filter((id) => {
      const screen = byId.get(id);
      return screen !== undefined && screenHideable(screen);
    })
    .sort();
  return { hidden_areas: areas, hidden_screens: ids };
}
