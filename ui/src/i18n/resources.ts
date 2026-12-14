// SPDX-License-Identifier: Apache-2.0
import type enActive from '../locales/en/active.json';
import type enAdmin from '../locales/en/admin.json';
import type enAlerts from '../locales/en/alerts.json';
import enAuth from '../locales/en/auth.json';
import type enCommands from '../locales/en/commands.json';
import enCommon from '../locales/en/common.json';
import type enCompare from '../locales/en/compare.json';
import type enDashboard from '../locales/en/dashboard.json';
import type enDashboards from '../locales/en/dashboards.json';
import type enDatabases from '../locales/en/databases.json';
import type enDbm from '../locales/en/dbm.json';
import type enEntities from '../locales/en/entities.json';
import type enExplore from '../locales/en/explore.json';
import type enIncidents from '../locales/en/incidents.json';
import type enInfra from '../locales/en/infra.json';
import type enInstance from '../locales/en/instance.json';
import type enIntegrations from '../locales/en/integrations.json';
import type enLive from '../locales/en/live.json';
import type enLogs from '../locales/en/logs.json';
import type enMap from '../locales/en/map.json';
import type enMetrics from '../locales/en/metrics.json';
import type enNetwork from '../locales/en/network.json';
import type enOverview from '../locales/en/overview.json';
import type enReports from '../locales/en/reports.json';
import type enSearch from '../locales/en/search.json';
import enShell from '../locales/en/shell.json';
import type enSlos from '../locales/en/slos.json';
import type enStats from '../locales/en/stats.json';
import type enTopology from '../locales/en/topology.json';
import type enTrace from '../locales/en/trace.json';
import type enTx from '../locales/en/tx.json';
import type enXlog from '../locales/en/xlog.json';
import koAuth from '../locales/ko/auth.json';
import koCommon from '../locales/ko/common.json';
import koShell from '../locales/ko/shell.json';

/** Namespace used when a key has no `<ns>:` prefix (docs/15 §12). */
export const defaultNS = 'common';

/** UI languages. English is the source language; Korean is a translation (O-A05). */
export const supportedLanguages = ['en', 'ko'] as const;

export type SupportedLanguage = (typeof supportedLanguages)[number];

/**
 * Catalogs bundled with the entry chunk: the namespaces of the shell, the login and the setup
 * pages, which every route renders (ADR-0010 C-209). The UI never loads translations from another
 * origin (O-P03).
 */
export const bundledResources = {
  en: {
    common: enCommon,
    shell: enShell,
    auth: enAuth,
  },
  ko: {
    common: koCommon,
    shell: koShell,
    auth: koAuth,
  },
} as const;

/** Namespaces of the bundled catalogs. */
export type BundledNamespace = keyof (typeof bundledResources)['en'];

export const bundledNamespaces = Object.keys(bundledResources.en) as BundledNamespace[];

/**
 * English source catalogs of the screen namespaces (types only: the catalogs themselves are
 * same-origin chunks that lazyBackend.ts loads with the screen, ADR-0010 C-209).
 */
interface LazyCatalogs {
  xlog: typeof enXlog;
  tx: typeof enTx;
  trace: typeof enTrace;
  dashboard: typeof enDashboard;
  dashboards: typeof enDashboards;
  overview: typeof enOverview;
  stats: typeof enStats;
  active: typeof enActive;
  alerts: typeof enAlerts;
  instance: typeof enInstance;
  map: typeof enMap;
  commands: typeof enCommands;
  admin: typeof enAdmin;
  search: typeof enSearch;
  explore: typeof enExplore;
  compare: typeof enCompare;
  reports: typeof enReports;
  logs: typeof enLogs;
  slos: typeof enSlos;
  incidents: typeof enIncidents;
  databases: typeof enDatabases;
  dbm: typeof enDbm;
  network: typeof enNetwork;
  entities: typeof enEntities;
  metrics: typeof enMetrics;
  integrations: typeof enIntegrations;
  topology: typeof enTopology;
  live: typeof enLive;
  infra: typeof enInfra;
}

/** Screen namespaces, loaded with the route that renders them (routeNamespaces.ts). */
export type LazyNamespace = keyof LazyCatalogs;

export const lazyNamespaces = [
  'xlog',
  'tx',
  'trace',
  'dashboard',
  'dashboards',
  'overview',
  'stats',
  'active',
  'alerts',
  'instance',
  'map',
  'commands',
  'admin',
  'search',
  'explore',
  'compare',
  'reports',
  'logs',
  'slos',
  'incidents',
  'databases',
  'dbm',
  'network',
  'entities',
  'metrics',
  'integrations',
  'topology',
  'live',
  'infra',
] as const satisfies readonly LazyNamespace[];

/** English source catalogs of every namespace: the typed keys of i18next.d.ts. */
export type Catalogs = (typeof bundledResources)['en'] & LazyCatalogs;

/** Every namespace (docs/15 §12). */
export const namespaces: readonly (keyof Catalogs)[] = [...bundledNamespaces, ...lazyNamespaces];
