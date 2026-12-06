// SPDX-License-Identifier: Apache-2.0
//
// Side menu (docs/15 §3.3, ADR-0010 C-263): groups everything, monitoring, analysis, logs (C-280
// (10)), alerts and administration. Every group but the first folds (readability audit O-03): the
// group of the current screen is always open, alerts and administration start folded, and the
// groups the user opened or folded stay so in this browser ('argos.ui.sidebar.groups'); at 1366×768 every
// item above administration fits without scrolling. A few long names have a shorter menu label
// (shell:menuLabel.*, "Channels" under "Alerts"); the page title keeps the full name. About
// and the open-source licences are in the account menu (UI review round 3), so the menu fits a
// 1080 px window. Application screens keep their place on global routes and are shown unavailable
// until an application is chosen. The current item is scrolled into view on every route change
// (a short window keeps the item under the pinned "Collapse menu" otherwise); it is marked by its
// background and accent edge, not by bold text (bold cut "Instance managem…").
// Items the user's role cannot open are hidden (useCan; the server enforces regardless). Links
// carry the global state (docs/15 §5). The collapsed state is a browser preference
// ('argos.ui.sidebar'): the menu then shows each screen's icon only, its name in the tooltip.
// One item is highlighted at a time: a menu screen whose path prefixes another's ("alerts" of
// "alerts/rules") matches its own path only (NavLink `end`). On global routes the hint "Choose an
// application" is shown once, above the first group of application screens, and the dimmed items
// repeat it in their tooltip (ADR-0010 C-271).
import { useQuery } from '@tanstack/react-query';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { NavLink, useLocation } from 'react-router';

import { countAlertHealthFindings } from '../api/alertHealth';
import { queryKeys } from '../api/queryKeys';
import { hasNavIcon, NavIcon } from '../components/NavIcon';
import { useAuthStore } from '../state/authStore';
import { can } from '../state/permissions';
import { readSidebarGroups, writeSidebarGroups } from '../state/preferences';
import { useUiStore } from '../state/uiStore';

import { useAppId, useCarriedNavigation, useCurrentScreen } from './navigation';
import { SCREENS, type MenuGroup, type ScreenDef } from './screens';

const GROUPS: readonly Exclude<MenuGroup, null>[] = [
  'global',
  'monitor',
  'analysis',
  'logs',
  'alerts',
  'admin',
];
type Group = Exclude<MenuGroup, null>;

/**
 * Groups folded until the user opens them (the current screen's group is always open): alerts
 * (the top bar's bell leads to the alert history) and administration, so that at 1366×768 the menu
 * shows every other item without scrolling (O-03).
 */
const DEFAULT_FOLDED: ReadonlySet<Group> = new Set<Group>(['alerts', 'admin']);

/** Shorter menu labels for names that do not fit the 200px menu (O-03); others use the screen's. */
const MENU_LABELS = {
  adminPending: 'shell:menuLabel.adminPending',
  adminInstances: 'shell:menuLabel.adminInstances',
  alertRouting: 'shell:menuLabel.alertRouting',
  alertChannels: 'shell:menuLabel.alertChannels',
  alertMaintenance: 'shell:menuLabel.alertMaintenance',
} as const;
type MenuLabelKey = (typeof MENU_LABELS)[keyof typeof MENU_LABELS];

/** The short menu label key of a screen label, if it has one. */
function menuLabelKey(label: string): MenuLabelKey | undefined {
  return (MENU_LABELS as Readonly<Partial<Record<string, MenuLabelKey>>>)[label];
}

/**
 * Whether a group is folded: the current screen's group never (unless the user just folded it on
 * this screen), the others by the user's stored choice, else by default (administration).
 */
export function groupFolded(
  group: Group,
  currentGroup: MenuGroup | undefined,
  stored: Readonly<Record<string, boolean>>,
  transient: { readonly group: Group; readonly folded: boolean } | null,
): boolean {
  if (group === 'global') {
    return false;
  }
  if (group === currentGroup) {
    return transient !== null && transient.group === group ? transient.folded : false;
  }
  return stored[group] ?? DEFAULT_FOLDED.has(group);
}

const GROUP_KEYS = {
  global: 'shell:menu.group.global',
  monitor: 'shell:menu.group.monitor',
  analysis: 'shell:menu.group.analysis',
  logs: 'shell:menu.group.logs',
  alerts: 'shell:menu.group.alerts',
  admin: 'shell:menu.group.admin',
} as const;

/**
 * Screens of a menu group the user may open. Application screens are listed on global routes too
 * (shown unavailable until an application is chosen), so the menu keeps the same items in the same
 * places on every screen (docs/15 §3.3, ADR-0010 C-263).
 */
export function menuItems(
  group: Exclude<MenuGroup, null>,
  allowed: (screen: ScreenDef) => boolean,
): ScreenDef[] {
  return SCREENS.filter((screen) => screen.menu === group && allowed(screen));
}

/**
 * True for a menu screen whose path is a prefix of another menu screen's path: it is matched
 * exactly (NavLink `end`), so "Alert history" (/alerts) is not highlighted on /alerts/rules.
 */
export function needsExactMatch(screen: ScreenDef): boolean {
  return SCREENS.some(
    (other) =>
      other !== screen &&
      other.menu !== null &&
      other.scope === screen.scope &&
      other.path.startsWith(`${screen.path}/`),
  );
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

  // Folded groups (O-03): the user's choices are kept per browser; folding the current screen's
  // group lasts until the route moves to another group.
  const currentGroup = current?.menu ?? undefined;
  const [stored, setStored] = useState<Readonly<Record<string, boolean>>>(readSidebarGroups);
  const [transient, setTransient] = useState<{
    readonly group: Group;
    readonly folded: boolean;
    readonly on: MenuGroup | undefined;
  } | null>(null);
  const transientNow = transient !== null && transient.on === currentGroup ? transient : null;
  const folded = (group: Group): boolean =>
    !collapsed && groupFolded(group, currentGroup, stored, transientNow);
  const toggle = (group: Group): void => {
    const next = !folded(group);
    if (group === currentGroup) {
      setTransient({ group, folded: next, on: currentGroup });
      return;
    }
    const choices = { ...stored, [group]: next };
    setStored(choices);
    writeSidebarGroups(choices);
  };
  const foldKey = GROUPS.map((group) => (folded(group) ? '1' : '0')).join('');

  // The current item in view after every route change (the menu scrolls on its own).
  useEffect(() => {
    const active = navRef.current?.querySelector<HTMLElement>('.side-menu__link--active');
    if (active !== null && active !== undefined && typeof active.scrollIntoView === 'function') {
      active.scrollIntoView({ block: 'nearest' });
    }
  }, [pathname, foldKey]);
  // The "choose an application" hint: once, above the first group with application screens.
  const hintGroup =
    appId === null
      ? GROUPS.find((group) => menuItems(group, allowed).some((screen) => screen.scope === 'app'))
      : undefined;

  return (
    <nav
      ref={navRef}
      className="argos-shell__menu side-menu"
      aria-label={t('shell:menu.label')}
      data-testid="side-menu"
      data-collapsed={collapsed}
    >
      {GROUPS.map((group) => {
        const items = menuItems(group, allowed);
        if (items.length === 0) {
          return null;
        }
        const needsApp = group === hintGroup;
        // Every group but the first folds (the icon rail always shows every item).
        const foldable = group !== 'global';
        const isFolded = folded(group);
        return (
          <section key={group} className="side-menu__group" aria-labelledby={`side-menu-${group}`}>
            {foldable ? (
              <h2 id={`side-menu-${group}`} className="side-menu__heading">
                <button
                  type="button"
                  className="side-menu__fold"
                  aria-expanded={!isFolded}
                  aria-controls={`side-menu-list-${group}`}
                  onClick={() => {
                    toggle(group);
                  }}
                  data-testid={`side-menu-fold-${group}`}
                >
                  <span>{t(GROUP_KEYS[group])}</span>
                  <span
                    className="side-menu__fold-mark"
                    data-folded={isFolded}
                    aria-hidden="true"
                  />
                </button>
              </h2>
            ) : (
              <h2 id={`side-menu-${group}`} className="side-menu__heading">
                {t(GROUP_KEYS[group])}
              </h2>
            )}
            {needsApp && !isFolded && (
              <p className="side-menu__hint" data-testid={`side-menu-hint-${group}`}>
                {t('shell:menu.appRequired')}
              </p>
            )}
            <ul id={`side-menu-list-${group}`} className="side-menu__list" hidden={isFolded}>
              {items.map((screen) => {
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
                    <li key={screen.id}>
                      <span
                        className="side-menu__link side-menu__link--unavailable"
                        aria-disabled="true"
                        title={
                          collapsed
                            ? `${label} · ${t('shell:menu.appRequired')}`
                            : t('shell:menu.appRequired')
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
                  <li key={screen.id}>
                    <NavLink
                      to={hrefFor(screen, appId)}
                      end={needsExactMatch(screen)}
                      className={({ isActive }) =>
                        isActive ? 'side-menu__link side-menu__link--active' : 'side-menu__link'
                      }
                      title={collapsed ? label : undefined}
                      data-testid={`side-menu-${screen.id}`}
                    >
                      {icon}
                      <span className="side-menu__label">{label}</span>
                      {screen.id === 'alerts' ? <HealthBadge /> : null}
                    </NavLink>
                  </li>
                );
              })}
            </ul>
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
