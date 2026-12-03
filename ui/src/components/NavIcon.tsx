// SPDX-License-Identifier: Apache-2.0
//
// Navigation icons of the side menu (docs/15 §3.3), from the bundled Ant Design set (docs/15 §2:
// icons bundled, no external load). A name is the id of the menu screen (routes/screens.ts) or
// one of the menu's own controls. Decorative: the caller hides it from assistive technology and
// gives the link or button its name. The glyphs (about 8 KiB gzip) are a chunk of their own,
// loaded after the shell renders, so they stay off the initial path (docs/15 §14); the caller
// gives the icon a fixed-size slot, so nothing moves when they arrive.
import { lazy, Suspense } from 'react';

export const NAV_ICON_NAMES = [
  'dashboards',
  'explore',
  'compare',
  'dashboard',
  'xlog',
  'active',
  'instances',
  'map',
  'services',
  'sql',
  'external',
  'errors',
  'overview',
  'alerts',
  'alert-rules',
  'alert-channels',
  'admin-apps',
  'admin-pending',
  'admin-instances',
  'admin-tokens',
  'admin-config',
  'admin-users',
  'admin-audit',
  'admin-privacy',
  'licenses',
  'about',
  'menu-collapse',
  'menu-expand',
] as const;

export type NavIconName = (typeof NAV_ICON_NAMES)[number];

const NAMES: ReadonlySet<string> = new Set(NAV_ICON_NAMES);

/** Whether `name` (a menu screen id) has an icon. */
export function hasNavIcon(name: string): name is NavIconName {
  return NAMES.has(name);
}

const Glyph = lazy(() => import('./navIconGlyphs'));

export function NavIcon({ name }: { readonly name: NavIconName }) {
  return (
    <Suspense fallback={null}>
      <Glyph name={name} />
    </Suspense>
  );
}
