// SPDX-License-Identifier: Apache-2.0
//
// Navigation icons of the side menu (docs/15 §3.3) and the line icons of the top bar and shared
// components (Notice, RowActions, the not-found page), from the bundled Ant Design set (docs/15 §2:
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
  'reports',
  'dashboard',
  'xlog',
  'active',
  'instances',
  'map',
  'services',
  'sql',
  'external',
  'errors',
  'logs',
  // The live console (ADR-0011 C-329), first item of the overview area.
  'live',
  'overview',
  // Areas of ADR-0011 C-293: the database list, the metrics explorer, database monitoring.
  'databases',
  // The database area menu (docs/26 §2.1, ADR-0011 C-326): live sessions and queries.
  'databases-live',
  'databases-queries',
  // DB-ANALYSIS (docs/26 §2.1.4 to §2.1.6): changes, analysis and recommendations.
  'databases-events',
  'databases-analysis',
  'databases-recommendations',
  'metrics',
  'admin-integrations',
  // The Infrastructure area (ADR-0011 C-307): network devices and their administration.
  'network',
  'admin-network',
  // The network area menu (docs/26 §3, ADR-0011 C-327).
  'network-devices',
  'network-interfaces',
  'network-topology',
  'network-events',
  'network-facility',
  'network-performance',
  // Hosts and Kafka (docs/27 §4, ADR-0011 C-336, C-335).
  'hosts',
  'kafka',
  // AWS resources (docs/27 §3.1.8, ADR-0011 C-347).
  'aws-resources',
  'alerts',
  'slos',
  'incidents',
  'alert-rules',
  'alert-routing',
  'alert-channels',
  'alert-maintenance',
  'admin-apps',
  'admin-pending',
  'admin-instances',
  'admin-tokens',
  'admin-config',
  'admin-users',
  'admin-teams',
  'admin-audit',
  'admin-privacy',
  'licenses',
  'about',
  // Headings of folded areas (docs/26 §1, ADR-0011 C-325): APM and administration; the other
  // areas use their first screen's icon.
  'area-apm',
  'area-admin',
  'menu-collapse',
  'menu-expand',
  // Shell and shared components (docs/15 §13.1: 16px line icons, no emoji).
  'bell',
  'account',
  'more',
  'notice-info',
  'notice-warn',
  'notice-error',
  'notice-success',
  'close',
  'not-found',
  // Trace rows (docs/15 §9.5): critical path, caller HTTP step, external call, not collected yet,
  // not instrumented.
  'trace-critical',
  'trace-call',
  'trace-external',
  'trace-pending',
  'trace-unknown',
  // List navigation of a detail screen (back, previous, next).
  'arrow-left',
  'chevron-left',
  'chevron-right',
  // Copy a value (ids, URLs) next to it (CopyValueButton, design round 5).
  'copy',
  // Database monitoring (docs/21 §8, ADR-0011 C-306): plan node kinds (table scan, index access,
  // join, sort, aggregate, other) and a blocking session.
  'plan-scan',
  'plan-index',
  'plan-join',
  'plan-sort',
  'plan-aggregate',
  'plan-other',
  'lock',
  'chevron-down',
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
