// SPDX-License-Identifier: Apache-2.0
//
// Areas of the integrated monitoring UI (docs/15 §3.2, §3.3, ADR-0011 C-293, C-295 (5)): every
// screen belongs to one area (overview, APM, databases, infrastructure (network devices, C-307),
// logs, alerts, dashboards, administration), the side menu lists the menu screens area by area,
// and the top bar puts the area's entity selector next to the global environment, team and time
// controls: the application in APM (and on every application route), the database instance in
// Databases, nothing elsewhere.

/** Areas in menu order (docs/20 §7). */
export const AREAS = [
  'overview',
  'apm',
  'databases',
  'infrastructure',
  'logs',
  'alerts',
  'dashboards',
  'admin',
] as const;

export type Area = (typeof AREAS)[number];

/**
 * Areas hidden until a later stage builds their screens (C-295 (5)). Empty since infrastructure
 * opened with the network device screens (ADR-0011 C-307, PD-6: menu "Network"; hosts join it in
 * stage 3). The menu leaves out an area without screens anyway; the set says it on purpose, so a
 * screen given an area too early stays out of the menu until the stage opens it.
 */
export const HIDDEN_AREAS: ReadonlySet<Area> = new Set<Area>([]);

/**
 * Areas folded until the user opens them (readability audit O-03; the current screen's area is
 * always open): alerts (the top bar's bell leads to the alert history), dashboards (custom
 * dashboards and the metrics explorer; folded since the Network item of the infrastructure area
 * took its 32px, ADR-0011 C-307) and administration, so that at 1366×768 every other item and the
 * administration heading show without scrolling the menu (T-UI-157).
 */
export const DEFAULT_FOLDED_AREAS: ReadonlySet<Area> = new Set<Area>([
  'alerts',
  'dashboards',
  'admin',
]);

/** The entity selector of the top bar: the application, the database instance or none. */
export type EntitySelector = 'app' | 'database' | null;

/** The screen fields the area rules need (screens.ts ScreenDef). */
export interface AreaScreen {
  readonly scope: 'app' | 'global';
  readonly area: Area | null;
}

/**
 * The entity selector of a screen (C-293): every application route needs its application (the
 * logs screen of the Logs area included), the other APM screens keep "All applications", the
 * Databases area chooses a database instance, and the other areas have none. A route without a
 * screen (the not-found page) under /apps/:appId keeps the application selector.
 */
export function entitySelectorOf(screen: AreaScreen | null, appId: number | null): EntitySelector {
  if (screen === null) {
    return appId === null ? null : 'app';
  }
  if (screen.scope === 'app' || screen.area === 'apm') {
    return 'app';
  }
  return screen.area === 'databases' ? 'database' : null;
}
