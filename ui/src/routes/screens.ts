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
  AdminIntegrationsQ,
  AwsResourceQ,
  AwsResourcesQ,
  HostQ,
  HostsQ,
  KafkaClusterQ,
  KafkaGroupQ,
  KafkaListQ,
} from '../state/infraUrlState';
import { LiveQ } from '../state/liveUrlState';
import {
  AdminNetworkQ,
  networkDevicesRedirect,
  NetworkDeviceQ,
  NetworkEventsQ,
  NetworkInterfaceQ,
  NetworkInterfacesQ,
  NetworkListQ,
  NetworkOverviewQ,
  NetworkPerformanceQ,
  NetworkTrapsQ,
  networkTrapsRedirect,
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
  DatabasesLiveQ,
  DatabasesQ,
  DatabasesQueriesQ,
  DatabasesAnalysisQ,
  DatabasesEventsQ,
  DatabasesRecommendationsQ,
  ErrorsQ,
  GlobalLogsQ,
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
  | 'live'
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
  | 'globalLogs'
  | 'slos'
  | 'slo'
  | 'incidents'
  | 'incident'
  | 'databases'
  | 'databaseLive'
  | 'databaseQueries'
  | 'databaseEvents'
  | 'databaseAnalysis'
  | 'databaseRecommendations'
  | 'database'
  | 'databaseQuery'
  | 'databaseSample'
  | 'metrics'
  | 'adminIntegrations'
  | 'network'
  | 'networkOverview'
  | 'networkDevices'
  | 'networkInterfaces'
  | 'networkEvents'
  | 'networkPerformance'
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
  | 'adminNetwork'
  | 'hosts'
  | 'host'
  | 'kafka'
  | 'kafkaCluster'
  | 'kafkaGroup'
  | 'awsResources'
  | 'awsResource';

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
  /**
   * An earlier address of the screen that now lives elsewhere (docs/26 §3.1, ADR-0011 C-327): the
   * target path with its query for a URL that should go on, or null to open this screen.
   */
  readonly redirect?: (url: URL) => string | null;
  /**
   * The menu marks the screen "Beta" (ADR-0011 C-332 (2)): the infrastructure (network) screens and
   * the SLO list and detail. The server may list more (`beta_screens` of GET /ui/menu); this flag
   * shows the badge before that setting is read.
   */
  readonly beta?: boolean;
  /**
   * An application screen's global screen (ADR-0011 C-340): the side menu opens it instead of the
   * application screen when no application can be chosen (no route application and no recent
   * one) and while it is the current screen. The logs screen's is the logs of every application
   * and host.
   */
  readonly globalAlternative?: string;
  /**
   * A menu screen listed only while a condition holds (ADR-0011 C-347): `awsResources` while the
   * user sees at least one AWS resource (the side menu asks once in a while). The route opens
   * regardless.
   */
  readonly menuWhen?: 'awsResources';
}

export const SCREENS: readonly ScreenDef[] = [
  // Global screens (GlobalLayout).
  // The live console (docs/15 §9.24, ADR-0011 C-329): the first screen (`/` opens it) and the first
  // item of the overview area. Always live (the `pulse` topic every second); no time range or kind.
  {
    id: 'live',
    path: 'live',
    scope: 'global',
    label: 'live',
    schema: LiveQ,
    area: 'overview',
    menu: true,
    permission: 'view',
    owner: 'C-329',
    unusedControls: ['app', 'time', 'kind'],
    load: () => import('../features/live').then((m) => m.LivePage),
  },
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
    beta: true,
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
    beta: true,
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
    schema: AdminIntegrationsQ,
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
  // The Databases area (ADR-0011 C-293, C-295 (5), docs/26 §2.1 C-326): the overview (status
  // band, load of the most loaded databases, recent changes and the list of the database
  // instances the user may see, on the global time range), the live sessions of every database,
  // the queries of every database, then one database's screens (the DBM tabs, docs/21 §8).
  {
    id: 'databases',
    path: 'databases',
    scope: 'global',
    label: 'databases',
    schema: DatabasesQ,
    area: 'databases',
    menu: true,
    permission: 'view',
    owner: 'C-326',
    unusedControls: ['kind'],
    load: () => import('../features/databases/DatabasesPage').then((m) => m.DatabasesPage),
  },
  {
    id: 'databases-live',
    path: 'databases/live',
    scope: 'global',
    label: 'databaseLive',
    schema: DatabasesLiveQ,
    area: 'databases',
    menu: true,
    permission: 'view',
    owner: 'C-326',
    // "Now" with a 10-second refresh, or a past point of its own (not the time range).
    unusedControls: ['time', 'kind'],
    load: () =>
      import('../features/databases/area/DatabasesLivePage').then((m) => m.DatabasesLivePage),
  },
  {
    id: 'databases-queries',
    path: 'databases/queries',
    scope: 'global',
    label: 'databaseQueries',
    schema: DatabasesQueriesQ,
    area: 'databases',
    menu: true,
    permission: 'view',
    owner: 'C-326',
    unusedControls: ['kind'],
    load: () =>
      import('../features/databases/area/DatabasesQueriesPage').then((m) => m.DatabasesQueriesPage),
  },
  // DB-ANALYSIS: databases-events, databases-analysis, databases-recommendations (docs/26 2.1 order)
  {
    id: 'databases-events',
    path: 'databases/events',
    scope: 'global',
    label: 'databaseEvents',
    schema: DatabasesEventsQ,
    area: 'databases',
    menu: true,
    permission: 'view',
    owner: 'C-326',
    unusedControls: ['kind'],
    load: () =>
      import('../features/databases/analysis/DatabasesEventsPage').then(
        (m) => m.DatabasesEventsPage,
      ),
  },
  {
    id: 'databases-analysis',
    path: 'databases/analysis',
    scope: 'global',
    label: 'databaseAnalysis',
    schema: DatabasesAnalysisQ,
    area: 'databases',
    menu: true,
    permission: 'view',
    owner: 'C-326',
    unusedControls: ['kind'],
    load: () =>
      import('../features/databases/analysis/DatabasesAnalysisPage').then(
        (m) => m.DatabasesAnalysisPage,
      ),
  },
  {
    id: 'databases-recommendations',
    path: 'databases/recommendations',
    scope: 'global',
    label: 'databaseRecommendations',
    schema: DatabasesRecommendationsQ,
    area: 'databases',
    menu: true,
    permission: 'view',
    owner: 'C-326',
    // The stored state of the newest evaluation (every 5 minutes): not a time range.
    unusedControls: ['time', 'kind'],
    load: () =>
      import('../features/databases/analysis/DatabasesRecommendationsPage').then(
        (m) => m.DatabasesRecommendationsPage,
      ),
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
  // The Infrastructure area: network devices over SNMP (docs/24 §12, ADR-0011 C-307), with the
  // menu of docs/26 §3.1 (ADR-0011 C-327): overview, devices, interfaces, topology, events, server
  // rooms, performance. The overview takes `/network`; an earlier device list address
  // (`/network?state=…`) goes on to `/network/devices` with its query.
  {
    id: 'network',
    path: 'network',
    scope: 'global',
    label: 'networkOverview',
    schema: NetworkOverviewQ,
    area: 'infrastructure',
    beta: true,
    menu: true,
    permission: 'view',
    owner: 'C-327',
    // The current state (15-second refresh); environments are not a device notion.
    unusedControls: ['time', 'kind', 'env'],
    redirect: networkDevicesRedirect,
    load: () => import('../features/network/OverviewPage').then((m) => m.NetworkOverviewPage),
  },
  {
    id: 'network-devices',
    path: 'network/devices',
    scope: 'global',
    label: 'networkDevices',
    schema: NetworkListQ,
    area: 'infrastructure',
    beta: true,
    menu: true,
    permission: 'view',
    owner: 'C-327',
    unusedControls: ['time', 'kind', 'env'],
    load: () => import('../features/network/NetworkListPage').then((m) => m.NetworkListPage),
  },
  {
    id: 'network-interfaces',
    path: 'network/interfaces',
    scope: 'global',
    label: 'networkInterfaces',
    schema: NetworkInterfacesQ,
    area: 'infrastructure',
    beta: true,
    menu: true,
    permission: 'view',
    owner: 'C-327',
    unusedControls: ['time', 'kind', 'env'],
    load: () => import('../features/network/InterfacesPage').then((m) => m.NetworkInterfacesPage),
  },
  {
    id: 'network-device',
    path: 'network/devices/:entityId',
    scope: 'global',
    label: 'networkDevice',
    schema: NetworkDeviceQ,
    area: 'infrastructure',
    beta: true,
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
    beta: true,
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
    beta: true,
    menu: false,
    permission: 'view',
    owner: 'C-307',
    unusedControls: ['env', 'kind'],
    live: true,
    // The traps joined the events screen (docs/26 §3.1.5): the address goes on to its trap view.
    redirect: networkTrapsRedirect,
    load: () => import('../features/network/EventsPage').then((m) => m.NetworkEventsPage),
  },
  {
    id: 'network-profiles',
    path: 'network/profiles',
    scope: 'global',
    label: 'networkProfiles',
    schema: CommonQ,
    area: 'infrastructure',
    beta: true,
    menu: false,
    permission: 'view',
    owner: 'C-307',
    unusedControls: NO_SCOPE,
    load: () => import('../features/network/ProfilesPage').then((m) => m.ProfilesPage),
  },
  // Topology map and facility views (docs/25 §5, ADR-0011 C-322): menu items of the Network area
  // since the menu shows the current area only (docs/26 §1, C-325). The current state with a
  // 15-second refresh: no time range, environment or kind.
  {
    id: 'network-topology',
    path: 'network/topology',
    scope: 'global',
    label: 'networkTopology',
    schema: TopologyQ,
    area: 'infrastructure',
    beta: true,
    menu: true,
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
    beta: true,
    menu: false,
    permission: 'view',
    owner: 'C-322',
    unusedControls: NO_SCOPE,
    load: () => import('../features/topology/TopologyPage').then((m) => m.TopologyPage),
  },
  // Events across the devices (docs/26 §3.1.5): state events, traps and network alerts in one
  // stream over the global range (at most 30 days).
  {
    id: 'network-events',
    path: 'network/events',
    scope: 'global',
    label: 'networkEvents',
    schema: NetworkEventsQ,
    area: 'infrastructure',
    beta: true,
    menu: true,
    permission: 'view',
    owner: 'C-327',
    unusedControls: ['env', 'kind'],
    live: true,
    load: () => import('../features/network/EventsPage').then((m) => m.NetworkEventsPage),
  },
  {
    id: 'network-facility',
    path: 'network/facility',
    scope: 'global',
    label: 'networkFacility',
    schema: FacilityQ,
    area: 'infrastructure',
    beta: true,
    menu: true,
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
    beta: true,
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
    beta: true,
    menu: false,
    permission: 'view',
    owner: 'C-322',
    unusedControls: NO_SCOPE,
    load: () => import('../features/facility/RackPage').then((m) => m.RackPage),
  },
  // Rankings and capacity over the global range (docs/26 §3.1.7).
  {
    id: 'network-performance',
    path: 'network/performance',
    scope: 'global',
    label: 'networkPerformance',
    schema: NetworkPerformanceQ,
    area: 'infrastructure',
    beta: true,
    menu: true,
    permission: 'view',
    owner: 'C-327',
    unusedControls: ['env', 'kind'],
    load: () => import('../features/network/PerformancePage').then((m) => m.NetworkPerformancePage),
  },
  // Hosts and Kafka (docs/27 §4, ADR-0011 C-333~C-337): Rocky Linux and EC2 hosts (host agent,
  // EC2, Java agent) and Kafka and MSK clusters with their brokers, topics and consumer groups.
  {
    id: 'hosts',
    path: 'hosts',
    scope: 'global',
    label: 'hosts',
    schema: HostsQ,
    area: 'infrastructure',
    beta: true,
    menu: true,
    permission: 'view',
    owner: 'C-336',
    // The figures are the last five minutes (30-second refresh); env is a host tag filter.
    unusedControls: ['time', 'kind'],
    load: () => import('../features/hosts/HostsPage').then((m) => m.HostsPage),
  },
  {
    id: 'host',
    path: 'hosts/:entityId',
    scope: 'global',
    label: 'host',
    schema: HostQ,
    area: 'infrastructure',
    beta: true,
    menu: false,
    permission: 'view',
    owner: 'C-336',
    unusedControls: ['env', 'kind'],
    load: () => import('../features/hosts/HostPage').then((m) => m.HostPage),
  },
  {
    id: 'kafka',
    path: 'kafka',
    scope: 'global',
    label: 'kafka',
    schema: KafkaListQ,
    area: 'infrastructure',
    beta: true,
    menu: true,
    permission: 'view',
    owner: 'C-335',
    unusedControls: ['time', 'kind'],
    load: () => import('../features/kafka/KafkaClustersPage').then((m) => m.KafkaClustersPage),
  },
  {
    id: 'kafka-cluster',
    path: 'kafka/:entityId',
    scope: 'global',
    label: 'kafkaCluster',
    schema: KafkaClusterQ,
    area: 'infrastructure',
    beta: true,
    menu: false,
    permission: 'view',
    owner: 'C-335',
    unusedControls: ['env', 'kind'],
    load: () => import('../features/kafka/KafkaClusterPage').then((m) => m.KafkaClusterPage),
  },
  {
    id: 'kafka-group',
    path: 'kafka/:entityId/groups/:groupEntityId',
    scope: 'global',
    label: 'kafkaGroup',
    schema: KafkaGroupQ,
    area: 'infrastructure',
    beta: true,
    menu: false,
    permission: 'view',
    owner: 'C-335',
    unusedControls: ['env', 'kind'],
    load: () => import('../features/kafka/KafkaGroupPage').then((m) => m.KafkaGroupPage),
  },
  // AWS resources (docs/27 §3.1.8 item 10, ADR-0011 C-347): the resources the extra CloudWatch
  // metrics of an AWS account connection named (load balancers, NAT gateways, queues, functions)
  // and each connection's collection, listed in the menu for a user who sees at least one.
  {
    id: 'aws-resources',
    path: 'aws/resources',
    scope: 'global',
    label: 'awsResources',
    schema: AwsResourcesQ,
    area: 'infrastructure',
    beta: true,
    menu: true,
    menuWhen: 'awsResources',
    permission: 'view',
    owner: 'C-347',
    // The list is the resources as last seen (one-minute refresh); env is not an AWS resource tag.
    unusedControls: ['env', 'time', 'kind'],
    load: () => import('../features/aws/AwsResourcesPage').then((m) => m.AwsResourcesPage),
  },
  {
    id: 'aws-resource',
    path: 'aws/resources/:entityId',
    scope: 'global',
    label: 'awsResource',
    schema: AwsResourceQ,
    area: 'infrastructure',
    beta: true,
    menu: false,
    permission: 'view',
    owner: 'C-347',
    unusedControls: ['env', 'kind'],
    load: () => import('../features/aws/AwsResourcePage').then((m) => m.AwsResourcePage),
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
    globalAlternative: 'global-logs',
    load: () => import('../features/logs').then((m) => m.LogsPage),
  },
  // The lines of every application and host the user may see (ADR-0011 C-340): Java agent lines
  // and the host agent's files, nginx logs and journal, with source, host and file filters. Not a
  // menu item of its own: the Logs item opens it when no application is chosen, the host screen's
  // "View logs" link opens it for one host.
  {
    id: 'global-logs',
    path: 'logs',
    scope: 'global',
    label: 'globalLogs',
    schema: GlobalLogsQ,
    area: 'logs',
    menu: false,
    permission: 'view',
    owner: 'C-340',
    unusedControls: ['kind'],
    load: () => import('../features/logs').then((m) => m.GlobalLogsPage),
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

/**
 * Screens with the kiosk layout (docs/15 §3.4: "전체 현황·대시보드·액티브에서 지원", and the live
 * console, ADR-0011 C-329 (3)).
 */
const KIOSK_SCREEN_IDS: ReadonlySet<string> = new Set(['live', 'overview', 'dashboard', 'active']);

/**
 * True when `?kiosk=1` applies to the screen: the kiosk layout and the kiosk "session expired"
 * notice exist on the live console, the overview, the dashboard and active transactions only.
 * Elsewhere the key is ignored (it stays in the URL and is carried back to those screens) and the
 * normal shell shows.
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
