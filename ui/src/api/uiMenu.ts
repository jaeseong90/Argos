// SPDX-License-Identifier: Apache-2.0
//
// Menu visibility (docs/14 `/ui/menu`, docs/15 §3.3, ADR-0011 C-332): the areas and screens an
// administrator hid from the side menu and the screens marked beta. `GET /ui/menu` (every role)
// is read once per session with a short stale time; `PUT /admin/ui/menu` (administrators, audited)
// saves the hidden areas and screens. Hiding is a menu matter only, never a permission: a hidden
// screen still opens by its address (SEC-139). Names are the area ids of routes/areas.ts and the
// screen ids of routes/screens.ts; the server refuses unknown and non-hideable names.
import { useQuery, type UseQueryResult } from '@tanstack/react-query';

import { z } from '../app/zod';

import { api, unwrap } from './client';
import type { components } from './generated/schema';

/** How long a read menu setting is fresh (the menu reads it once per session, then on focus). */
export const UI_MENU_STALE_MS = 60_000;

const Name = z.string().min(1).max(64);

const UiMenuSchema = z.object({
  hidden_areas: z.array(Name).max(100).optional().default([]),
  hidden_screens: z.array(Name).max(256).optional().default([]),
  beta_screens: z.array(Name).max(256).optional().default([]),
});

/** The menu setting as the screens use it. */
export interface UiMenu {
  readonly hidden_areas: readonly string[];
  readonly hidden_screens: readonly string[];
  readonly beta_screens: readonly string[];
}

/** What an administrator saves. */
export interface UiMenuUpdate {
  readonly hidden_areas: readonly string[];
  readonly hidden_screens: readonly string[];
}

/** The setting of a response body, or the empty setting when it does not validate. */
export function parseUiMenu(data: unknown): UiMenu {
  const parsed = UiMenuSchema.safeParse(data);
  return parsed.success ? parsed.data : { hidden_areas: [], hidden_screens: [], beta_screens: [] };
}

/** The bodies as the generated client types them (the answer is validated again above). */
export type UiMenuBody = components['schemas']['UiMenu'];
export type UiMenuUpdateBody = components['schemas']['UiMenuUpdateRequest'];

export async function getUiMenu(signal?: AbortSignal): Promise<UiMenu> {
  const result = await unwrap(api().client.GET('/api/v1/ui/menu', { signal }));
  return parseUiMenu(result.data);
}

/** Saves the hidden areas and screens (sorted, deduplicated) and returns the stored setting. */
export async function putUiMenu(update: UiMenuUpdate): Promise<UiMenu> {
  const body: UiMenuUpdateBody = {
    hidden_areas: [...new Set(update.hidden_areas)].sort(),
    hidden_screens: [...new Set(update.hidden_screens)].sort(),
  };
  const result = await unwrap(api().client.PUT('/api/v1/admin/ui/menu', { body }));
  return parseUiMenu(result.data);
}

export const uiMenuKey = ['ui', 'menu'] as const;

/**
 * The menu setting for this session. A failed read hides nothing (the full menu, never a blocked
 * one); the query is not retried in a loop.
 */
export function useUiMenu(): UseQueryResult<UiMenu> {
  return useQuery({
    queryKey: uiMenuKey,
    queryFn: ({ signal }) => getUiMenu(signal),
    staleTime: UI_MENU_STALE_MS,
    retry: false,
  });
}
