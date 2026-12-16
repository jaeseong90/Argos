// SPDX-License-Identifier: Apache-2.0
//
// Side menu (docs/15 §3.3, docs/26 §1, ADR-0011 C-293, C-295 (5), C-325): the areas of the
// integrated monitoring UI, in order overview, APM, databases, infrastructure (the Network area),
// logs, alerts, dashboards and administration (routes/areas.ts). An area with one menu screen is
// that screen's item alone (no heading: "Overview", "Logs"); an area with more has a heading.
// Only the current screen's area (detail screens included) shows its items; every other area shows
// its heading alone (icon, name and status badge, a row like an item). A click on another area's
// heading opens it for a while, one at a time (a second click, or a click on another heading,
// closes it); the opened area closes when the route moves to another area, which then is the
// current one. The current area's heading folds it until the route moves to another area. Nothing
// is remembered per user: the menu is the same on every visit (C-325 replaces the folded-by-default
// areas and the stored choices of C-307 NDM-UI (1) and O-03). At 1366×768 the longest area (APM,
// twelve items) fits open without scrolling the menu (T-UI-157). A few long names have a shorter
// menu label (shell:menuLabel.*); the page title keeps the full name. About and the open-source
// licences are in the account menu.
//
// Application screens keep their place on routes without an application: they open the same
// screen of the most recently used application the user can still see (as the g shortcuts do),
// named once above the first area of them while it is open; without one they are shown
// unavailable, with the hint to open an application from the overview (ADR-0010 C-271). The
// current item is scrolled into view on every route change and marked by its background and
// accent edge (not bold) and by aria-current; the heading of the current area says so to screen
// readers.
//
// Keyboard (WAI-ARIA disclosure navigation): Tab moves through the items and area headings as
// usual; Up/Down move between them, Home/End to the first and last; Right opens a folded area,
// Left folds an open one or, on an item, moves to its area's heading. The collapsed menu (an icon
// rail, 'argos.ui.sidebar') shows every item and no fold buttons, so the focus never lands on a
// hidden control.
// Items the user's role cannot open are hidden (useCan; the server enforces regardless); "AWS
// resources" shows only to a user who sees at least one (screens.ts `menuWhen`, C-347). Areas and
// screens an administrator hid (GET /ui/menu, ADR-0011 C-332) are left out too; their routes still
// open. Beta screens carry a "Beta" badge (screens.ts `beta`, and the server's beta list). Links
// carry the global state (docs/15 §5). A menu screen whose path prefixes another's ("alerts" of
// "alerts/rules") matches its own path only (NavLink `end`), so one item is highlighted at a time.
import { useQuery } from '@tanstack/react-query';
import { useEffect, useRef, useState, type KeyboardEvent as ReactKeyboardEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { NavLink, useLocation } from 'react-router';

import { countAlertHealthFindings } from '../api/alertHealth';
import type { App } from '../api/apps';
import { useAwsResourcesPresent } from '../api/awsResources';
import { queryKeys } from '../api/queryKeys';
import { useUiMenu, type UiMenu } from '../api/uiMenu';
import { hasNavIcon, NavIcon } from '../components/NavIcon';
import { SafeText } from '../components/SafeText';
import { useAuthStore } from '../state/authStore';
import { can } from '../state/permissions';
import { readRecentApps } from '../state/preferences';
import { useUiStore } from '../state/uiStore';

import { AREA_ICONS, AREAS, HIDDEN_AREAS, type Area } from './areas';
import { hiddenFromMenu, isBeta } from './menuVisibility';
import { useAppId, useCarriedNavigation, useCurrentScreen } from './navigation';
import { screenById, SCREENS, type ScreenDef } from './screens';
import { useApps } from './TopBar';

/** Shorter menu labels for names that do not fit the 200px menu (O-03); others use the screen's. */
const MENU_LABELS = {
  databases: 'shell:menuLabel.databases',
  databaseLive: 'shell:menuLabel.databaseLive',
  databaseQueries: 'shell:menuLabel.databaseQueries',
  databaseEvents: 'shell:menuLabel.databaseEvents',
  databaseAnalysis: 'shell:menuLabel.databaseAnalysis',
  databaseRecommendations: 'shell:menuLabel.databaseRecommendations',
  networkOverview: 'shell:menuLabel.networkOverview',
  networkDevices: 'shell:menuLabel.networkDevices',
  networkInterfaces: 'shell:menuLabel.networkInterfaces',
  networkTopology: 'shell:menuLabel.networkTopology',
  networkEvents: 'shell:menuLabel.networkEvents',
  networkFacility: 'shell:menuLabel.networkFacility',
  networkPerformance: 'shell:menuLabel.networkPerformance',
  hosts: 'shell:menuLabel.hosts',
  kafka: 'shell:menuLabel.kafka',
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
 * What the user opened or folded in the menu (C-325): another area opened for a while (one at a
 * time) and whether the current area is folded. Both last while the current area stays the same.
 */
export interface MenuFolds {
  /** The area that was current when the user chose; the choices lapse when it changes. */
  readonly on: Area | null;
  /** The other area the user opened, if any. */
  readonly peek: Area | null;
  /** The user folded the current area. */
  readonly currentFolded: boolean;
}

export const NO_FOLDS: MenuFolds = { on: null, peek: null, currentFolded: false };

/** The choices that still hold on `currentArea` (none once the current area changed). */
export function foldsOn(folds: MenuFolds, currentArea: Area | null): MenuFolds {
  return folds.on === currentArea ? folds : { ...NO_FOLDS, on: currentArea };
}

/**
 * Whether an area shows its items (C-325): the current screen's area unless the user folded it,
 * and the one other area the user opened; every other area shows its heading only.
 */
export function areaOpen(area: Area, currentArea: Area | null, folds: MenuFolds): boolean {
  const now = foldsOn(folds, currentArea);
  if (area === currentArea) {
    return !now.currentFolded;
  }
  return now.peek === area;
}

/**
 * The choices after the user opens (`open` true) or folds an area's heading: the current area
 * folds and opens in place; another area becomes the one opened for a while (replacing the one
 * opened before) or closes.
 */
export function toggleArea(
  folds: MenuFolds,
  currentArea: Area | null,
  area: Area,
  open: boolean,
): MenuFolds {
  const now = foldsOn(folds, currentArea);
  if (area === currentArea) {
    return { ...now, currentFolded: !open };
  }
  if (open) {
    return { ...now, peek: area };
  }
  return now.peek === area ? { ...now, peek: null } : now;
}

/**
 * The menu screens of an area the user may open, in registry order. Application screens are listed
 * on routes without an application too (docs/15 §3.3), so the menu keeps the same items in the
 * same places on every screen. A hidden area (none since C-307, routes/areas.ts) has none, and so
 * has an area the administrator hid; a screen the administrator hid is left out (C-332).
 */
export function menuItems(
  area: Area,
  allowed: (screen: ScreenDef) => boolean,
  menu?: UiMenu,
): ScreenDef[] {
  if (HIDDEN_AREAS.has(area)) {
    return [];
  }
  return SCREENS.filter(
    (screen) =>
      screen.menu && screen.area === area && allowed(screen) && !hiddenFromMenu(screen, menu),
  );
}

/** The areas the menu shows for a user, each with its items (areas without items left out). */
export function menuAreas(
  allowed: (screen: ScreenDef) => boolean,
  menu?: UiMenu,
): { readonly area: Area; readonly items: ScreenDef[] }[] {
  return AREAS.map((area) => ({ area, items: menuItems(area, allowed, menu) })).filter(
    (entry) => entry.items.length > 0,
  );
}

/**
 * True for a menu screen whose path is a prefix of another menu screen's path: it is matched
 * exactly (NavLink `end`), so "Alert history" (/alerts) is not highlighted on /alerts/rules.
 */
/**
 * The screen an application item opens instead (ADR-0011 C-340): its global screen
 * (`globalAlternative`) when no application can be chosen, or while that global screen is the
 * current one (the item is then the current item). Otherwise none: the item opens its own screen.
 */
export function menuTarget(
  screen: ScreenDef,
  linkAppId: number | null,
  currentId: string | undefined,
): ScreenDef | undefined {
  const alternative = screen.globalAlternative;
  if (alternative === undefined || (linkAppId !== null && currentId !== alternative)) {
    return undefined;
  }
  return screenById(alternative);
}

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
  const permitted = (screen: ScreenDef): boolean =>
    can(screen.permission, role, granted, appAccess);
  // "AWS resources" only for a user who sees one (ADR-0011 C-347); asked only when permitted.
  const awsResources = useAwsResourcesPresent(
    SCREENS.some((screen) => screen.menuWhen === 'awsResources' && permitted(screen)),
  );
  const allowed = (screen: ScreenDef): boolean =>
    permitted(screen) && (screen.menuWhen !== 'awsResources' || awsResources);
  // The administrator's menu choices (C-332): read once per session; until then nothing is hidden.
  const uiMenu = useUiMenu().data;
  const current = useCurrentScreen();
  const { pathname } = useLocation();
  const navRef = useRef<HTMLElement>(null);
  const { apps } = useApps();
  // The recent applications change when an application route opens (AppLayout): read on every
  // render (a small localStorage read; the menu renders on route changes).
  const recentIds = readRecentApps();
  const fallback = appId === null ? fallbackApp(recentIds, apps) : null;
  const linkAppId = appId ?? fallback?.app_id ?? null;

  // Open areas (C-325): the current area, and one other the user opened for a while.
  const currentArea = current?.area ?? null;
  const [choices, setChoices] = useState<MenuFolds>(NO_FOLDS);
  const folded = (area: Area): boolean => !collapsed && !areaOpen(area, currentArea, choices);
  const setFolded = (area: Area, next: boolean): void => {
    setChoices((prev) => toggleArea(prev, currentArea, area, !next));
  };
  const areas = menuAreas(allowed, uiMenu);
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
                target={menuTarget(screen, linkAppId, current?.id)}
                area={single ? undefined : area}
                appId={screen.scope === 'app' ? linkAppId : appId}
                collapsed={collapsed}
                beta={isBeta(screen, uiMenu)}
                badge={screen.id === 'alerts' && !isFolded}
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
            <h2
              id={`side-menu-${area}`}
              className={
                isFolded ? 'side-menu__heading side-menu__heading--folded' : 'side-menu__heading'
              }
            >
              {collapsed ? (
                // The icon rail shows every item: no fold button to land on while it is hidden.
                <span>{areaName}</span>
              ) : (
                // Open: a caption over the items. Folded: a row like an item, with the area's
                // icon and its status badge (C-325).
                <button
                  type="button"
                  className="side-menu__fold"
                  aria-expanded={!isFolded}
                  aria-controls={`side-menu-list-${area}`}
                  data-area={area}
                  data-folded={isFolded}
                  onClick={() => {
                    setFolded(area, !isFolded);
                  }}
                  onKeyDown={onKeyDown}
                  data-testid={`side-menu-fold-${area}`}
                >
                  {isFolded && (
                    <span className="side-menu__icon" aria-hidden="true">
                      <NavIcon name={AREA_ICONS[area]} />
                    </span>
                  )}
                  <span className="side-menu__fold-name">{areaName}</span>
                  {isCurrent && (
                    <span className="visually-hidden">{t('shell:menu.currentArea')}</span>
                  )}
                  {isFolded && area === 'alerts' && items.some((s) => s.id === 'alerts') ? (
                    <HealthBadge />
                  ) : null}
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
  target,
  area,
  appId,
  collapsed,
  beta,
  badge,
  hrefFor,
  onKeyDown,
}: {
  readonly screen: ScreenDef;
  /** The screen the item opens when it is not `screen` itself (menuTarget). */
  readonly target?: ScreenDef | undefined;
  /** The foldable area the item is in (Left moves to its heading); none for a single item. */
  readonly area: Area | undefined;
  /** The application the item opens (application screens), or the route's. */
  readonly appId: number | null;
  readonly collapsed: boolean;
  /** Shows the "Beta" badge after the label (C-332 (2)). */
  readonly beta: boolean;
  /** Shows the alert setup health badge (the item of an open area; a folded one has it on its heading). */
  readonly badge: boolean;
  readonly hrefFor: (screen: ScreenDef, appId?: number | null) => string;
  readonly onKeyDown: (event: ReactKeyboardEvent<HTMLElement>) => void;
}) {
  const { t } = useTranslation(['common', 'shell']);
  const short = menuLabelKey(screen.label);
  const label = short === undefined ? t(`shell:screen.${screen.label}`) : t(short);
  // In the icon rail the tag is read, not shown (like the label), and joins the item's tooltip.
  const betaBadge = beta ? (
    <span className="side-menu__beta" data-testid={`side-menu-${screen.id}-beta`}>
      {collapsed ? ` · ${t('shell:menu.beta')}` : t('shell:menu.beta')}
    </span>
  ) : null;
  const icon = (
    <span className="side-menu__icon" aria-hidden="true">
      {hasNavIcon(screen.id) && <NavIcon name={screen.id} />}
    </span>
  );
  const opens = target ?? screen;
  if (opens.scope === 'app' && appId === null) {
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
          {betaBadge}
        </span>
      </li>
    );
  }
  return (
    <li>
      <NavLink
        to={hrefFor(opens, appId)}
        end={needsExactMatch(opens)}
        className={({ isActive }) =>
          isActive ? 'side-menu__link side-menu__link--active' : 'side-menu__link'
        }
        title={collapsed ? (beta ? `${label} · ${t('shell:menu.beta')}` : label) : undefined}
        data-area={area}
        onKeyDown={onKeyDown}
        data-testid={`side-menu-${screen.id}`}
      >
        {icon}
        <span className="side-menu__label">{label}</span>
        {betaBadge}
        {badge ? <HealthBadge /> : null}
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
