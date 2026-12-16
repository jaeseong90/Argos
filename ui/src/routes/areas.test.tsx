// SPDX-License-Identifier: Apache-2.0
//
// The area navigation of ADR-0011 C-293, C-295 (5) (docs/15 §3.2, §3.3): T-UI-150 the menu areas
// and their items per role (an expectation table written from docs/16 §7.10 and docs/15 §3.3, not
// read from the registry), infrastructure opened with the network screens (C-307), one-screen
// areas without a heading; T-UI-151 the area and the entity selector of every route; T-UI-152 the top bar's entity
// selector per area (application, database, none) with environment, team and time global;
// T-UI-155 keyboard and screen-reader behaviour of the menu; T-UI-156 application screens on a
// route without an application open the most recently used one; T-UI-157 the 1366×768 menu
// budget (every item above administration without scrolling).
// Requirements (test/README.md §5): { type: 'req', description: 'C-293' }, { type: 'req', description: 'SEC-49' }
import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../test/apiStub';
import {
  PRELOAD_TIMEOUT_MS,
  preloadRoutes,
  renderApp,
  resetShellState,
  signedIn,
} from '../../test/renderApp';
import { dbEntity, DB_BILLING, DB_ORDERS } from '../features/databases/testing/fixtures';
import enShell from '../locales/en/shell.json';
import type { AppAccess, Role } from '../state/authStore';
import { can } from '../state/permissions';

import { AREAS, entitySelectorOf, HIDDEN_AREAS, type Area } from './areas';
import { SCREENS, screenById } from './screens';
import { fallbackApp, menuAreas } from './SideMenu';

let stub: ApiStub;

beforeAll(preloadRoutes, PRELOAD_TIMEOUT_MS);

beforeEach(() => {
  resetShellState();
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
});

const FIND = { timeout: 5000 };
const ALL: AppAccess = { scope: 'all', apps: [], groups: [] };

/** docs/16 §7.10 and docs/15 §3.3: what each role finds in each area, in menu order. */
const VIEWER: Readonly<Partial<Record<Area, readonly string[]>>> = {
  // The live console is the overview area's first item since ADR-0011 C-329 (1).
  overview: ['live', 'overview'],
  apm: [
    'dashboard',
    'xlog',
    'active',
    'instances',
    'map',
    'services',
    'explore',
    'sql',
    'external',
    'errors',
    'compare',
    'reports',
  ],
  // The database area (docs/26 §2.1, ADR-0011 C-326): overview, live sessions, queries, changes
  // and events, analysis, recommendations.
  databases: [
    'databases',
    'databases-live',
    'databases-queries',
    'databases-events',
    'databases-analysis',
    'databases-recommendations',
  ],
  // The network area (docs/26 §3, ADR-0011 C-327), then hosts and Kafka (docs/27 §4, C-336, C-335)
  // and AWS resources (C-347; the side menu lists it only while the user sees one, T-UI-756).
  infrastructure: [
    'network',
    'network-devices',
    'network-interfaces',
    'network-topology',
    'network-events',
    'network-facility',
    'network-performance',
    'hosts',
    'kafka',
    'aws-resources',
  ],
  logs: ['logs'],
  alerts: ['alerts', 'incidents', 'slos', 'alert-routing', 'alert-maintenance'],
  dashboards: ['dashboards', 'metrics'],
};
const OPERATOR: Readonly<Partial<Record<Area, readonly string[]>>> = {
  ...VIEWER,
  alerts: [
    'alerts',
    'incidents',
    'slos',
    'alert-rules',
    'alert-routing',
    'alert-maintenance',
    'alert-channels',
  ],
  admin: ['admin-apps', 'admin-instances'],
};
const ADMIN: Readonly<Partial<Record<Area, readonly string[]>>> = {
  ...OPERATOR,
  admin: [
    'admin-apps',
    'admin-pending',
    'admin-instances',
    'admin-integrations',
    'admin-network',
    'admin-tokens',
    'admin-config',
    'admin-users',
    'admin-teams',
    'admin-audit',
    'admin-privacy',
  ],
};

function menuOf(role: Role, appAccess: AppAccess = ALL): Partial<Record<Area, string[]>> {
  const out: Partial<Record<Area, string[]>> = {};
  for (const { area, items } of menuAreas((s) => can(s.permission, role, [], appAccess))) {
    out[area] = items.map((s) => s.id);
  }
  return out;
}

describe('T-UI-150 menu areas per role (ADR-0011 C-293)', () => {
  it.each([
    ['viewer', VIEWER],
    ['operator', OPERATOR],
    ['admin', ADMIN],
  ] as const)('T-UI-150 %s: the areas and items of the expectation table', (role, expected) => {
    expect(menuOf(role)).toEqual(expected);
    // The areas come in the order of C-293.
    expect(Object.keys(menuOf(role))).toEqual(AREAS.filter((area) => expected[area] !== undefined));
  });

  it('T-UI-150 infrastructure is open with the network, host and Kafka screens: the seven menu items of the network area (C-327) and the host and Kafka lists (C-336, C-335), the rest without a menu line', () => {
    expect(HIDDEN_AREAS.has('infrastructure')).toBe(false);
    expect(SCREENS.filter((s) => s.area === 'infrastructure').map((s) => s.id)).toEqual([
      'network',
      'network-devices',
      'network-interfaces',
      'network-device',
      'network-interface',
      // The earlier trap list is the trap view of the events screen (a redirect, docs/26 §3.1.5).
      'network-traps',
      'network-profiles',
      'network-topology',
      'network-topology-map',
      'network-events',
      'network-facility',
      'network-facility-room',
      'network-facility-rack',
      'network-performance',
      'hosts',
      'host',
      'kafka',
      'kafka-cluster',
      'kafka-group',
      'aws-resources',
      'aws-resource',
    ]);
    // Network administration is an administrator's item of the administration area.
    expect(menuOf('operator').admin).not.toContain('admin-network');
    expect(screenById('admin-network').area).toBe('admin');
  });

  it('T-UI-150 a listed viewer does not see the routing screen (all-scope only, C-276)', () => {
    const listed: AppAccess = { scope: 'listed', apps: [1], groups: [] };
    expect(menuOf('viewer', listed).alerts).toEqual([
      'alerts',
      'incidents',
      'slos',
      'alert-maintenance',
    ]);
  });

  it('T-UI-150 renders one-screen areas without a heading and the others as labelled, foldable sections', async () => {
    signedIn(stub, { roles: ['admin'] });
    renderApp('/apps/1/dashboard');
    const menu = await screen.findByTestId('side-menu', {}, FIND);
    const groups = [...menu.querySelectorAll<HTMLElement>('.side-menu__group')];
    expect(groups.map((g) => g.dataset.area)).toEqual([
      'overview',
      'apm',
      'databases',
      'infrastructure',
      'logs',
      'alerts',
      'dashboards',
      'admin',
    ]);
    // Databases and network have several screens since C-326 and C-327 (docs/26 §1), and the
    // overview area since the live console joined it (C-329 (1)): only logs is left with one.
    for (const area of ['logs']) {
      const group = groups.find((g) => g.dataset.area === area);
      expect(group?.querySelector('.side-menu__heading')).toBeNull();
      expect(group?.querySelectorAll('a.side-menu__link')).toHaveLength(1);
    }
    for (const area of [
      'overview',
      'apm',
      'databases',
      'infrastructure',
      'alerts',
      'dashboards',
      'admin',
    ]) {
      const section = groups.find((g) => g.dataset.area === area);
      expect(section?.tagName).toBe('SECTION');
      const heading = within(section as HTMLElement).getByRole('heading', { level: 2 });
      expect(section).toHaveAttribute('aria-labelledby', heading.id);
    }
    expect(within(menu).getByRole('heading', { name: /APM/ })).toBeInTheDocument();
    // Only the last area keeps the space above the pinned collapse button.
    expect(menu.querySelectorAll('.side-menu__group--last')).toHaveLength(1);
    expect(groups.at(-1)).toHaveClass('side-menu__group--last');
    // The new entries: the database list, the metrics explorer, database monitoring.
    expect(within(menu).getByTestId('side-menu-databases')).toHaveAttribute('href', '/databases');
    expect(within(menu).getByTestId('side-menu-metrics')).toHaveAttribute('href', '/metrics');
    expect(within(menu).getByTestId('side-menu-admin-integrations')).toHaveAttribute(
      'href',
      '/admin/integrations',
    );
    expect(within(menu).getByTestId('side-menu-admin-integrations')).toHaveTextContent(
      enShell.menuLabel.adminIntegrations,
    );
  });
});

describe('T-UI-151 area and entity selector of every route', () => {
  const AREA_OF: Readonly<Record<string, Area | null>> = {
    overview: 'overview',
    dashboard: 'apm',
    transaction: 'apm',
    trace: 'apm',
    'global-map': 'apm',
    reports: 'apm',
    report: 'apm',
    'error-detail': 'apm',
    databases: 'databases',
    database: 'databases',
    network: 'infrastructure',
    'network-device': 'infrastructure',
    'network-interface': 'infrastructure',
    'network-traps': 'infrastructure',
    'network-profiles': 'infrastructure',
    'network-topology': 'infrastructure',
    'network-topology-map': 'infrastructure',
    'network-facility': 'infrastructure',
    'network-facility-room': 'infrastructure',
    'network-facility-rack': 'infrastructure',
    hosts: 'infrastructure',
    host: 'infrastructure',
    kafka: 'infrastructure',
    'kafka-cluster': 'infrastructure',
    'kafka-group': 'infrastructure',
    'aws-resources': 'infrastructure',
    'aws-resource': 'infrastructure',
    logs: 'logs',
    alerts: 'alerts',
    incident: 'alerts',
    slo: 'alerts',
    'alert-rule': 'alerts',
    dashboards: 'dashboards',
    'custom-dashboard': 'dashboards',
    'dashboards-tv': 'dashboards',
    metrics: 'dashboards',
    'admin-apps': 'admin',
    'admin-integrations': 'admin',
    'admin-network': 'admin',
    account: null,
    search: null,
    about: null,
    licenses: null,
  };

  it.each(Object.entries(AREA_OF))('T-UI-151 %s belongs to %s', (id, area) => {
    expect(screenById(id).area).toBe(area);
  });

  it('T-UI-151 every screen has an area or is one of the four without (account, search, About, licences)', () => {
    expect(
      SCREENS.filter((s) => s.area === null)
        .map((s) => s.id)
        .sort(),
    ).toEqual(['about', 'account', 'licenses', 'search']);
    // Application routes are APM screens, except the logs screen of the Logs area.
    expect(SCREENS.filter((s) => s.scope === 'app' && s.area !== 'apm').map((s) => s.id)).toEqual([
      'logs',
    ]);
    // Menu screens and detail screens alike carry their area.
    expect(SCREENS.filter((s) => s.menu && s.area === null)).toEqual([]);
  });

  it('T-UI-151 the entity selector: the application on APM screens and application routes, the database in Databases, none elsewhere', () => {
    const selector = (id: string) => entitySelectorOf(screenById(id), null);
    expect(selector('dashboard')).toBe('app');
    expect(selector('trace')).toBe('app');
    expect(selector('reports')).toBe('app');
    expect(selector('logs')).toBe('app');
    expect(selector('databases')).toBe('database');
    expect(selector('database')).toBe('database');
    for (const id of [
      'overview',
      'alerts',
      'dashboards',
      'metrics',
      'admin-apps',
      'account',
      'network',
      'network-device',
    ]) {
      expect(selector(id), id).toBeNull();
    }
    // The not-found page: the application selector under /apps/:appId only.
    expect(entitySelectorOf(null, 3)).toBe('app');
    expect(entitySelectorOf(null, null)).toBeNull();
  });
});

describe('T-UI-152 the top bar entity selector per area', () => {
  function answerDatabases(items: Record<string, unknown>[], nextCursor: string | null = null) {
    stub.on('GET /api/v1/entities', (request) => {
      const q = request.query.get('q');
      const shown = q === null ? items : items.filter((i) => String(i.name).includes(q));
      return envelope(shown, { next_cursor: q === null ? nextCursor : null });
    });
  }

  it('T-UI-152 the overview, alerts and administration have none; environment and time stay', async () => {
    signedIn(stub, { roles: ['admin'] });
    const app = renderApp('/overview');
    await screen.findByTestId('app-shell', {}, FIND);
    for (const path of ['/overview', '/alerts', '/admin/apps', '/dashboards']) {
      act(() => {
        void app.router.navigate(path);
      });
      await waitFor(() => {
        expect(screen.getByTestId('topbar-context')).toHaveAttribute(
          'data-entity-selector',
          'none',
        );
      }, FIND);
      expect(screen.queryByTestId('app-select')).toBeNull();
      expect(screen.queryByTestId('db-select')).toBeNull();
      expect(screen.getByTestId('env-select')).toBeInTheDocument();
      expect(screen.getByTestId('time-range-picker')).toBeInTheDocument();
      expect(screen.getByTestId('topbar-context')).toHaveAccessibleName(enShell.topbar.contextEnv);
    }
    expect(stub.calls('GET /api/v1/entities')).toHaveLength(0);
  });

  it('T-UI-152 APM screens and the logs screen keep the application selector', async () => {
    signedIn(stub);
    const app = renderApp('/apps/1/dashboard');
    await screen.findByTestId('app-shell', {}, FIND);
    expect(screen.getByTestId('topbar-context')).toHaveAttribute('data-entity-selector', 'app');
    expect(screen.getByTestId('app-select')).toBeInTheDocument();
    act(() => {
      void app.router.navigate('/apps/1/logs');
    });
    await waitFor(() => {
      expect(screen.getByTestId('app-select')).toHaveTextContent('order-api');
    }, FIND);
    expect(screen.queryByTestId('db-select')).toBeNull();
  });

  it('T-UI-152 Databases: the database selector with "All databases"; a choice opens its screen and keeps the global keys', async () => {
    signedIn(stub);
    answerDatabases([
      dbEntity(DB_ORDERS, 'postgresql://pg-orders:5432', { name: 'orders-db' }),
      dbEntity(DB_BILLING, 'mysql://billing:3306', { name: 'billing-db' }),
    ]);
    const app = renderApp('/databases?from=now-6h');
    await screen.findByTestId('app-shell', {}, FIND);
    const picker = await screen.findByTestId('db-select', {}, FIND);
    expect(screen.getByTestId('topbar-context')).toHaveAttribute(
      'data-entity-selector',
      'database',
    );
    expect(screen.getByTestId('topbar-context')).toHaveAccessibleName(
      enShell.topbar.contextDatabase,
    );
    expect(screen.queryByTestId('app-select')).toBeNull();
    expect(picker).toHaveTextContent(enShell.topbar.database.all);
    await waitFor(() => {
      expect(screen.getByTestId('db-picker')).toHaveAttribute('data-state', 'ready');
    }, FIND);
    stub.on(`GET /api/v1/entities/${DB_BILLING}`, () =>
      envelope(dbEntity(DB_BILLING, 'mysql://billing:3306', { name: 'billing-db' })),
    );
    fireEvent.mouseDown(within(picker).getByRole('combobox'));
    fireEvent.click(await screen.findByTestId(`db-select-option-${DB_BILLING}`, {}, FIND));
    await waitFor(() => {
      expect(app.url()).toBe(`/databases/${DB_BILLING}?from=now-6h`);
    }, FIND);
    await waitFor(() => {
      expect(screen.getByTestId('db-select')).toHaveTextContent('billing-db');
    }, FIND);
    expect(screen.getByTestId('db-select')).toHaveClass('db-select--chosen');
    // "All databases" returns to the list.
    fireEvent.mouseDown(within(screen.getByTestId('db-select')).getByRole('combobox'));
    fireEvent.click(await screen.findByTestId('db-select-option-all', {}, FIND));
    await waitFor(() => {
      expect(app.url()).toBe('/databases?from=now-6h');
    }, FIND);
  });

  it('T-UI-152 with more databases than one page, the selector searches on the server and says so', async () => {
    signedIn(stub);
    answerDatabases(
      [dbEntity(DB_ORDERS, 'postgresql://pg-orders:5432', { name: 'orders-db' })],
      'next-page',
    );
    renderApp('/databases');
    const picker = await screen.findByTestId('db-picker', {}, FIND);
    await waitFor(() => {
      expect(picker).toHaveAttribute('data-search', 'server');
    }, FIND);
    fireEvent.mouseDown(within(screen.getByTestId('db-select')).getByRole('combobox'));
    expect(await screen.findByTestId('db-select-more', {}, FIND)).toHaveTextContent(
      'Showing the first 200',
    );
    fireEvent.change(within(screen.getByTestId('db-select')).getByRole('combobox'), {
      target: { value: 'orders' },
    });
    await waitFor(() => {
      expect(
        stub.calls('GET /api/v1/entities').some((call) => call.query.get('q') === 'orders'),
      ).toBe(true);
    }, FIND);
  });

  it('T-UI-152 the selector waits for the team list and sends the team filter', async () => {
    signedIn(stub);
    localStorage.setItem('argos.ui.teamFilter', 'mine');
    stub.on('GET /api/v1/teams', () =>
      envelope([
        {
          id: 't-1',
          name: 'Payments',
          description: null,
          member_count: 1,
          mine: true,
          app_ids: [3],
        },
      ]),
    );
    answerDatabases([]);
    renderApp('/databases');
    await screen.findByTestId('db-picker', {}, FIND);
    await waitFor(() => {
      expect(stub.calls('GET /api/v1/entities').length).toBeGreaterThan(0);
    }, FIND);
    expect(stub.calls('GET /api/v1/entities').every((c) => c.query.get('team') === 'mine')).toBe(
      true,
    );
  });
});

describe('T-UI-155 keyboard and screen readers in the area menu', () => {
  it('T-UI-155 Up/Down/Home/End move between items and headings; Right opens and Left folds an area; Left on an item goes to its heading', async () => {
    const user = userEvent.setup();
    signedIn(stub, { roles: ['admin'] });
    renderApp('/apps/1/dashboard');
    await screen.findByTestId('side-menu', {}, FIND);
    // The overview area has a heading since the live console joined it (C-329 (1)); it is folded
    // on an APM screen, so the first stop is its heading (it was the overview item).
    const overview = screen.getByTestId('side-menu-fold-overview');
    overview.focus();
    await user.keyboard('{ArrowDown}');
    expect(screen.getByTestId('side-menu-fold-apm')).toHaveFocus();
    await user.keyboard('{ArrowDown}');
    expect(screen.getByTestId('side-menu-dashboard')).toHaveFocus();
    await user.keyboard('{ArrowUp}{ArrowUp}');
    expect(overview).toHaveFocus();
    await user.keyboard('{End}');
    expect(screen.getByTestId('side-menu-toggle')).toHaveFocus();
    await user.keyboard('{Home}');
    expect(overview).toHaveFocus();
    // Alerts start folded: Right opens, Left folds again, and folded items are skipped.
    const alerts = screen.getByTestId('side-menu-fold-alerts');
    alerts.focus();
    expect(alerts).toHaveAttribute('aria-expanded', 'false');
    await user.keyboard('{ArrowDown}');
    expect(screen.getByTestId('side-menu-fold-dashboards')).toHaveFocus();
    alerts.focus();
    await user.keyboard('{ArrowRight}');
    expect(alerts).toHaveAttribute('aria-expanded', 'true');
    await user.keyboard('{ArrowDown}');
    expect(screen.getByTestId('side-menu-alerts')).toHaveFocus();
    await user.keyboard('{ArrowLeft}');
    expect(alerts).toHaveFocus();
    await user.keyboard('{ArrowLeft}');
    expect(alerts).toHaveAttribute('aria-expanded', 'false');
    // Left on a one-screen area's item stays (it has no heading).
    screen.getByTestId('side-menu-logs').focus();
    await user.keyboard('{ArrowLeft}');
    expect(screen.getByTestId('side-menu-logs')).toHaveFocus();
  });

  it('T-UI-155 the current item has aria-current and its area heading says it is the current area', async () => {
    signedIn(stub);
    renderApp('/apps/1/xlog');
    const menu = await screen.findByTestId('side-menu', {}, FIND);
    await waitFor(() => {
      expect(within(menu).getByTestId('side-menu-xlog')).toHaveAttribute('aria-current', 'page');
    }, FIND);
    expect(screen.getByTestId('side-menu-fold-apm')).toHaveTextContent(enShell.menu.currentArea);
    expect(screen.getByTestId('side-menu-fold-dashboards')).not.toHaveTextContent(
      enShell.menu.currentArea,
    );
  });

  it('T-UI-155 the collapsed menu has no fold buttons, so the focus never lands on a hidden control', async () => {
    const user = userEvent.setup();
    signedIn(stub, { roles: ['admin'] });
    renderApp('/overview');
    await screen.findByTestId('side-menu', {}, FIND);
    await user.click(screen.getByTestId('side-menu-toggle'));
    expect(screen.getByTestId('side-menu')).toHaveAttribute('data-collapsed', 'true');
    expect(screen.queryAllByTestId(/^side-menu-fold-/)).toHaveLength(0);
    // Every item of the folded areas is in the icon rail.
    expect(screen.getByTestId('side-menu-admin-users')).toBeVisible();
    expect(
      within(screen.getByTestId('side-menu')).getByRole('heading', { name: 'APM' }),
    ).toBeInTheDocument();
  });
});

describe('T-UI-156 application screens on a route without an application', () => {
  it('T-UI-156 open the most recently used application the user can still see, named above them', async () => {
    signedIn(stub);
    // 99 is gone (not in the user's applications); 3 is the most recent visible one.
    localStorage.setItem('argos.ui.recentApps', JSON.stringify([99, 3, 1]));
    renderApp('/alerts?from=now-1h');
    await screen.findByTestId('side-menu', {}, FIND);
    // APM is not the current area of the alert history: its heading opens it (C-325).
    fireEvent.click(screen.getByTestId('side-menu-fold-apm'));
    const xlog = await screen.findByTestId('side-menu-xlog', {}, FIND);
    expect(xlog).toHaveAttribute('href', '/apps/3/xlog?from=now-1h');
    expect(screen.getByTestId('side-menu-logs')).toHaveAttribute(
      'href',
      '/apps/3/logs?from=now-1h',
    );
    const hint = screen.getByTestId('side-menu-hint-apm');
    expect(hint).toHaveTextContent(`${enShell.menu.lastApp} billing prod`);
    expect(screen.queryByTestId('side-menu-xlog-unavailable')).toBeNull();
  });

  it('T-UI-156 without a usable recent application they stay unavailable with the hint', async () => {
    signedIn(stub);
    localStorage.setItem('argos.ui.recentApps', JSON.stringify([99]));
    renderApp('/overview');
    await screen.findByTestId('side-menu', {}, FIND);
    fireEvent.click(screen.getByTestId('side-menu-fold-apm'));
    expect(await screen.findByTestId('side-menu-xlog-unavailable', {}, FIND)).toHaveAttribute(
      'aria-disabled',
      'true',
    );
    expect(screen.getByTestId('side-menu-hint-apm')).toHaveTextContent(enShell.menu.appRequired);
  });

  it('T-UI-156 fallbackApp keeps the order of the recent list and skips applications not listed', () => {
    const apps = [
      { app_id: 1, name: 'a', env: 'prod' },
      { app_id: 3, name: 'b', env: 'prod' },
    ] as unknown as Parameters<typeof fallbackApp>[1];
    expect(fallbackApp([5, 3, 1], apps)?.app_id).toBe(3);
    expect(fallbackApp([5], apps)).toBeNull();
    expect(fallbackApp([], apps)).toBeNull();
  });
});

describe('T-UI-157 1366×768 layout of the area menu', () => {
  // shell.css and tokens.css: 48px top bar, 8px menu padding, 36px pinned collapse button; 28px
  // items with 1px between them, 28px headings (a folded heading is a 28px row too), 4px between
  // areas, hint lines of 18px + 4px.
  const VIEWPORT = 768;
  const AVAILABLE = VIEWPORT - 48 - 8 - 36;
  const ROW = 28;
  const GAP = 1;
  const HEADING = 28;
  const AREA_GAP = 4;
  const HINT_LINE = 18;

  /** The menu's height with only `current` open (C-325) and the APM hint when it is open. */
  function menuHeight(role: Role, current: Area, hintLines: number): number {
    const areas = menuAreas((s) => can(s.permission, role, [], ALL));
    let height = 0;
    areas.forEach(({ area, items }, index) => {
      if (index > 0) height += AREA_GAP;
      const single = items.length === 1;
      if (!single) height += HEADING;
      if (single || area === current) {
        height += items.length * ROW + (items.length - 1) * GAP;
      }
      if (area === 'apm' && area === current && hintLines > 0) height += hintLines * HINT_LINE + 4;
    });
    return height;
  }

  it.each(['viewer', 'operator', 'admin'] as const)(
    'T-UI-157 T-UI-522 %s: with the current area open and the others folded, every area fits without scrolling (APM with the two-line hint, C-325)',
    (role) => {
      const areas = menuAreas((s) => can(s.permission, role, [], ALL));
      // The longest area of the menu is APM (twelve items).
      const longest = [...areas].sort((a, b) => b.items.length - a.items.length)[0];
      expect(longest?.area).toBe('apm');
      expect(longest?.items).toHaveLength(12);
      for (const { area } of areas) {
        expect(menuHeight(role, area, 2), `${area} open`).toBeLessThanOrEqual(AVAILABLE);
        expect(menuHeight(role, area, 1), `${area} open`).toBeLessThanOrEqual(AVAILABLE);
      }
    },
  );

  it('T-UI-157 the top bar holds one entity selector at a time (no wider than before C-293)', async () => {
    signedIn(stub);
    stub.on('GET /api/v1/entities', () => envelope([]));
    const app = renderApp('/databases');
    await screen.findByTestId('db-select', {}, FIND);
    const context = screen.getByTestId('topbar-context');
    expect(
      context.querySelectorAll('[data-testid="app-select"], [data-testid="db-select"]'),
    ).toHaveLength(1);
    act(() => {
      void app.router.navigate('/apps/1/dashboard');
    });
    await screen.findByTestId('app-select', {}, FIND);
    expect(
      screen
        .getByTestId('topbar-context')
        .querySelectorAll('[data-testid="app-select"], [data-testid="db-select"]'),
    ).toHaveLength(1);
  });
});
