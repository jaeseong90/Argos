// SPDX-License-Identifier: Apache-2.0
//
// Which applications the live console shows (docs/15 §9.24, ADR-0011 C-329 (1)): the `apps` key
// when the viewer chose some (ids the viewer can no longer see are left out), else every visible
// application of the environment and team filter by recent TPS (highest first, then by name), the
// first 12; when more are visible the screen says "showing 12" next to the selector.
import { LIVE_MAX_APPS } from '../../state/liveUrlState';

/** The fields of an application row the choice needs (overview row or application). */
export interface SelectableApp {
  readonly app_id: number;
  readonly name: string;
  readonly tps?: number | null;
}

export interface LiveAppChoice {
  /** The applications shown, in display order (at most 12). */
  readonly appIds: readonly number[];
  /** The default choice was cut at 12 (more applications are visible). */
  readonly truncated: boolean;
  /** Ids of the `apps` key the viewer cannot see (left out). */
  readonly unknown: readonly number[];
  /** The viewer chose the applications (the `apps` key), not the default. */
  readonly chosen: boolean;
}

function byTps(a: SelectableApp, b: SelectableApp): number {
  const ta = a.tps ?? -1;
  const tb = b.tps ?? -1;
  if (ta !== tb) {
    return tb - ta;
  }
  const name = a.name.localeCompare(b.name);
  return name !== 0 ? name : a.app_id - b.app_id;
}

/** The default choice: visible applications by recent TPS, the first 12. */
export function defaultLiveApps(apps: readonly SelectableApp[]): {
  readonly appIds: number[];
  readonly truncated: boolean;
} {
  const sorted = [...apps].sort(byTps);
  return {
    appIds: sorted.slice(0, LIVE_MAX_APPS).map((app) => app.app_id),
    truncated: sorted.length > LIVE_MAX_APPS,
  };
}

/**
 * The applications to show. `chosen` is the `apps` key (undefined: the default); `visible` the
 * applications the viewer may see in the current scope (the overview rows); `known` every
 * application the viewer may see (for chosen ids outside the scope's environment).
 */
export function liveAppChoice(
  chosen: readonly number[] | undefined,
  visible: readonly SelectableApp[],
  known: readonly { readonly app_id: number }[] = visible,
): LiveAppChoice {
  if (chosen === undefined || chosen.length === 0) {
    const fallback = defaultLiveApps(visible);
    return { ...fallback, unknown: [], chosen: false };
  }
  const ids = new Set([...visible, ...known].map((app) => app.app_id));
  const appIds = chosen.filter((id) => ids.has(id)).slice(0, LIVE_MAX_APPS);
  const unknown = chosen.filter((id) => !ids.has(id));
  return { appIds, truncated: false, unknown, chosen: true };
}
