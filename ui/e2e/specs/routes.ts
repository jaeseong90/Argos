// SPDX-License-Identifier: Apache-2.0
//
// Every route of the WO-30 shell (docs/15 §3.1, ADR-0010 C-166 app-scoped paths) with the manifest
// values that fill its parameters: the built screens (/login, /setup, /account and every registry
// entry with a `load` line, e.g. the WO-34 detail and trace routes, the WO-38 alert screens and
// the WO-39 admin screens and global search, which the page hooks of every visit then check too)
// and the lazy placeholders of the screens not built yet (route-pending). The layout spec opens
// each at 1366x768; routes.test.ts keeps this list in step with src/routes/screens.ts.
import type { SeedManifest } from '../stack/manifest';

export interface ShellRoute {
  /** docs/15 §3.1 path pattern (as in src/routes/screens.ts, with the layout prefix). */
  readonly pattern: string;
  /** Who shows it: the WO-30 screen, or the placeholder until its work order. */
  readonly kind: 'screen' | 'placeholder';
  /** Role that may open it (the side menu hides the others). */
  readonly role: 'viewer' | 'operator' | 'admin' | 'anonymous';
}

export const SHELL_ROUTES: readonly ShellRoute[] = [
  { pattern: '/login', kind: 'screen', role: 'anonymous' },
  // With an administrator present the wizard is closed and says so (docs/15 §9.11, SEC-47).
  { pattern: '/setup', kind: 'screen', role: 'anonymous' },
  { pattern: '/account', kind: 'screen', role: 'viewer' },
  // The live console (ADR-0011 C-329 (1)): the start page, first item of the overview area.
  { pattern: '/live', kind: 'screen', role: 'viewer' },
  { pattern: '/overview', kind: 'screen', role: 'viewer' },
  { pattern: '/alerts', kind: 'screen', role: 'viewer' },
  { pattern: '/alerts/rules', kind: 'screen', role: 'operator' },
  { pattern: '/alerts/rules/new', kind: 'screen', role: 'operator' },
  { pattern: '/alerts/rules/:ruleId', kind: 'screen', role: 'operator' },
  // Notification routing (ADR-0010 C-274): viewers read it.
  { pattern: '/alerts/routing', kind: 'screen', role: 'viewer' },
  { pattern: '/alerts/channels', kind: 'screen', role: 'operator' },
  // Maintenance windows (ADR-0010 C-285 (2)): viewers read them.
  { pattern: '/alerts/maintenance', kind: 'screen', role: 'viewer' },
  { pattern: '/admin/apps', kind: 'screen', role: 'operator' },
  { pattern: '/admin/pending', kind: 'screen', role: 'admin' },
  { pattern: '/admin/instances', kind: 'screen', role: 'operator' },
  { pattern: '/admin/tokens', kind: 'screen', role: 'admin' },
  { pattern: '/admin/config', kind: 'screen', role: 'admin' },
  { pattern: '/admin/users', kind: 'screen', role: 'admin' },
  // Teams (ADR-0010 C-284): administrators manage them.
  { pattern: '/admin/teams', kind: 'screen', role: 'admin' },
  { pattern: '/admin/audit', kind: 'screen', role: 'admin' },
  { pattern: '/admin/privacy', kind: 'screen', role: 'admin' },
  { pattern: '/admin/licenses', kind: 'screen', role: 'viewer' },
  { pattern: '/admin/about', kind: 'screen', role: 'viewer' },
  { pattern: '/search', kind: 'screen', role: 'viewer' },
  { pattern: '/traces/:traceId', kind: 'screen', role: 'viewer' },
  { pattern: '/apps/:appId/dashboard', kind: 'screen', role: 'viewer' },
  { pattern: '/apps/:appId/xlog', kind: 'screen', role: 'viewer' },
  { pattern: '/apps/:appId/transactions/:txId', kind: 'screen', role: 'viewer' },
  { pattern: '/apps/:appId/active', kind: 'screen', role: 'viewer' },
  { pattern: '/apps/:appId/stats/services', kind: 'screen', role: 'viewer' },
  { pattern: '/apps/:appId/stats/services/:serviceId', kind: 'screen', role: 'viewer' },
  { pattern: '/apps/:appId/stats/sql', kind: 'screen', role: 'viewer' },
  { pattern: '/apps/:appId/stats/sql/:sqlId', kind: 'screen', role: 'viewer' },
  { pattern: '/apps/:appId/stats/external', kind: 'screen', role: 'viewer' },
  { pattern: '/apps/:appId/stats/external/:hostId', kind: 'screen', role: 'viewer' },
  { pattern: '/apps/:appId/stats/errors', kind: 'screen', role: 'viewer' },
  { pattern: '/apps/:appId/stats/errors/:groupId', kind: 'screen', role: 'viewer' },
  { pattern: '/apps/:appId/instances', kind: 'screen', role: 'viewer' },
  { pattern: '/apps/:appId/instances/:instanceId', kind: 'screen', role: 'viewer' },
  // User-defined dashboards (C-266, F-U15): the list and one dashboard.
  { pattern: '/dashboards', kind: 'screen', role: 'viewer' },
  { pattern: '/dashboards/:dashboardId', kind: 'screen', role: 'viewer' },
  // The wall display rotation of dashboards (ADR-0011 C-322, docs/25 §4.2).
  { pattern: '/dashboards/tv', kind: 'screen', role: 'viewer' },
  // Transaction explorer (C-265) and period comparison (C-266, F-U12).
  { pattern: '/apps/:appId/explore', kind: 'screen', role: 'viewer' },
  { pattern: '/apps/:appId/compare', kind: 'screen', role: 'viewer' },
  // The application map (C-266, F-U11): one application's map and the map of an environment.
  { pattern: '/apps/:appId/map', kind: 'screen', role: 'viewer' },
  { pattern: '/map', kind: 'screen', role: 'viewer' },
  // Reports (C-275, F-S12): the list with its schedules tab, and one report.
  { pattern: '/reports', kind: 'screen', role: 'viewer' },
  { pattern: '/reports/:reportId', kind: 'screen', role: 'viewer' },
  // Logs (C-280, F-S13): the collected application log lines of one application, and the lines
  // of every application and host (ADR-0011 C-340).
  { pattern: '/apps/:appId/logs', kind: 'screen', role: 'viewer' },
  { pattern: '/logs', kind: 'screen', role: 'viewer' },
  // SLOs (ADR-0010 C-285 (9)): the list and one SLO.
  { pattern: '/slos', kind: 'screen', role: 'viewer' },
  { pattern: '/slos/:sloId', kind: 'screen', role: 'viewer' },
  // Incidents (ADR-0010 C-285 (8)): the list and one incident.
  { pattern: '/incidents', kind: 'screen', role: 'viewer' },
  { pattern: '/incidents/:incidentId', kind: 'screen', role: 'viewer' },
  // The Databases area (ADR-0011 C-295 (5)): the database list and one database (a well-formed id
  // that may not exist: the page's not-found state).
  { pattern: '/databases', kind: 'screen', role: 'viewer' },
  // DB-FLEET (ADR-0011 C-326): live sessions and queries of every database in scope.
  { pattern: '/databases/live', kind: 'screen', role: 'viewer' },
  { pattern: '/databases/queries', kind: 'screen', role: 'viewer' },
  // DB-ANALYSIS (ADR-0011 C-326): changes, analysis and recommendations of every database in scope.
  { pattern: '/databases/events', kind: 'screen', role: 'viewer' },
  { pattern: '/databases/analysis', kind: 'screen', role: 'viewer' },
  { pattern: '/databases/recommendations', kind: 'screen', role: 'viewer' },
  { pattern: '/databases/:entityId', kind: 'screen', role: 'viewer' },
  // Database monitoring screens (ADR-0011 C-306): one normalized query and one activity sample of
  // a database (well-formed values that may not exist: the pages' not-found states).
  { pattern: '/databases/:entityId/queries/:signature', kind: 'screen', role: 'viewer' },
  { pattern: '/databases/:entityId/samples/:sampleId', kind: 'screen', role: 'viewer' },
  // The metrics explorer (C-295 (2)) and database monitoring (C-295 (4)).
  { pattern: '/metrics', kind: 'screen', role: 'viewer' },
  { pattern: '/admin/integrations', kind: 'screen', role: 'admin' },
  // Network devices (ADR-0011 C-307): the list, one device and one interface (well-formed entity
  // ids that may not exist: the pages' not-found states), traps, profiles and their administration.
  { pattern: '/network', kind: 'screen', role: 'viewer' },
  // The network area (ADR-0011 C-327): the device list, every device's interfaces, the merged
  // events and the performance analysis.
  { pattern: '/network/devices', kind: 'screen', role: 'viewer' },
  { pattern: '/network/interfaces', kind: 'screen', role: 'viewer' },
  { pattern: '/network/events', kind: 'screen', role: 'viewer' },
  { pattern: '/network/performance', kind: 'screen', role: 'viewer' },
  { pattern: '/network/devices/:entityId', kind: 'screen', role: 'viewer' },
  { pattern: '/network/interfaces/:entityId', kind: 'screen', role: 'viewer' },
  { pattern: '/network/traps', kind: 'screen', role: 'viewer' },
  { pattern: '/network/profiles', kind: 'screen', role: 'viewer' },
  { pattern: '/admin/network', kind: 'screen', role: 'admin' },
  // Topology map and facility views (ADR-0011 C-322): every visible device, a saved map, the sites
  // and rooms, one room and one rack (well-formed ids that may not exist: the not-found states).
  { pattern: '/network/topology', kind: 'screen', role: 'viewer' },
  { pattern: '/network/topology/:mapId', kind: 'screen', role: 'viewer' },
  { pattern: '/network/facility', kind: 'screen', role: 'viewer' },
  { pattern: '/network/facility/rooms/:roomId', kind: 'screen', role: 'viewer' },
  { pattern: '/network/facility/racks/:rackId', kind: 'screen', role: 'viewer' },
  // Hosts and Kafka (docs/27 §4, ADR-0011 C-335, C-336): the lists, one host, one cluster and one
  // consumer group (well-formed entity ids that may not exist: the not-found states).
  { pattern: '/hosts', kind: 'screen', role: 'viewer' },
  { pattern: '/hosts/:entityId', kind: 'screen', role: 'viewer' },
  { pattern: '/kafka', kind: 'screen', role: 'viewer' },
  { pattern: '/kafka/:entityId', kind: 'screen', role: 'viewer' },
  { pattern: '/kafka/:entityId/groups/:groupEntityId', kind: 'screen', role: 'viewer' },
  // AWS resources (docs/27 §3.1.8, ADR-0011 C-347): the list and one resource (a well-formed id
  // that may not exist: the not-found state).
  { pattern: '/aws/resources', kind: 'screen', role: 'viewer' },
  { pattern: '/aws/resources/:entityId', kind: 'screen', role: 'viewer' },
];

/** Fills the route parameters with ids of the seed manifest (64-bit ids stay strings). */
export function routePath(pattern: string, seed: SeedManifest): string {
  const primary = seed.apps.find((a) => a.app_id === seed.primary_app_id);
  const tx = seed.tx.captured_sql_stack;
  const values: Record<string, string> = {
    appId: String(seed.primary_app_id),
    txId: tx.tx_id,
    traceId: seed.tx.trace_root_two_apps.trace_id,
    instanceId: String(primary?.instances[0]?.instance_id ?? 1),
    // Placeholder screens do not look the ids up; any well-formed id opens them.
    serviceId: '1',
    sqlId: '1',
    hostId: '1',
    groupId: '1',
    // The alert rule editor (WO-38) loads its rule: the seed rule (e2e/stack/seed/alerts.ts).
    ruleId: seed.alert?.rule_id ?? '1',
    // A well-formed report id that does not exist: the report page's not-found state.
    reportId: '5b0a0000-0000-4000-8000-000000000000',
    // A well-formed SLO id that does not exist: the SLO page's not-found state.
    sloId: '999999999',
    // A well-formed incident id that does not exist: the incident page's not-found state.
    incidentId: '5e0a0000-0000-4000-8000-000000000000',
    // A well-formed entity id (unsigned 64-bit decimal) that does not exist: not found.
    entityId: '18446744073709551615',
    groupEntityId: '18446744073709551614',
    // A well-formed query signature and session sample id (C-306) that do not exist.
    signature: '1',
    sampleId: '1',
    // Well-formed saved map, room and rack ids (C-322) that do not exist: the not-found states.
    mapId: '7a0a0000-0000-4000-8000-000000000000',
    roomId: '7b0a0000-0000-4000-8000-000000000000',
    rackId: '7c0a0000-0000-4000-8000-000000000000',
  };
  return pattern.replace(/:([A-Za-z]+)/g, (_, name: string) => values[name] ?? '1');
}
