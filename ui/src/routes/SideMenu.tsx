// SPDX-License-Identifier: Apache-2.0
//
// Side menu (docs/15 §3.3, ADR-0011 C-293, C-295 (5)): the areas of the integrated monitoring UI,
// in order overview, APM, databases, infrastructure (network devices, ADR-0011 C-307), logs,
// alerts, dashboards and administration (routes/areas.ts). An area with one menu screen is that
// screen's item alone (no heading: "Overview", "Databases", "Network", "Logs"); an area with more
// has a heading that folds it (readability audit O-03): the area of the current screen (detail
// screens included) is always open, alerts, dashboards and administration start folded, and the
// areas the user opened or folded stay so in this browser ('argos.ui.sidebar.groups'); at
// 1366×768 every item above administration fits without scrolling. A few long names have a shorter menu label (shell:menuLabel.*); the page title
// keeps the full name. About and the open-source licences are in the account menu.
//
// Application screens keep their place on routes without an application: they open the same
// screen of the most recently used application the user can still see (as the g shortcuts do),
// named once above the first area of them; without one they are shown unavailable, with the hint
// to open an application from the overview (ADR-0010 C-271). The current item is scrolled into
// view on every route change and marked by its background and accent edge (not bold) and by
// aria-current; the heading of the current area says so to screen readers.
//
// Keyboard (WAI-ARIA disclosure navigation): Tab moves through the items and area headings as
// usual; Up/Down move between them, Home/End to the first and last; Right opens a folded area,
// Left folds an open one or, on an item, moves to its area's heading. The collapsed menu (an icon
// rail, 'argos.ui.sidebar') shows every item and no fold buttons, so the focus never lands on a
// hidden control.
// Items the user's role cannot open are hidden (useCan; the server enforces regardless). Links
// carry the global state (docs/15 §5). A menu screen whose path prefixes another's ("alerts" of
// "alerts/rules") matches its own path only (NavLink `end`), so one item is highlighted at a time.
import { useQuery } from '@tanstack/react-query';
import { useEffect, useRef, useState, type KeyboardEvent as ReactKeyboardEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { NavLink, useLocation } from 'react-router';

import { countAlertHealthFindings } from '../api/alertHealth';
import type { App } from '../api/apps';
import { queryKeys } from '../api/queryKeys';
import { hasNavIcon, NavIcon } from '../components/NavIcon';
import { SafeText } from '../components/SafeText';
import { useAuthStore } from '../state/authStore';
import { can } from '../state/permissions';
import { readRecentApps, readSidebarGroups, writeSidebarGroups } from '../state/preferences';
import { useUiStore } from '../state/uiStore';

import { AREAS, DEFAULT_FOLDED_AREAS, HIDDEN_AREAS, type Area } from './areas';
import { useAppId, useCarriedNavigation, useCurrentScreen } from './navigation';
import { SCREENS, type ScreenDef } from './screens';
import { useApps } from './TopBar';

/** Shorter menu labels for names that do not fit the 200px menu (O-03); others use the screen's. */
const MENU_LABELS = {
  adminPending: 'shell:menuLabel.adminPending',
  adminInstances: 'shell:menuLabel.adminInstances',
  adminIntegrations: 'shell:menuLabel.adminIntegrations',
  alertRouting: 'shell:menuLabel.alertRouting',
  alertChannels: 'shell:menuLabel.alertChannels',
  alertMaintenance: 'shell:menuLabel.alertMaintenance',
} as const;
type MenuLabelKey = (typeof MENU_LABELS)[keyof typeof MENU_LABELS];

/** The short menu label key of a screen label, if it has one. */
function menuLabelKey(label: string): MenuLabelKey | undefined {
  return (MENU_LABELS as Readonly<Partial<Record<string, MenuLabelKey>>>)[label];
}

const AREA_KEYS = {
  overview: 'shell:menu.area.overview',
  apm: 'shell:menu.area.apm',
  databases: 'shell:menu.area.databases',
  infrastructure: 'shell:menu.area.infrastructure',
  logs: 'shell:menu.area.logs',
  alerts: 'shell:menu.area.alerts',
  dashboards: 'shell:menu.area.dashboards',
  admin: 'shell:menu.area.admin',
} as const satisfies Record<Area, string>;

/**
 * Whether an area is folded: the current screen's area never (unless the user just folded it on
 * this screen), the others by the user's stored choice, else by default (alerts, administration).
 */
export function areaFolded(
  area: Area,
  currentArea: Area | null,
  stored: Readonly<Record<string, boolean>>,
  transient: { readonly area: Area; readonly folded: boolean } | null,
): boolean {
  if (area === currentArea) {
    return transient !== null && transient.area === area ? transient.folded : false;
  }
  return stored[area] ?? DEFAULT_FOLDED_AREAS.has(area);
}

/**
 * The menu screens of an area the user may open, in registry order. Application screens are listed
 * on routes without an application too (docs/15 §3.3), so the menu keeps the same items in the
 * same places on every screen. A hidden area (none since C-307, routes/areas.ts) has none.
 */
export function menuItems(area: Area, allowed: (screen: ScreenDef) => boolean): ScreenDef[] {
  if (HIDDEN_AREAS.has(area)) {
    return [];
  }
  return SCREENS.filter((screen) => screen.menu && screen.area === area && allowed(screen));
}

/** The areas the menu shows for a user, each with its items (areas without items left out). */
export function menuAreas(
  allowed: (screen: ScreenDef) => boolean,
): { readonly area: Area; readonly items: ScreenDef[] }[] {
  return AREAS.map((area) => ({ area, items: menuItems(area, allowed) })).filter(
    (entry) => entry.items.length > 0,
  );
}

/**
 * True for a menu screen whose path is a prefix of another menu screen's path: it is matched
 * exactly (NavLink `end`), so "Alert history" (/alerts) is not highlighted on /alerts/rules.
 */
export function needsExactMatch(screen: ScreenDef): boolean {
  return SCREENS.some(
    (other) =>
      other !== screen &&
      other.menu &&
      other.scope === screen.scope &&
      other.path.startsWith(`${screen.path}/`),
  );
}

/**
 * The application the application screens open on a route without one: the most recently used
 * application that is still in the user's application list (null while the list loads, when the
 * user has used none, or when none of them can be seen any more).
 */
export function fallbackApp(recentIds: readonly number[], apps: readonly App[]): App | null {
  for (const id of recentIds) {
    const app = apps.find((candidate) => candidate.app_id === id);
    if (app !== undefined) {
      return app;
    }
  }
  return null;
}

/** Focusable menu controls in order: items, area headings and the collapse toggle. */
const FOCUSABLE = 'a.side-menu__link, button.side-menu__fold, button.side-menu__toggle';

/** The class of an area: one-screen areas have no heading; the last one keeps clear of the toggle. */
function groupClassName(single: boolean, last: boolean): string {
  const names = ['side-menu__group'];
  if (single) {
    names.push('side-menu__group--single');
  }
  if (last) {
    names.push('side-menu__group--last');
  }
  return names.join(' ');
}

export function SideMenu() {
  const { t } = useTranslation(['common', 'shell']);
  const appId = useAppId();
  const role = useAuthStore((s) => s.role);
  const granted = useAuthStore((s) => s.permissions);
  const appAccess = useAuthStore((s) => s.appAccess);
  const collapsed = useUiStore((s) => s.sidebarCollapsed);
  const setCollapsed = useUiStore((s) => s.setSidebarCollapsed);
  const { hrefFor } = useCarriedNavigation();
  const allowed = (screen: ScreenDef): boolean => can(screen.permission, role, granted, appAccess);
  const current = useCurrentScreen();
  const { pathname } = useLocation();
  const navRef = useRef<HTMLElement>(null);
  const { apps } = useApps();
  // The recent applications change when an application route opens (AppLayout): read on every
  // render (a small localStorage read; the menu renders on route changes).
  const recentIds = readRecentApps();
  const fallback = appId === null ? fallbackApp(recentIds, apps) : null;
  const linkAppId = appId ?? fallback?.app_id ?? null;

  // Folded areas (O-03): the user's choices are kept per browser; folding the current screen's
  // area lasts until the route moves to another area.
  const currentArea = current?.area ?? null;
  const [stored, setStored] = useState<Readonly<Record<string, boolean>>>(readSidebarGroups);
  const [transient, setTransient] = useState<{
    readonly area: Area;
    readonly folded: boolean;
    readonly on: Area | null;
  } | null>(null);
  const transientNow = transient !== null && transient.on === currentArea ? transient : null;
  const folded = (area: Area): boolean =>
    !collapsed && areaFolded(area, currentArea, stored, transientNow);
  const setFolded = (area: Area, next: boolean): void => {
    if (area === currentArea) {
      setTransient({ area, folded: next, on: currentArea });
      return;
    }
    const choices = { ...stored, [area]: next };
    setStored(choices);
    writeSidebarGroups(choices);
  };
  const areas = menuAreas(allowed);
  const foldKey = areas.map(({ area }) => (folded(area) ? '1' : '0')).join('');

  // The current item in view after every route change (the menu scrolls on its own).
  useEffect(() => {
    const active = navRef.current?.querySelector<HTMLElement>('.side-menu__link--active');
    if (active !== null && active !== undefined && typeof active.scrollIntoView === 'function') {
      active.scrollIntoView({ block: 'nearest' });
    }
  }, [pathname, foldKey]);
  // The application hint: once, above the first area with application screens.
  const hintArea =
    appId === null
      ? areas.find(({ items }) => items.some((screen) => screen.scope === 'app'))?.area
      : undefined;

  // Arrow keys of every menu control (items, area headings, the collapse toggle).
  const onKeyDown = (event: ReactKeyboardEvent<HTMLElement>): void => {
    if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) {
      return;
    }
    const nav = navRef.current;
    const target = event.currentTarget;
    if (nav === null) {
      return;
    }
    const controls = [...nav.querySelectorAll<HTMLElement>(FOCUSABLE)].filter(
      (element) => element.closest('[hidden]') === null,
    );
    const index = controls.indexOf(target);
    if (index < 0) {
      return;
    }
    const focusAt = (next: number): void => {
      controls[Math.max(0, Math.min(controls.length - 1, next))]?.focus();
    };
    const area = target.dataset.area as Area | undefined;
    switch (event.key) {
      case 'ArrowDown':
        focusAt(index + 1);
        break;
      case 'ArrowUp':
        focusAt(index - 1);
        break;
      case 'Home':
        focusAt(0);
        break;
      case 'End':
        focusAt(controls.length - 1);
        break;
      case 'ArrowRight':
        if (area === undefined || !target.classList.contains('side-menu__fold')) {
          return;
        }
        if (folded(area)) {
          setFolded(area, false);
        }
        break;
      case 'ArrowLeft':
        if (area === undefined) {
          return;
        }
        if (target.classList.contains('side-menu__fold')) {
          if (!folded(area)) {
            setFolded(area, true);
          }
        } else {
          const heading = nav.querySelector<HTMLElement>(
            `button.side-menu__fold[data-area="${area}"]`,
          );
          if (heading === null) {
            return;
          }
          heading.focus();
        }
        break;
      default:
        return;
    }
    event.preventDefault();
  };

  return (
    <nav
      ref={navRef}
      className="argos-shell__menu side-menu"
      aria-label={t('shell:menu.label')}
      data-testid="side-menu"
      data-collapsed={collapsed}
    >
      {areas.map(({ area, items }, index) => {
        const single = items.length === 1;
        const groupClass = groupClassName(single, index === areas.length - 1);
        const isFolded = !single && folded(area);
        const isCurrent = area === currentArea;
        const areaName = t(AREA_KEYS[area]);
        const hint =
          area === hintArea && !isFolded ? (
            fallback === null ? (
              <p className="side-menu__hint" data-testid={`side-menu-hint-${area}`}>
                {t('shell:menu.appRequired')}
              </p>
            ) : (
              <p
                className="side-menu__hint side-menu__hint--app"
                data-testid={`side-menu-hint-${area}`}
              >
                <span>{t('shell:menu.lastApp')}</span>{' '}
                <SafeText value={fallback.name} className="side-menu__hint-name" />{' '}
                <span className="side-menu__hint-env">
                  <SafeText value={fallback.env} />
                </span>
              </p>
            )
          ) : null;
        const list = (
          <ul id={`side-menu-list-${area}`} className="side-menu__list" hidden={isFolded}>
            {items.map((screen) => (
              <MenuItem
                key={screen.id}
                screen={screen}
                area={single ? undefined : area}
                appId={screen.scope === 'app' ? linkAppId : appId}
                collapsed={collapsed}
                hrefFor={hrefFor}
                onKeyDown={onKeyDown}
              />
            ))}
          </ul>
        );
        if (single) {
          return (
            <div key={area} className={groupClass} data-area={area} data-current={isCurrent}>
              {hint}
              {list}
            </div>
          );
        }
        return (
          <section
            key={area}
            className={groupClass}
            aria-labelledby={`side-menu-${area}`}
            data-area={area}
            data-current={isCurrent}
          >
            <h2 id={`side-menu-${area}`} className="side-menu__heading">
              {collapsed ? (
                // The icon rail shows every item: no fold button to land on while it is hidden.
                <span>{areaName}</span>
              ) : (
                <button
                  type="button"
                  className="side-menu__fold"
                  aria-expanded={!isFolded}
                  aria-controls={`side-menu-list-${area}`}
                  data-area={area}
                  onClick={() => {
                    setFolded(area, !isFolded);
                  }}
                  onKeyDown={onKeyDown}
                  data-testid={`side-menu-fold-${area}`}
                >
                  <span>{areaName}</span>
                  {isCurrent && (
                    <span className="visually-hidden">{t('shell:menu.currentArea')}</span>
                  )}
                  <span
                    className="side-menu__fold-mark"
                    data-folded={isFolded}
                    aria-hidden="true"
                  />
                </button>
              )}
            </h2>
            {hint}
            {list}
          </section>
        );
      })}
      {/* Last in the menu and pinned to its bottom edge, so it stays in place on every screen. */}
      <button
        type="button"
        className="side-menu__toggle"
        aria-expanded={!collapsed}
        title={collapsed ? t('shell:menu.expand') : undefined}
        onClick={() => {
          setCollapsed(!collapsed);
        }}
        onKeyDown={onKeyDown}
        data-testid="side-menu-toggle"
      >
        <span className="side-menu__icon" aria-hidden="true">
          <NavIcon name={collapsed ? 'menu-expand' : 'menu-collapse'} />
        </span>
        <span className="side-menu__label">
          {collapsed ? t('shell:menu.expand') : t('shell:menu.collapse')}
        </span>
      </button>
    </nav>
  );
}

/** One menu item: a link, or the unavailable entry of an application screen without one. */
function MenuItem({
  screen,
  area,
  appId,
  collapsed,
  hrefFor,
  onKeyDown,
}: {
  readonly screen: ScreenDef;
  /** The foldable area the item is in (Left moves to its heading); none for a single item. */
  readonly area: Area | undefined;
  /** The application the item opens (application screens), or the route's. */
  readonly appId: number | null;
  readonly collapsed: boolean;
  readonly hrefFor: (screen: ScreenDef, appId?: number | null) => string;
  readonly onKeyDown: (event: ReactKeyboardEvent<HTMLElement>) => void;
}) {
  const { t } = useTranslation(['common', 'shell']);
  const short = menuLabelKey(screen.label);
  const label = short === undefined ? t(`shell:screen.${screen.label}`) : t(short);
  const icon = (
    <span className="side-menu__icon" aria-hidden="true">
      {hasNavIcon(screen.id) && <NavIcon name={screen.id} />}
    </span>
  );
  if (screen.scope === 'app' && appId === null) {
    // Not a link: the screen needs an application (docs/15 §3.3).
    return (
      <li>
        <span
          className="side-menu__link side-menu__link--unavailable"
          aria-disabled="true"
          title={
            collapsed ? `${label} · ${t('shell:menu.appRequired')}` : t('shell:menu.appRequired')
          }
          data-testid={`side-menu-${screen.id}-unavailable`}
        >
          {icon}
          <span className="side-menu__label">{label}</span>
        </span>
      </li>
    );
  }
  return (
    <li>
      <NavLink
        to={hrefFor(screen, appId)}
        end={needsExactMatch(screen)}
        className={({ isActive }) =>
          isActive ? 'side-menu__link side-menu__link--active' : 'side-menu__link'
        }
        title={collapsed ? label : undefined}
        data-area={area}
        onKeyDown={onKeyDown}
        data-testid={`side-menu-${screen.id}`}
      >
        {icon}
        <span className="side-menu__label">{label}</span>
        {screen.id === 'alerts' ? <HealthBadge /> : null}
      </NavLink>
    </li>
  );
}

/**
 * The alert setup health badge of "Alert history" (ADR-0010 C-285 (5)): the critical and warn
 * findings the user may see, refreshed every 5 minutes; nothing when there are none or the check
 * cannot be read.
 */
function HealthBadge() {
  const { t } = useTranslation(['shell']);
  const query = useQuery({
    queryKey: [...queryKeys.alerts.health(), 'count'] as const,
    queryFn: ({ signal }) => countAlertHealthFindings(signal),
    refetchInterval: 300_000,
    staleTime: 60_000,
    retry: false,
  });
  const count = query.data ?? 0;
  if (count === 0) {
    return null;
  }
  return (
    <span
      className="side-menu__badge"
      role="status"
      aria-label={t('shell:menu.healthBadge', { count })}
      data-testid="side-menu-alerts-health"
      data-count={count}
    >
      {count > 99 ? '99+' : count}
    </span>
  );
}
