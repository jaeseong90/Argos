// SPDX-License-Identifier: Apache-2.0
//
// Which screen catalogs a route renders (ADR-0010 C-209). The route tree loads them together with
// the route's component (routeTree.tsx), so no screen renders before its texts are there: no
// suspended render, no key or placeholder flash. routeNamespaces.test.ts walks each route's module
// graph and fails when a module uses a lazy namespace this table does not list for the route.
import type { i18n } from 'i18next';
import { getI18n } from 'react-i18next';

import type { LazyNamespace } from './resources';

/**
 * Route id (screens.ts id, or the id of a route outside the screen table) to the lazy namespaces
 * its module graph uses. Routes not listed use bundled namespaces only.
 */
export const ROUTE_NAMESPACES: Readonly<Record<string, readonly LazyNamespace[]>> = {
  // The live console (ADR-0011 C-329): its own texts, the overview's firing panel and recent
  // events, the active bands, list and row actions (stack and dump commands), and the XLog panel.
  live: ['live', 'overview', 'active', 'commands', 'xlog'],
  overview: ['overview'],
  // User-defined dashboards (ADR-0010 C-266): the list, and a dashboard whose XLog and active
  // widgets draw with the XLog canvas and the active bars (their texts are in xlog and active).
  dashboards: ['dashboards'],
  // The metric query widget (ADR-0011 C-295 (2)) uses the metrics texts.
  'custom-dashboard': ['dashboards', 'xlog', 'active', 'metrics', 'topology'],
  // The wall display rotation (docs/25 §4.2) draws the same widgets.
  'dashboards-tv': ['dashboards', 'xlog', 'active', 'metrics', 'topology'],
  // The XLog panel of the dashboard (docs/15 §9.13) draws with the XLog canvas and its texts.
  // The SLO line of the dashboard (ADR-0010 C-285 (9)) uses the SLO texts.
  // The Related panel (ADR-0011 C-295 (1)) uses the entity texts.
  dashboard: ['dashboard', 'xlog', 'slos', 'entities'],
  xlog: ['xlog'],
  // The Logs tab of the transaction detail (ADR-0010 C-280).
  transaction: ['tx', 'logs'],
  // The trace model labels spans with the transaction detail's step names.
  trace: ['trace', 'tx', 'logs'],
  // Transaction explorer (ADR-0010 C-265 (2)).
  explore: ['explore'],
  // Collected application log lines (ADR-0010 C-280), and the lines of every application and host
  // (ADR-0011 C-340).
  logs: ['logs'],
  'global-logs': ['logs'],
  // Statistics screens (WO-36).
  services: ['stats'],
  service: ['stats'],
  sql: ['stats'],
  'sql-detail': ['stats'],
  external: ['stats'],
  'external-detail': ['stats'],
  errors: ['stats'],
  // The representative stack reuses the transaction detail's FrameList (its texts are in tx).
  'error-detail': ['stats', 'tx'],
  // Period comparison (C-266, F-U12).
  compare: ['compare'],
  // Reports (C-275, F-S12): the list with its schedules, and one report.
  reports: ['reports'],
  report: ['reports'],
  // Active transactions (WO-35); the stack and dump actions use the command texts (WO-37).
  active: ['active', 'commands'],
  // Instance list and detail (WO-37).
  instances: ['instance'],
  // The commands, environment dump and thread dump parts use the command texts (lane C).
  instance: ['instance', 'commands', 'entities'],
  // Application map (C-266, F-U11): the application's map and the map of an environment.
  map: ['map'],
  'global-map': ['map'],
  // Alert screens (WO-38); the history rows and the pinned alert declare incidents (C-285 (8)).
  alerts: ['alerts', 'incidents'],
  'alert-rules': ['alerts', 'slos'],
  // Incidents (ADR-0010 C-285 (8)): the list and one incident (its dialogs reuse the alert dialog).
  incidents: ['incidents'],
  incident: ['incidents'],
  // The SLO picker of an slo target (ADR-0010 C-285 (9)) uses the SLO texts.
  'alert-rule-new': ['alerts', 'slos'],
  'alert-rule': ['alerts', 'slos'],
  // SLOs (ADR-0010 C-285 (9)): the list and one SLO.
  slos: ['slos'],
  slo: ['slos'],
  // Notification policies and inhibition rules (ADR-0010 C-274).
  'alert-routing': ['alerts'],
  'alert-channels': ['alerts'],
  // Maintenance windows (ADR-0010 C-285 (2)).
  'alert-maintenance': ['alerts'],
  // Administration screens (WO-39).
  'admin-apps': ['admin'],
  'admin-pending': ['admin'],
  'admin-instances': ['admin'],
  // Database monitoring targets (ADR-0011 C-295 (4)); the confirmation dialog uses admin texts.
  // The registration form's setup SQL step (ADR-0011 C-306) uses the database monitoring texts.
  // The AWS, Kafka and host agent tabs (ADR-0011 C-333~C-336) use the infrastructure texts.
  'admin-integrations': ['admin', 'dbm', 'integrations', 'infra'],
  'admin-tokens': ['admin'],
  'admin-users': ['admin'],
  // The team databases tab (ADR-0011 C-295 (1)) uses the entity texts.
  'admin-teams': ['admin', 'alerts', 'entities', 'infra'],
  licenses: ['admin'],
  about: ['admin'],
  'admin-config': ['admin'],
  'admin-audit': ['admin'],
  'admin-privacy': ['admin'],
  // The Databases area (ADR-0011 C-295 (5)): the database list and one database.
  // The list's monitoring columns (ADR-0011 C-306) use the database monitoring texts.
  databases: ['databases', 'dbm'],
  // One database: the monitoring tabs (ADR-0011 C-306) use the integration reasons and the metric
  // charts; the query and the sample pages only the database monitoring texts.
  database: ['databases', 'dbm', 'integrations', 'metrics'],
  'database-query': ['dbm'],
  'database-sample': ['dbm'],
  // DB-FLEET (docs/26 §2.1.2, §2.1.3, ADR-0011 C-326): live sessions and queries of every database
  // in scope (engine names from the entity texts).
  'databases-live': ['databases', 'dbm'],
  'databases-queries': ['databases', 'dbm'],
  // DB-ANALYSIS (docs/26 §2.1.4 to §2.1.6, ADR-0011 C-326): changes and events, analysis and
  // comparison, recommendations of every database in scope (engine names from the entity texts).
  'databases-events': ['databases', 'dbm'],
  'databases-analysis': ['databases', 'dbm'],
  'databases-recommendations': ['databases', 'dbm'],
  // The metrics explorer (ADR-0011 C-295 (2)).
  metrics: ['metrics'],
  // Network devices (ADR-0011 C-307): the list, one device (its metrics tab is the metrics
  // explorer's result view), one interface, traps and profiles; the administration page's
  // confirmation dialogs use the admin texts.
  network: ['network', 'topology'],
  'network-devices': ['network'],
  'network-interfaces': ['network'],
  'network-events': ['network'],
  'network-performance': ['network'],
  'network-device': ['network', 'metrics', 'topology'],
  'network-interface': ['network'],
  'network-traps': ['network'],
  'network-profiles': ['network'],
  'admin-network': ['admin', 'network'],
  // Topology map and facility views (ADR-0011 C-322): tabs of the Network screen.
  'network-topology': ['topology', 'network'],
  'network-topology-map': ['topology', 'network'],
  'network-facility': ['topology', 'network'],
  'network-facility-room': ['topology', 'network'],
  'network-facility-rack': ['topology', 'network'],
  // Hosts and Kafka (docs/27 §4, ADR-0011 C-333~C-337).
  hosts: ['infra'],
  host: ['infra'],
  kafka: ['infra'],
  'kafka-cluster': ['infra'],
  'kafka-group': ['infra'],
  // AWS resources (ADR-0011 C-347) use the infrastructure texts.
  'aws-resources': ['infra'],
  'aws-resource': ['infra'],
  // Global search (WO-39 lane B).
  search: ['search'],
  // /tx/:txId deep-link alias (routeTree.tsx), before it redirects to the transaction screen.
  'tx-alias': ['tx'],
  // WO-04 PoC page, outside production builds (ADR-0010 C-203).
  'xlog-poc': ['xlog'],
};

/** The lazy namespaces of a route (empty when it uses bundled ones only). */
export function routeNamespaces(routeId: string): readonly LazyNamespace[] {
  return Object.prototype.hasOwnProperty.call(ROUTE_NAMESPACES, routeId)
    ? (ROUTE_NAMESPACES[routeId] ?? [])
    : [];
}

/**
 * Loads the lazy namespaces of a route in the current language and the English fallback. Never
 * rejects: a catalog that cannot be loaded leaves the English one (or, failing that, the key) in
 * use rather than failing the route.
 */
export async function loadRouteNamespaces(routeId: string, instance?: i18n): Promise<void> {
  const namespaces = routeNamespaces(routeId);
  if (namespaces.length === 0) {
    return;
  }
  // Default: the instance registered with react-i18next (main.tsx creates it before the router).
  await (instance ?? getI18n()).loadNamespaces([...namespaces]);
}
