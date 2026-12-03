// SPDX-License-Identifier: Apache-2.0
//
// Tile/table choice of the overview (docs/15 §9.1 "카드/표 전환은 localStorage", §9.13, ADR-0010
// C-264 (1)): a per-browser preference under argos.ui.* (docs/15 §4.1). Without a stored choice the
// view follows the number of visible applications: tiles up to TILE_VIEW_MAX_APPS, the table above
// (the table keeps the 1366×768 30-row rule, T-E2E-090). The stored value of the tile view stays
// 'cards' (the name of the earlier card view), so a choice made before the redesign still applies.
// Reads and writes never throw: storage may be disabled, full or missing (private windows,
// previews). The key is written as a literal at each call (lint rule argos/no-token-storage).

export type OverviewView = 'table' | 'cards';

/** Most visible applications for which the tiles are the default view (C-264 (1)). */
export const TILE_VIEW_MAX_APPS = 12;

/** The remembered view, or null when nothing (valid) is stored or storage fails. */
export function readOverviewView(): OverviewView | null {
  try {
    const value = localStorage.getItem('argos.ui.overviewView');
    return value === 'cards' || value === 'table' ? value : null;
  } catch {
    return null;
  }
}

/** Remembers the view; a storage failure only means it is not remembered. */
export function writeOverviewView(view: OverviewView): void {
  try {
    localStorage.setItem('argos.ui.overviewView', view);
  } catch {
    // Not remembered: the choice still applies to this page.
  }
}

/** The view without a stored choice: tiles for up to 12 visible applications, else the table. */
export function defaultOverviewView(visibleApps: number): OverviewView {
  return visibleApps <= TILE_VIEW_MAX_APPS ? 'cards' : 'table';
}
