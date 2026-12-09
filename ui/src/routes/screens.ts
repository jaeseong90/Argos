// SPDX-License-Identifier: Apache-2.0
//
// Screen registry (docs/15 §3.1, §3.3): every shell route with its path, URL schema, label, area
// (ADR-0011 C-293: the menu area and the top bar's entity selector), whether the side menu lists
// it, required permission and the work order that builds it. The route tree (routeTree.tsx), the
// side menu (SideMenu.tsx), the top bar and the g-shortcuts read this one table, so a screen work
// order adds `load` to its entry (its features/<screen> component) and nothing else in the shell.
// Within an area the menu keeps the order of this table.
import type { ComponentType } from 'react';

import {
  AdminNetworkQ,
  NetworkDeviceQ,
  NetworkInterfaceQ,
  NetworkListQ,
  NetworkTrapsQ,
} from '../state/networkUrlState';
import type { Permission } from '../state/permissions';
import {
  ActiveQ,
  AdminAppsQ,
  AdminAuditQ,
  AdminConfigQ,
  AdminInstancesQ,
  AdminPrivacyQ,
  AdminTeamsQ,
  AdminTokensQ,
  AdminUsersQ,
  AlertRuleQ,
  AlertRulesQ,
  AlertsQ,
  CommonQ,
  CompareQ,
  DashboardQ,
  DatabaseQ,
  DatabaseQueryQ,
  DatabaseSampleQ,
  DatabasesQ,
  ErrorsQ,
  InstanceQ,
  LogsQ,
  MaintenanceQ,
  MetricsQ,
  OverviewQ,
  ReportsQ,
  SearchQ,
  SlosQ,
  ServiceDetailQ,
  SqlQ,
  StatsListQ,
  TraceQ,
  TxDetailQ,
  XLogQ,
  type UrlSchema,
} from '../state/urlState';
import {
  CustomDashboardQ,
  FacilityQ,
  FacilityRackQ,
  FacilityRoomQ,
  TopologyQ,
  TvQ,
} from '../state/viewsUrlState';

import type { Area } from './areas';

/** Keys of shell:screen.* (the screen's title). */
export type ScreenLabel =
  | 'overview'
  | 'dashboard'
  | 'xlog'
  | 'transaction'
  | 'trace'
  | 'active'
  | 'services'
  | 'serviceDetail'
  | 'sql'
  | 'sqlDetail'
  | 'external'
  | 'externalDetail'
  | 'errors'
  | 'errorDetail'
  | 'instances'
  | 'instanceDetail'
  | 'map'
  | 'alerts'
  | 'alertRules'
  | 'alertRule'
  | 'alertChannels'
  | 'alertRouting'
  | 'alertMaintenance'
  | 'adminApps'
  | 'adminPending'
  | 'adminInstances'
  | 'adminTokens'
  | 'adminConfig'
  | 'adminUsers'
  | 'adminTeams'
  | 'adminAudit'
  | 'adminPrivacy'
  | 'licenses'
  | 'about'
  | 'search'
  | 'account'
  | 'customDashboards'
  | 'customDashboard'
  | 'globalMap'
  | 'explore'
  | 'compare'
  | 'reports'
  | 'report'
  | 'logs'
  | 'slos'
  | 'slo'
  | 'incidents'
  | 'incident'
  | 'databases'
  | 'database'
  | 'databaseQuery'
  | 'databaseSample'
  | 'metrics'
  | 'adminIntegrations'
  | 'network'
  | 'networkDevice'
  | 'networkInterface'
  | 'networkTraps'
  | 'networkProfiles'
  | 'networkTopology'
  | 'networkTopologyMap'
  | 'networkFacility'
  | 'networkFacilityRoom'
  | 'networkFacilityRack'
  | 'tvDashboards'
  | 'adminNetwork';

/**
 * The scope controls of the top bar (docs/15 §3.2): application (the APM area's entity selector),
 * environment, time, kind.
 */
export type ScopeControl = 'app' | 'env' | 'time' | 'kind';

/** Every scope control: screens that use none of them (settings, account, about). */
const NO_SCOPE: readonly ScopeControl[] = ['app', 'env', 'time', 'kind'];

export interface ScreenDef {
  /** Stable id (route id, menu key). */
  readonly id: string;
  /** Path relative to its layout (`/apps/:appId/` for app screens, `/` for global ones). */
  readonly path: string;
  readonly scope: 'app' | 'global';
  readonly label: ScreenLabel;
  readonly schema: UrlSchema;
  /**
   * The area (ADR-0011 C-293, routes/areas.ts): the menu section of a menu screen, the section kept
   * open on a detail screen, and the top bar's entity selector. Null: screens of no area (account,
   * search, About and the open-source licences, which the account menu opens).
   */
  readonly area: Area | null;
  /** Listed in the side menu under its area (detail and editor screens are not). */
  readonly menu: boolean;
  /** Hidden from the menu and refused by the route without it (the server enforces anyway). */
  readonly permission: Permission;
  /** Work order that builds the screen; until then the route shows the placeholder. */
  readonly owner: string;
  /** The screen supports live mode (docs/15 §3.2 live toggle). */
  readonly live?: boolean;
  /**
   * Top-bar scope controls that do nothing on this screen: shown disabled with a tooltip that
   * says so (UI review round 3). Default: none (every control applies).
   */
  readonly unusedControls?: readonly ScopeControl[];
  /**
   * The screen shows the URL filters as its own conditions (the transaction explorer), so the
   * shell does not repeat them in its filter chip bar.
   */
  readonly ownsFilterChips?: boolean;
  /**
   * Loads the screen's component (a separate chunk, docs/15 §14). The screen's work order adds
   * this line; without it the route shows the placeholder (route-pending).
   */
  readonly load?: () => Promise<ComponentType>;
}

export const SCREENS: readonly ScreenDef[] = [
  // Global screens (GlobalLayout).
  {
    id: 'overview',
    path: 'overview',
    scope: 'global',
    label: 'overview',
    schema: OverviewQ,
    area: 'overview',
    menu: true,
    permission: 'view',
    owner: 'WO-31',
    live: true,
    load: () => import('../features/overview').then((m) => m.OverviewPage),
  },
  {
    id: 'dashboards',
    path: 'dashboards',
    scope: 'global',
    label: 'customDashboards',
    schema: CommonQ,
    area: 'dashboards',
    menu: true,
    permission: 'view',
    owner: 'C-266 (F-U15)',
    unusedControls: NO_SCOPE,
    load: () =>
      import('../features/custom-dashboards/CustomDashboardsPage').then(
        (m) => m.CustomDashboardsPage,
      ),
  },
  // The wall display rotation (docs/25 §4.2, ADR-0011 C-322): the shell is hidden (TvLayout).
  {
    id: 'dashboards-tv',
    path: 'dashboards/tv',
    scope: 'global',
    label: 'tvDashboards',
    schema: TvQ,
    area: 'dashboards',
    menu: false,
    permission: 'view',
    owner: 'C-322',
    unusedControls: NO_SCOPE,
    load: () => import('../features/custom-dashboards/TvBoard').then((m) => m.TvRotationPage),
  },
  {
    id: 'custom-dashboard',
    path: 'dashboards/:dashboardId',
    scope: 'global',
    label: 'customDashboard',
    schema: CustomDashboardQ,
    area: 'dashboards',
    menu: false,
    permission: 'view',
    owner: 'C-266 (F-U15)',
    // Widgets follow the global range; live mode moves it with the clock (docs/15 §9.14).
    live: true,
    load: () =>
      import('../features/custom-dashboards/CustomDashboardPage').then(
        (m) => m.CustomDashboardPage,
      ),
  },
  // The metrics explorer (ADR-0011 C-295 (2)), in the Dashboards area.
  {
    id: 'metrics',
    path: 'metrics',
    scope: 'global',
    label: 'metrics',
    schema: MetricsQ,
    area: 'dashboards',
    menu: true,
    permission: 'view',
    owner: 'C-295 (2)',
    // Series of every entity, not transactions: the request kind does not apply.
    unusedControls: ['kind'],
    load: () => import('../features/metrics').then((m) => m.MetricsExplorerPage),
  },
  {
    id: 'global-map',
    path: 'map',
    scope: 'global',
    label: 'globalMap',
    schema: CommonQ,
    area: 'apm',
    menu: false,
    permission: 'view',
    owner: 'C-266 (F-U11)',
    load: () => import('../features/map').then((m) => m.GlobalMapPage),
  },
  {
    id: 'alerts',
    path: 'alerts',
    scope: 'global',
    label: 'alerts',
    schema: AlertsQ,
    area: 'alerts',
    menu: true,
    permission: 'view',
    owner: 'WO-38',
    // Live: the shell's overview subscription keeps the stale badge honest; the screen adds the
    // `alert` topic (pinned panel, badge, first page of events).
    live: true,
    // The page has its own application filter (URL `app`); alerts have no transaction kind
    // (UI review round 4: two application filters on one screen).
    unusedControls: ['app', 'kind'],
    load: () => import('../features/alerts/history').then((m) => m.AlertHistoryPage),
  },
  // Incidents (ADR-0010 C-285 (8)): every role reads, operators declare and change them.
  {
    id: 'incidents',
    path: 'incidents',
    scope: 'global',
    label: 'incidents',
    schema: CommonQ,
    area: 'alerts',
    menu: true,
    permission: 'view',
    owner: 'C-285 (8)',
    // The list has its own status and severity filters and follows the team filter; the
    // application, kind and time range of the top bar do not apply.
    unusedControls: NO_SCOPE,
    load: () => import('../features/incidents').then((m) => m.IncidentsPage),
  },
  {
    id: 'incident',
    path: 'incidents/:incidentId',
    scope: 'global',
    label: 'incident',
    schema: CommonQ,
    area: 'alerts',
    menu: false,
    permission: 'view',
    owner: 'C-285 (8)',
    unusedControls: NO_SCOPE,
    load: () => import('../features/incidents').then((m) => m.IncidentPage),
  },
  // SLOs and error budgets (ADR-0010 C-285 (9)): every role reads, operators edit.
  {
    id: 'slos',
    path: 'slos',
    scope: 'global',
    label: 'slos',
    schema: SlosQ,
    area: 'alerts',
    menu: true,
    permission: 'view',
    owner: 'C-285 (9)',
    // The list has its own application filter (URL `app`); SLOs are HTTP requests over their own
    // rolling window, so the kind and the time range do not apply.
    unusedControls: ['app', 'time', 'kind'],
    load: () => import('../features/slos').then((m) => m.SlosPage),
  },
  {
    id: 'slo',
    path: 'slos/:sloId',
    scope: 'global',
    label: 'slo',
    schema: CommonQ,
    area: 'alerts',
    menu: false,
    permission: 'view',
    owner: 'C-285 (9)',
    unusedControls: NO_SCOPE,
    load: () => import('../features/slos').then((m) => m.SloPage),
  },
  {
    id: 'alert-rules',
    path: 'alerts/rules',
    scope: 'global',
    label: 'alertRules',
    schema: AlertRulesQ,
    area: 'alerts',
    menu: true,
    permission: 'alerts.rules.edit',
    owner: 'WO-38',
    unusedControls: ['app', 'time', 'kind'],
    load: () => import('../features/alerts/rules').then((m) => m.AlertRulesPage),
  },
  {
    id: 'alert-rule-new',
    path: 'alerts/rules/new',
    scope: 'global',
    label: 'alertRule',
    schema: AlertRuleQ,
    area: 'alerts',
    menu: false,
    permission: 'alerts.rules.edit',
    owner: 'WO-38',
    unusedControls: NO_SCOPE,
    load: () => import('../features/alerts/rules').then((m) => m.AlertRuleEditorPage),
  },
  {
    id: 'alert-rule',
    path: 'alerts/rules/:ruleId',
    scope: 'global',
    label: 'alertRule',
    schema: AlertRuleQ,
    area: 'alerts',
    menu: false,
    permission: 'alerts.rules.edit',
    owner: 'WO-38',
    unusedControls: NO_SCOPE,
    load: () => import('../features/alerts/rules').then((m) => m.AlertRuleEditorPage),
  },
  // Notification policies and inhibition rules (ADR-0010 C-274): viewers read, operators edit.
  {
    id: 'alert-routing',
    path: 'alerts/routing',
    scope: 'global',
    label: 'alertRouting',
    schema: CommonQ,
    area: 'alerts',
    menu: true,
    permission: 'alerts.routing.view',
    owner: 'C-274',
    unusedControls: NO_SCOPE,
    load: () => import('../features/alerts/routing').then((m) => m.AlertRoutingPage),
  },
  // Maintenance windows (ADR-0010 C-285 (2)): viewers read the windows they may see, operators
  // create, change, end and delete them.
  {
    id: 'alert-maintenance',
    path: 'alerts/maintenance',
    scope: 'global',
    label: 'alertMaintenance',
    schema: MaintenanceQ,
    area: 'alerts',
    menu: true,
    permission: 'view',
    owner: 'C-285 (2)',
    unusedControls: NO_SCOPE,
    load: () => import('../features/alerts/maintenance').then((m) => m.AlertMaintenancePage),
  },
  {
    id: 'alert-channels',
    path: 'alerts/channels',
    scope: 'global',
    label: 'alertChannels',
    schema: CommonQ,
    area: 'alerts',
    menu: true,
    permission: 'alerts.rules.edit',
    owner: 'WO-38',
    unusedControls: NO_SCOPE,
    load: () => import('../features/alerts/channels').then((m) => m.AlertChannelsPage),
  },
  {
    id: 'admin-apps',
    path: 'admin/apps',
    scope: 'global',
    label: 'adminApps',
    schema: AdminAppsQ,
    area: 'admin',
    menu: true,
    permission: 'admin.view',
    owner: 'WO-39',
    unusedControls: NO_SCOPE,
    load: () => import('../features/admin/apps/AdminAppsPage').then((m) => m.AdminAppsPage),
  },
  {
    id: 'admin-pending',
    path: 'admin/pending',
    scope: 'global',
    label: 'adminPending',
    schema: CommonQ,
    area: 'admin',
    menu: true,
    // Administrators only, as the API (docs/14 §4.14, docs/16 §7.10; WO-39 PM question 1).
    permission: 'apps.manage',
    owner: 'WO-39',
    unusedControls: NO_SCOPE,
    load: () =>
      import('../features/admin/pending/AdminPendingPage').then((m) => m.AdminPendingPage),
  },
  {
    id: 'admin-instances',
    path: 'admin/instances',
    scope: 'global',
    label: 'adminInstances',
    schema: AdminInstancesQ,
    area: 'admin',
    menu: true,
    permission: 'admin.view',
    owner: 'WO-39',
    unusedControls: ['app', 'env', 'kind'],
    load: () =>
      import('../features/admin/instances/AdminInstancesPage').then((m) => m.AdminInstancesPage),
  },
  // Database monitoring targets (ADR-0011 C-295 (4)): administrators register, change, test and
  // remove them; the INTEGRATION lane adds its `load` line.
  {
    id: 'admin-integrations',
    path: 'admin/integrations',
    scope: 'global',
    label: 'adminIntegrations',
    schema: CommonQ,
    area: 'admin',
    menu: true,
    permission: 'integrations.manage',
    owner: 'C-295 (4)',
    unusedControls: NO_SCOPE,
    load: () =>
      import('../features/admin/integrations/AdminIntegrationsPage').then(
        (m) => m.AdminIntegrationsPage,
      ),
  },
  // Network device administration (docs/24 §12.7, ADR-0011 C-307): devices, SNMP credentials,
  // discovery, the trap listener and the recommended network alert rules.
  {
    id: 'admin-network',
    path: 'admin/network',
    scope: 'global',
    label: 'adminNetwork',
    schema: AdminNetworkQ,
    area: 'admin',
    menu: true,
    permission: 'network.manage',
    owner: 'C-307',
    unusedControls: NO_SCOPE,
    load: () =>
      import('../features/network/admin/AdminNetworkPage').then((m) => m.AdminNetworkPage),
  },
  {
    id: 'admin-tokens',
    path: 'admin/tokens',
    scope: 'global',
    label: 'adminTokens',
    schema: AdminTokensQ,
    area: 'admin',
    menu: true,
    permission: 'tokens.manage',
    owner: 'WO-39',
    unusedControls: NO_SCOPE,
    load: () => import('../features/admin/tokens/AdminTokensPage').then((m) => m.AdminTokensPage),
  },
  {
    id: 'admin-config',
    path: 'admin/config',
    scope: 'global',
    label: 'adminConfig',
    schema: AdminConfigQ,
    area: 'admin',
    menu: true,
    permission: 'config.push',
    owner: 'WO-39',
    unusedControls: NO_SCOPE,
    load: () => import('../features/admin/config').then((m) => m.AdminConfigPage),
  },
  {
    id: 'admin-users',
    path: 'admin/users',
    scope: 'global',
    label: 'adminUsers',
    schema: AdminUsersQ,
    area: 'admin',
    menu: true,
    permission: 'users.manage',
    owner: 'WO-39',
    unusedControls: NO_SCOPE,
    load: () => import('../features/admin/users/AdminUsersPage').then((m) => m.AdminUsersPage),
  },
  {
    id: 'admin-teams',
    path: 'admin/teams',
    scope: 'global',
    label: 'adminTeams',
    schema: AdminTeamsQ,
    area: 'admin',
    menu: true,
    permission: 'users.manage',
    owner: 'C-284',
    unusedControls: NO_SCOPE,
    load: () => import('../features/admin/teams/AdminTeamsPage').then((m) => m.AdminTeamsPage),
  },
  {
    id: 'admin-audit',
    path: 'admin/audit',
    scope: 'global',
    label: 'adminAudit',
    schema: AdminAuditQ,
    area: 'admin',
    menu: true,
    permission: 'audit.read',
    owner: 'WO-39',
    unusedControls: ['app', 'env', 'kind'],
    load: () => import('../features/admin/audit').then((m) => m.AdminAuditPage),
  },
  {
    id: 'admin-privacy',
    path: 'admin/privacy',
    scope: 'global',
    label: 'adminPrivacy',
    schema: AdminPrivacyQ,
    area: 'admin',
    menu: true,
    permission: 'privacy.delete',
    owner: 'WO-39',
    unusedControls: NO_SCOPE,
    load: () => import('../features/admin/privacy').then((m) => m.AdminPrivacyPage),
  },
  {
    id: 'licenses',
    path: 'admin/licenses',
    scope: 'global',
    label: 'licenses',
    schema: CommonQ,
    area: null,
    menu: false,
    permission: 'view',
    owner: 'WO-39',
    unusedControls: NO_SCOPE,
    load: () => import('../features/admin/about/LicensesPage').then((m) => m.LicensesPage),
  },
  {
    id: 'about',
    path: 'admin/about',
    scope: 'global',
    label: 'about',
    schema: CommonQ,
    area: null,
    menu: false,
    permission: 'view',
    owner: 'WO-39',
    unusedControls: NO_SCOPE,
    load: () => import('../features/admin/about/AboutPage').then((m) => m.AboutPage),
  },
  {
    id: 'search',
    path: 'search',
    scope: 'global',
    label: 'search',
    schema: SearchQ,
    area: null,
    menu: false,
    permission: 'view',
    owner: 'WO-39',
    unusedControls: ['kind'],
    load: () => import('../features/search').then((m) => m.SearchPage),
  },
  {
    id: 'trace',
    path: 'traces/:traceId',
    scope: 'global',
    label: 'trace',
    schema: TraceQ,
    area: 'apm',
    menu: false,
    permission: 'view',
    owner: 'WO-34',
    load: () => import('../features/trace/TracePage').then((m) => m.TracePage),
  },
  {
    id: 'account',
    path: 'account',
    scope: 'global',
    label: 'account',
    schema: CommonQ,
    area: null,
    menu: false,
    permission: 'view',
    owner: 'WO-30',
    unusedControls: NO_SCOPE,
    load: () => import('../features/auth/AccountPage').then((m) => m.AccountPage),
  },
  // The Databases area (ADR-0011 C-293, C-295 (5)): the list of the database instances the user
  // may see (discovered from the agents' connections and registered for monitoring) and one
  // database's summary (stage 2 adds the DBM tabs, docs/21 §8). Not time-bound in stage 1.
  {
    id: 'databases',
    path: 'databases',
    scope: 'global',
    label: 'databases',
    schema: DatabasesQ,
    area: 'databases',
    menu: true,
    permission: 'view',
    owner: 'C-295 (5)',
    unusedControls: ['time', 'kind'],
    load: () => import('../features/databases/DatabasesPage').then((m) => m.DatabasesPage),
  },
  {
    id: 'database',
    path: 'databases/:entityId',
    scope: 'global',
    label: 'database',
    schema: DatabaseQ,
    area: 'databases',
    menu: false,
    permission: 'view',
    owner: 'C-295 (5)',
    // One database: its environment is its own; the database monitoring tabs (docs/21 §8) run on
    // the global time range, the activity tab has its own "now" (10-second refresh).
    unusedControls: ['env', 'kind'],
    live: true,
    load: () => import('../features/databases/DatabasePage').then((m) => m.DatabasePage),
  },
  {
    id: 'database-query',
    path: 'databases/:entityId/queries/:signature',
    scope: 'global',
    label: 'databaseQuery',
    schema: DatabaseQueryQ,
    area: 'databases',
    menu: false,
    permission: 'view',
    owner: 'C-306',
    unusedControls: ['env', 'kind'],
    load: () =>
      import('../features/databases/dbm/DatabaseQueryPage').then((m) => m.DatabaseQueryPage),
  },
  {
    id: 'database-sample',
    path: 'databases/:entityId/samples/:sampleId',
    scope: 'global',
    label: 'databaseSample',
    schema: DatabaseSampleQ,
    area: 'databases',
    menu: false,
    permission: 'view',
    owner: 'C-306',
    unusedControls: ['env', 'kind'],
    load: () =>
      import('../features/databases/dbm/DatabaseSamplePage').then((m) => m.DatabaseSamplePage),
  },
  // The Infrastructure area: network devices over SNMP (docs/24 §12, ADR-0011 C-307).
  {
    id: 'network',
    path: 'network',
    scope: 'global',
    label: 'network',
    schema: NetworkListQ,
    area: 'infrastructure',
    menu: true,
    permission: 'view',
    owner: 'C-307',
    // The device list is the current state (15-second refresh); environments are not a device notion.
    unusedControls: ['time', 'kind', 'env'],
    load: () => import('../features/network/NetworkListPage').then((m) => m.NetworkListPage),
  },
  {
    id: 'network-device',
    path: 'network/devices/:entityId',
    scope: 'global',
    label: 'networkDevice',
    schema: NetworkDeviceQ,
    area: 'infrastructure',
    menu: false,
    permission: 'view',
    owner: 'C-307',
    // Charts, availability and events follow the global time range; the header is the current state.
    unusedControls: ['env', 'kind'],
    live: true,
    load: () => import('../features/network/DevicePage').then((m) => m.DevicePage),
  },
  {
    id: 'network-interface',
    path: 'network/interfaces/:entityId',
    scope: 'global',
    label: 'networkInterface',
    schema: NetworkInterfaceQ,
    area: 'infrastructure',
    menu: false,
    permission: 'view',
    owner: 'C-307',
    unusedControls: ['env', 'kind'],
    live: true,
    load: () => import('../features/network/InterfacePage').then((m) => m.InterfacePage),
  },
  {
    id: 'network-traps',
    path: 'network/traps',
    scope: 'global',
    label: 'networkTraps',
    schema: NetworkTrapsQ,
    area: 'infrastructure',
    menu: false,
    permission: 'view',
    owner: 'C-307',
    unusedControls: ['env', 'kind'],
    live: true,
    load: () => import('../features/network/TrapsPage').then((m) => m.TrapsPage),
  },
  {
    id: 'network-profiles',
    path: 'network/profiles',
    scope: 'global',
    label: 'networkProfiles',
    schema: CommonQ,
    area: 'infrastructure',
    menu: false,
    permission: 'view',
    owner: 'C-307',
    unusedControls: NO_SCOPE,
    load: () => import('../features/network/ProfilesPage').then((m) => m.ProfilesPage),
  },
  // Topology map and facility views (docs/25 §5, ADR-0011 C-322): tabs of the Network screen (no
  // menu line of their own, the 1366 × 768 menu rule of C-307 NDM-UI (1)). The current state with a
  // 15-second refresh: no time range, environment or kind.
  {
    id: 'network-topology',
    path: 'network/topology',
    scope: 'global',
    label: 'networkTopology',
    schema: TopologyQ,
    area: 'infrastructure',
    menu: false,
    permission: 'view',
    owner: 'C-322',
    unusedControls: NO_SCOPE,
    load: () => import('../features/topology/TopologyPage').then((m) => m.TopologyPage),
  },
  {
    id: 'network-topology-map',
    path: 'network/topology/:mapId',
    scope: 'global',
    label: 'networkTopologyMap',
    schema: TopologyQ,
    area: 'infrastructure',
    menu: false,
    permission: 'view',
    owner: 'C-322',
    unusedControls: NO_SCOPE,
    load: () => import('../features/topology/TopologyPage').then((m) => m.TopologyPage),
  },
  {
    id: 'network-facility',
    path: 'network/facility',
    scope: 'global',
    label: 'networkFacility',
    schema: FacilityQ,
    area: 'infrastructure',
    menu: false,
    permission: 'view',
    owner: 'C-322',
    unusedControls: NO_SCOPE,
    load: () => import('../features/facility/FacilityPage').then((m) => m.FacilityPage),
  },
  {
    id: 'network-facility-room',
    path: 'network/facility/rooms/:roomId',
    scope: 'global',
    label: 'networkFacilityRoom',
    schema: FacilityRoomQ,
    area: 'infrastructure',
    menu: false,
    permission: 'view',
    owner: 'C-322',
    unusedControls: NO_SCOPE,
    load: () => import('../features/facility/RoomPage').then((m) => m.RoomPage),
  },
  {
    id: 'network-facility-rack',
    path: 'network/facility/racks/:rackId',
    scope: 'global',
    label: 'networkFacilityRack',
    schema: FacilityRackQ,
    area: 'infrastructure',
    menu: false,
    permission: 'view',
    owner: 'C-322',
    unusedControls: NO_SCOPE,
    load: () => import('../features/facility/RackPage').then((m) => m.RackPage),
  },
  // Application screens (AppLayout, /apps/:appId/...).
  {
    id: 'dashboard',
    path: 'dashboard',
    scope: 'app',
    label: 'dashboard',
    schema: DashboardQ,
    area: 'apm',
    menu: true,
    permission: 'view',
    owner: 'WO-32',
    live: true,
    load: () => import('../features/dashboard').then((m) => m.DashboardPage),
  },
  {
    id: 'xlog',
    path: 'xlog',
    scope: 'app',
    label: 'xlog',
    schema: XLogQ,
    area: 'apm',
    menu: true,
    permission: 'view',
    owner: 'WO-33',
    live: true,
    load: () => import('../features/xlog').then((m) => m.XLogPage),
  },
  {
    id: 'transaction',
    path: 'transactions/:txId',
    scope: 'app',
    label: 'transaction',
    schema: TxDetailQ,
    area: 'apm',
    menu: false,
    permission: 'view',
    owner: 'WO-34',
    load: () => import('../features/transaction/TransactionPage').then((m) => m.TransactionPage),
  },
  {
    id: 'active',
    path: 'active',
    scope: 'app',
    label: 'active',
    schema: ActiveQ,
    area: 'apm',
    menu: true,
    permission: 'view',
    owner: 'WO-35',
    live: true,
    load: () => import('../features/active').then((m) => m.ActivePage),
  },
  {
    id: 'instances',
    path: 'instances',
    scope: 'app',
    label: 'instances',
    schema: CommonQ,
    area: 'apm',
    menu: true,
    permission: 'view',
    owner: 'WO-37',
    load: () => import('../features/instances/InstancesPage').then((m) => m.InstancesPage),
  },
  {
    id: 'instance',
    path: 'instances/:instanceId',
    scope: 'app',
    label: 'instanceDetail',
    schema: InstanceQ,
    area: 'apm',
    menu: false,
    permission: 'view',
    owner: 'WO-37',
    load: () => import('../features/instances/InstancePage').then((m) => m.InstancePage),
  },
  {
    id: 'map',
    path: 'map',
    scope: 'app',
    label: 'map',
    schema: CommonQ,
    area: 'apm',
    menu: true,
    permission: 'view',
    owner: 'F-U11 (S)',
    load: () => import('../features/map').then((m) => m.MapPage),
  },
  {
    id: 'services',
    path: 'stats/services',
    scope: 'app',
    label: 'services',
    schema: StatsListQ,
    area: 'apm',
    menu: true,
    permission: 'view',
    owner: 'WO-36',
    load: () => import('../features/stats/services/ServicesPage').then((m) => m.ServicesPage),
  },
  {
    id: 'explore',
    path: 'explore',
    scope: 'app',
    label: 'explore',
    schema: XLogQ,
    area: 'apm',
    menu: true,
    permission: 'view',
    owner: 'C-265',
    ownsFilterChips: true,
    load: () => import('../features/explore').then((m) => m.ExplorePage),
  },
  {
    id: 'service',
    path: 'stats/services/:serviceId',
    scope: 'app',
    label: 'serviceDetail',
    schema: ServiceDetailQ,
    area: 'apm',
    menu: false,
    permission: 'view',
    owner: 'WO-36',
    load: () =>
      import('../features/stats/services/ServiceDetailPage').then((m) => m.ServiceDetailPage),
  },
  {
    id: 'sql',
    path: 'stats/sql',
    scope: 'app',
    label: 'sql',
    schema: SqlQ,
    area: 'apm',
    menu: true,
    permission: 'view',
    owner: 'WO-36',
    load: () => import('../features/stats/sql/SqlPage').then((m) => m.SqlPage),
  },
  {
    id: 'sql-detail',
    path: 'stats/sql/:sqlId',
    scope: 'app',
    label: 'sqlDetail',
    schema: CommonQ,
    area: 'apm',
    menu: false,
    permission: 'view',
    owner: 'WO-36',
    load: () => import('../features/stats/sql/SqlDetailPage').then((m) => m.SqlDetailPage),
  },
  {
    id: 'external',
    path: 'stats/external',
    scope: 'app',
    label: 'external',
    schema: StatsListQ,
    area: 'apm',
    menu: true,
    permission: 'view',
    owner: 'WO-36',
    load: () => import('../features/stats/external/ExternalPage').then((m) => m.ExternalPage),
  },
  {
    id: 'external-detail',
    path: 'stats/external/:hostId',
    scope: 'app',
    label: 'externalDetail',
    schema: CommonQ,
    area: 'apm',
    menu: false,
    permission: 'view',
    owner: 'WO-36',
    load: () =>
      import('../features/stats/external/ExternalDetailPage').then((m) => m.ExternalDetailPage),
  },
  {
    id: 'errors',
    path: 'stats/errors',
    scope: 'app',
    label: 'errors',
    schema: ErrorsQ,
    area: 'apm',
    menu: true,
    permission: 'view',
    owner: 'WO-36',
    load: () => import('../features/stats/errors/ErrorsPage').then((m) => m.ErrorsPage),
  },
  {
    id: 'compare',
    path: 'compare',
    scope: 'app',
    label: 'compare',
    schema: CompareQ,
    area: 'apm',
    menu: true,
    permission: 'view',
    owner: 'C-266 (F-U12)',
    load: () => import('../features/compare').then((m) => m.ComparePage),
  },
  // Reports (C-275, F-S12): a global screen (one application or all of them) listed last in the
  // APM area, so it sits here among the application screens.
  {
    id: 'reports',
    path: 'reports',
    scope: 'global',
    label: 'reports',
    schema: ReportsQ,
    area: 'apm',
    menu: true,
    permission: 'view',
    owner: 'C-275 (F-S12)',
    unusedControls: NO_SCOPE,
    load: () => import('../features/reports').then((m) => m.ReportsPage),
  },
  {
    id: 'report',
    path: 'reports/:reportId',
    scope: 'global',
    label: 'report',
    schema: CommonQ,
    area: 'apm',
    menu: false,
    permission: 'view',
    owner: 'C-275 (F-S12)',
    unusedControls: NO_SCOPE,
    load: () => import('../features/reports').then((m) => m.ReportPage),
  },
  // Collected application log lines (ADR-0010 C-280): the Logs area (ADR-0011 C-293); an
  // application screen, so the top bar keeps the application selector on it.
  {
    id: 'logs',
    path: 'logs',
    scope: 'app',
    label: 'logs',
    schema: LogsQ,
    area: 'logs',
    menu: true,
    permission: 'view',
    owner: 'C-280 (F-S13)',
    unusedControls: ['kind'],
    load: () => import('../features/logs').then((m) => m.LogsPage),
  },
  {
    id: 'error-detail',
    path: 'stats/errors/:groupId',
    scope: 'app',
    label: 'errorDetail',
    schema: CommonQ,
    area: 'apm',
    menu: false,
    permission: 'view',
    owner: 'WO-36',
    load: () => import('../features/stats/errors/ErrorDetailPage').then((m) => m.ErrorDetailPage),
  },
];

/** The screen of an id (throws on a typo: the registry is static). */
export function screenById(id: string): ScreenDef {
  const screen = SCREENS.find((s) => s.id === id);
  if (screen === undefined) {
    throw new Error(`Unknown screen ${id}`);
  }
  return screen;
}

/** Screens with the kiosk layout (docs/15 §3.4: "전체 현황·대시보드·액티브에서 지원"). */
const KIOSK_SCREEN_IDS: ReadonlySet<string> = new Set(['overview', 'dashboard', 'active']);

/**
 * True when `?kiosk=1` applies to the screen: the kiosk layout and the kiosk "session expired"
 * notice exist on the overview, the dashboard and active transactions only. Elsewhere the key is
 * ignored (it stays in the URL and is carried back to those screens) and the normal shell shows.
 */
export function kioskApplies(kiosk: boolean, screen: ScreenDef | null): boolean {
  return kiosk && screen !== null && KIOSK_SCREEN_IDS.has(screen.id);
}

/**
 * True when the wall display (TV) layout applies (docs/25 §4.2, ADR-0011 C-322): the rotation
 * screen always, one user-defined dashboard with `?tv=1`. Unlike the kiosk it changes nothing of
 * the session: a signed-out wall display gets the sign-in page and comes back to the same address.
 */
export function tvApplies(search: string, screen: ScreenDef | null): boolean {
  if (screen === null) {
    return false;
  }
  if (screen.id === 'dashboards-tv') {
    return true;
  }
  return screen.id === 'custom-dashboard' && new URLSearchParams(search).get('tv') === '1';
}

/** The URL path of an app screen (`/apps/3/xlog`) or a global one (`/overview`). */
export function screenPath(screen: ScreenDef, appId?: number | null): string {
  if (screen.scope === 'app') {
    if (appId === undefined || appId === null) {
      throw new Error(`Screen ${screen.id} needs an application`);
    }
    return `/apps/${String(appId)}/${screen.path}`;
  }
  return `/${screen.path}`;
}
