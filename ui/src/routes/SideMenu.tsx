// SPDX-License-Identifier: Apache-2.0
//
// Side menu (docs/15 §3.3, ADR-0010 C-263): groups everything, monitoring, analysis, alerts,
// administration (foldable) and about. Application screens keep their place on global routes and
// are shown unavailable until an application is chosen.
// Items the user's role cannot open are hidden (useCan; the server enforces regardless). Links
// carry the global state (docs/15 §5). The collapsed state is a browser preference
// ('argos.ui.sidebar'): the menu then shows each screen's icon only, its name in the tooltip.
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { NavLink } from 'react-router';

import { hasNavIcon, NavIcon } from '../components/NavIcon';
import { useAuthStore } from '../state/authStore';
import { can } from '../state/permissions';
import { useUiStore } from '../state/uiStore';

import { useAppId, useCarriedNavigation } from './navigation';
import { SCREENS, type MenuGroup, type ScreenDef } from './screens';

const GROUPS: readonly Exclude<MenuGroup, null>[] = [
  'global',
  'monitor',
  'analysis',
  'alerts',
  'admin',
  'about',
];
const GROUP_KEYS = {
  global: 'shell:menu.group.global',
  monitor: 'shell:menu.group.monitor',
  analysis: 'shell:menu.group.analysis',
  alerts: 'shell:menu.group.alerts',
  admin: 'shell:menu.group.admin',
  about: 'shell:menu.group.about',
} as const;

/** Browser preference 'argos.ui.menu.adminFolded': the administration group folded (open by default). */
function readAdminFolded(): boolean {
  try {
    return window.localStorage.getItem('argos.ui.menu.adminFolded') === '1';
  } catch {
    return false;
  }
}

function writeAdminFolded(folded: boolean): void {
  try {
    window.localStorage.setItem('argos.ui.menu.adminFolded', folded ? '1' : '0');
  } catch {
    // A preference only: ignore storage failures (private mode, quota).
  }
}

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

export function SideMenu() {
  const { t } = useTranslation(['common', 'shell']);
  const appId = useAppId();
  const role = useAuthStore((s) => s.role);
  const granted = useAuthStore((s) => s.permissions);
  const collapsed = useUiStore((s) => s.sidebarCollapsed);
  const setCollapsed = useUiStore((s) => s.setSidebarCollapsed);
  const { hrefFor } = useCarriedNavigation();
  const allowed = (screen: ScreenDef): boolean => can(screen.permission, role, granted);

  const [adminFolded, setAdminFolded] = useState(readAdminFolded);

  return (
    <nav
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
        const needsApp = appId === null && items.some((screen) => screen.scope === 'app');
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
                    setAdminFolded(!adminFolded);
                    writeAdminFolded(!adminFolded);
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
                        title={collapsed ? `${label} · ${t('shell:menu.appRequired')}` : undefined}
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
