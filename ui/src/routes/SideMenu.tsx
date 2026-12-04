// SPDX-License-Identifier: Apache-2.0
//
// Side menu (docs/15 §3.3, ADR-0010 C-263): groups everything, monitoring, analysis, logs (C-280
// (10)), alerts and administration (foldable: folded unless the current screen is an administration screen). About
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
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { NavLink, useLocation } from 'react-router';

import { hasNavIcon, NavIcon } from '../components/NavIcon';
import { useAuthStore } from '../state/authStore';
import { can } from '../state/permissions';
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

  // Administration is open on an administration screen and folded elsewhere; a click overrides
  // that until the route moves into or out of administration.
  const onAdmin = current?.menu === 'admin';
  const [foldChoice, setFoldChoice] = useState<{
    readonly onAdmin: boolean;
    readonly folded: boolean;
  } | null>(null);
  const adminFolded =
    foldChoice !== null && foldChoice.onAdmin === onAdmin ? foldChoice.folded : !onAdmin;

  // The current item in view after every route change (the menu scrolls on its own).
  useEffect(() => {
    const active = navRef.current?.querySelector<HTMLElement>('.side-menu__link--active');
    if (active !== null && active !== undefined && typeof active.scrollIntoView === 'function') {
      active.scrollIntoView({ block: 'nearest' });
    }
  }, [pathname, adminFolded]);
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
        // The administration group folds (the icon rail always shows its items).
        const foldable = group === 'admin';
        const folded = foldable && adminFolded && !collapsed;
        return (
          <section key={group} className="side-menu__group" aria-labelledby={`side-menu-${group}`}>
            {foldable ? (
              <h2 id={`side-menu-${group}`} className="side-menu__heading">
                <button
                  type="button"
                  className="side-menu__fold"
                  aria-expanded={!folded}
                  aria-controls={`side-menu-list-${group}`}
                  onClick={() => {
                    setFoldChoice({ onAdmin, folded: !adminFolded });
                  }}
                  data-testid="side-menu-fold-admin"
                >
                  <span>{t(GROUP_KEYS[group])}</span>
                  <span className="side-menu__fold-mark" data-folded={folded} aria-hidden="true" />
                </button>
              </h2>
            ) : (
              <h2 id={`side-menu-${group}`} className="side-menu__heading">
                {t(GROUP_KEYS[group])}
              </h2>
            )}
            {needsApp && (
              <p className="side-menu__hint" data-testid={`side-menu-hint-${group}`}>
                {t('shell:menu.appRequired')}
              </p>
            )}
            <ul id={`side-menu-list-${group}`} className="side-menu__list" hidden={folded}>
              {items.map((screen) => {
                const label = t(`shell:screen.${screen.label}`);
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
