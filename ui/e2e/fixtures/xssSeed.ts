// SPDX-License-Identifier: Apache-2.0
//
// The XSS seed sweep of WO-46 (T-SEC-62, docs/06 SEC-62, docs/16 §9.4~9.5, docs/18 §4.3 and §13):
// the pure parts of e2e/specs/xss-seed.spec.ts, kept apart so that the tooling tests
// (xssSeed.test.ts) check them without a stack.
//
// - XSS_LOCATIONS: every place docs/18 §4.3 and docs/16 §9.4 put an XSS payload into collected
//   data, with what the stack stores of it (verbatim, or not at all by design) and where the spec
//   finds it in the API.
// - XSS_ROUTE_PLAN: one entry per shell route of e2e/specs/routes.ts with what the sweep does there
//   (once, or for every swept application; the tabs it opens). A route added to routes.ts without
//   an entry here fails xssSeed.test.ts and the spec's coverage test (routes.test.ts style).
// - The seed apps of the sweep (e2e/fixtures/xssApps.ts): shop-boot3 with every capture that keeps
//   a payload (X-Seed header, user id plain from X-User-Id, query string full, bind parameters full,
//   every profile kept), the XSS seed endpoints called once (smoke runner --only seed.xss.), and
//   shop-batch for the batch job name (--catalog batch --only seed.xss.batch.).

/** Marker of every XSS seed payload: running one sets window.__xss (docs/16 §9.4). */
export const XSS_MARKER = '__xss';

/**
 * Elements or attributes that exist only when collected text was parsed as markup: event handler
 * attributes, frames with srcdoc, javascript: links. The application itself never renders any of
 * them (its scripts carry the CSP nonce and React attaches handlers as properties).
 */
export const INJECTED_SELECTOR = [
  '[onerror]',
  '[onload]',
  '[onclick]',
  '[onmouseover]',
  'iframe',
  'object',
  'embed',
  'a[href^="javascript:" i]',
  'script:not([nonce])',
].join(', ');

/** How the stack keeps a payload of a location. */
export type Stored =
  /** The API answers the payload (percent-encoded in a URL) and a screen shows it as text. */
  | 'verbatim'
  /**
   * The payload never reaches the API by design: SQL text is normalized (the literal becomes `?`)
   * and bind values of a full-mode instance are not part of the transaction detail here. The spec
   * checks that the stored SQL holds no payload instead (SEC-35 normalization).
   */
  | 'normalized';

export interface XssLocation {
  /** Stable id (test titles, annotations). */
  readonly id: string;
  /** The design clause that names the location. */
  readonly clause: string;
  /** The seed catalog entries that plant it (sample-apps/common ShopCatalog / BatchCatalog). */
  readonly seed: string;
  readonly stored: Stored;
  /** Where the spec reads it from the API. */
  readonly source: string;
}

/** Every XSS location of docs/18 §4.3 and docs/16 §9.4 (the union, ADR-0004 C-45). */
export const XSS_LOCATIONS: readonly XssLocation[] = [
  {
    id: 'service_path',
    clause: '18 §4.3 service path segment /seed/xss/<payload>; 16 §9.4 service path',
    seed: 'seed.xss.path.N',
    stored: 'verbatim',
    source: 'transaction detail url (GET /seed/xss/**)',
  },
  {
    id: 'query_string',
    clause: '18 §4.3 query string (whitelist or full mode)',
    seed: 'seed.xss.query.N',
    stored: 'verbatim',
    source: 'transaction detail url (GET /seed/xss-query, capture.query-string=full)',
  },
  {
    id: 'header',
    clause: '18 §4.3 header value; 16 §9.4 request header X-Seed',
    seed: 'seed.xss.header.N',
    stored: 'verbatim',
    source: 'transaction detail headers.x-seed (capture.http-headers=X-Seed)',
  },
  {
    id: 'user_id',
    clause: '18 §4.3 user id; 16 §9.4 user_id header',
    seed: 'seed.xss.user.N',
    stored: 'verbatim',
    source: 'transaction detail user_id (capture.user-id.mode=plain, header:X-User-Id)',
  },
  {
    id: 'sql',
    clause: '18 §4.3 SQL literal and bind; 16 §9.4 SQL literal',
    seed: 'seed.xss.sql.N',
    stored: 'normalized',
    source: 'SQL steps and SQL statistics of GET /seed/xss-sql (normalized text only)',
  },
  {
    id: 'exception_message',
    clause: '18 §4.3 exception message; 16 §9.4 exception message',
    seed: 'seed.xss.error.N',
    stored: 'verbatim',
    source: 'error group message_pattern (GET /apps/{appId}/errors/groups)',
  },
  {
    id: 'thread_name',
    clause: '18 §4.3 thread name; 16 §9.4 Thread.currentThread().setName',
    seed: 'command feed thread dump (e2e/fixtures/commandFeed.ts xss_thread)',
    stored: 'verbatim',
    source: 'thread dump result threads[].name (GET /commands/{id}/result)',
  },
  {
    id: 'external_path',
    clause: '18 §4.3 external call path (ext-stub)',
    seed: 'seed.xss.ext.N',
    stored: 'verbatim',
    source: 'transaction detail external step url (GET /seed/xss-ext, profile kept)',
  },
  {
    id: 'batch_job_name',
    clause: '18 §4.3 batch job name',
    seed: 'seed.xss.batch.N (shop-batch)',
    stored: 'verbatim',
    source: 'transaction detail step name of POST /seed/xss-batch (profile kept)',
  },
  {
    id: 'deploy_event_title',
    clause: '16 §9.4 deploy event title',
    seed: 'e2e/stack/seed/traffic.ts SEED_EVENT_XSS_TITLE',
    stored: 'verbatim',
    source: 'GET /apps/{primary}/events title',
  },
];

/** Where the sweep visits a route: once, or for every swept application (primary, traffic, xss). */
export type RouteScope = 'once' | 'per-app';

export interface RouteVisitPlan {
  readonly scope: RouteScope;
  /** Tabs opened one after the other with ?tab=<name> (none: the route alone). */
  readonly tabs?: readonly string[];
}

/** The transaction detail tabs (src/features/transaction, docs/15 §8). */
export const TRANSACTION_TABS = ['timeline', 'tree', 'sql', 'ext', 'error', 'stack', 'headers'];

/** The instance detail tabs (src/features/instances/InstanceTabs.tsx INSTANCE_TABS). */
export const INSTANCE_TABS = ['metrics', 'env', 'commands', 'dumps', 'profiling', 'crashes'];

/** The database tabs (src/state/urlState.ts DATABASE_TABS, ADR-0011 C-306, C-323, C-326). */
export const DATABASE_TABS = [
  'overview',
  'sessions',
  'queries',
  'waits',
  'plan-changes',
  'samples',
  'callers',
  'metrics',
  'events',
  'settings',
  'recommendations',
  'collection',
];

/** What the sweep does on every shell route (e2e/specs/routes.ts SHELL_ROUTES). */
export const XSS_ROUTE_PLAN: Readonly<Record<string, RouteVisitPlan>> = {
  '/login': { scope: 'once' },
  '/setup': { scope: 'once' },
  '/account': { scope: 'once' },
  // The live console (C-329): the default choice is the busiest visible applications, so the swept
  // applications' names show in the status strip, the equalizer and the instance names.
  '/live': { scope: 'once' },
  '/overview': { scope: 'once' },
  '/alerts': { scope: 'once' },
  '/alerts/rules': { scope: 'once' },
  '/alerts/rules/new': { scope: 'once' },
  '/alerts/rules/:ruleId': { scope: 'once' },
  '/alerts/routing': { scope: 'once' },
  '/alerts/channels': { scope: 'once' },
  // Outage preparedness (ADR-0010 C-285): maintenance windows, incidents and SLOs. The sweep makes
  // one incident (title, impact and a note) and one SLO (name and description) with the payload.
  '/alerts/maintenance': { scope: 'once' },
  '/incidents': { scope: 'once' },
  '/incidents/:incidentId': { scope: 'once' },
  '/slos': { scope: 'once' },
  '/slos/:sloId': { scope: 'once' },
  '/admin/apps': { scope: 'once' },
  '/admin/pending': { scope: 'once' },
  '/admin/instances': { scope: 'once' },
  '/admin/tokens': { scope: 'once' },
  '/admin/config': { scope: 'once' },
  '/admin/users': { scope: 'once' },
  '/admin/teams': { scope: 'once' },
  '/admin/audit': { scope: 'once' },
  '/admin/privacy': { scope: 'once' },
  '/admin/licenses': { scope: 'once' },
  '/admin/about': { scope: 'once' },
  '/search': { scope: 'once' },
  '/traces/:traceId': { scope: 'once' },
  '/apps/:appId/dashboard': { scope: 'per-app' },
  '/apps/:appId/xlog': { scope: 'per-app' },
  '/apps/:appId/transactions/:txId': { scope: 'per-app', tabs: TRANSACTION_TABS },
  '/apps/:appId/active': { scope: 'per-app' },
  '/apps/:appId/stats/services': { scope: 'per-app' },
  '/apps/:appId/stats/services/:serviceId': { scope: 'per-app' },
  '/apps/:appId/stats/sql': { scope: 'per-app' },
  '/apps/:appId/stats/sql/:sqlId': { scope: 'per-app' },
  '/apps/:appId/stats/external': { scope: 'per-app' },
  '/apps/:appId/stats/external/:hostId': { scope: 'per-app' },
  '/apps/:appId/stats/errors': { scope: 'per-app' },
  '/apps/:appId/stats/errors/:groupId': { scope: 'per-app' },
  '/apps/:appId/instances': { scope: 'per-app' },
  '/apps/:appId/instances/:instanceId': { scope: 'per-app', tabs: INSTANCE_TABS },
  '/apps/:appId/map': { scope: 'per-app' },
  // The map of an environment (C-266, F-U11): every application of the swept environments.
  '/map': { scope: 'once' },
  // User-defined dashboards (C-266): the list, and a dashboard id that may not exist (the page's
  // not-found state); the collected names reach them through the widgets of a saved dashboard.
  '/dashboards': { scope: 'once' },
  '/dashboards/:dashboardId': { scope: 'once' },
  // The wall display (C-322) of the payload dashboard: its title and widgets as text.
  '/dashboards/tv': { scope: 'once' },
  // Transaction explorer (C-265) and period comparison (C-266) show collected names per app.
  '/apps/:appId/explore': { scope: 'per-app' },
  '/apps/:appId/compare': { scope: 'per-app' },
  // Reports (C-275): the list and its schedules tab, and a report of the first swept application
  // (its application, service, SQL, error and host names are collected strings).
  '/reports': { scope: 'once', tabs: ['reports', 'schedules'] },
  '/reports/:reportId': { scope: 'once' },
  // Logs (C-280): every swept application (messages, logger and thread names are collected
  // strings; log collection is off by default, so a sweep without log lines checks the empty state).
  '/apps/:appId/logs': { scope: 'per-app' },
  // The logs of every application and host (ADR-0011 C-340): the swept applications' lines with
  // their sources, hosts and files (collected strings) in one list, and the source and host choices.
  '/logs': { scope: 'once' },
  // The Databases area (ADR-0011 C-295 (5)): the database list (names and addresses of the
  // discovered databases are collected strings) and the first database the administrator sees, or
  // the not-found state when there is none.
  '/databases': { scope: 'once' },
  // The database area (ADR-0011 C-326, SEC-134): live sessions (users, application and client
  // names, statements and wait events of every database), the queries across databases (query
  // texts), the changes stream (event details, setting names and values, alert rule names), the
  // analysis day view (top query texts) and the stored recommendations (database names, evidence).
  '/databases/live': { scope: 'once' },
  '/databases/queries': { scope: 'once' },
  '/databases/events': { scope: 'once' },
  '/databases/analysis': { scope: 'once' },
  '/databases/recommendations': { scope: 'once' },
  // Database monitoring (ADR-0011 C-306): every tab of that database (query texts, users,
  // application and client names, wait events, setting values and plan nodes are collected
  // strings), its busiest query and a session sample of its activity, or the not-found states.
  '/databases/:entityId': { scope: 'once', tabs: DATABASE_TABS },
  '/databases/:entityId/queries/:signature': { scope: 'once' },
  '/databases/:entityId/samples/:sampleId': { scope: 'once' },
  // The metrics explorer (C-295 (2)) and database monitoring (C-295 (4)).
  '/metrics': { scope: 'once' },
  // The integrations (C-295 (4)) with the tabs of docs/27 §4.6 (ADR-0011 C-333~C-336): AWS account,
  // Kafka cluster and host token names.
  '/admin/integrations': { scope: 'once', tabs: ['databases', 'aws', 'kafka', 'hosts'] },
  // Network devices (ADR-0011 C-307, T-SEC-120a): the list, one device and one interface (the
  // not-found states until the stack seeds SNMP devices with the payload in their strings), the
  // traps, the profiles and every tab of the administration (credential, range and device names).
  '/network': { scope: 'once' },
  // The network area (ADR-0011 C-327, SEC-135): the overview (problem lists and the problem map
  // name devices and interfaces), the device list, the interfaces of every device, the merged
  // event stream (trap varbinds, alert rule names) and both performance tabs (rankings name
  // devices and interfaces).
  '/network/devices': { scope: 'once' },
  '/network/interfaces': { scope: 'once' },
  '/network/events': { scope: 'once' },
  '/network/performance': { scope: 'once', tabs: ['top', 'capacity'] },
  '/network/devices/:entityId': { scope: 'once' },
  '/network/interfaces/:entityId': { scope: 'once' },
  '/network/traps': { scope: 'once' },
  '/network/profiles': { scope: 'once' },
  '/admin/network': {
    scope: 'once',
    tabs: ['devices', 'credentials', 'discovery', 'traps', 'rules'],
  },
  // Topology and facility views (ADR-0011 C-322, SEC-131): the map of every visible device (the
  // payload sysName and LLDP neighbour names of the xss SNMP device), a saved map, and a site, room,
  // rack and mounted item made by the sweep with the payload in their names, labels and notes.
  '/network/topology': { scope: 'once' },
  '/network/topology/:mapId': { scope: 'once' },
  '/network/facility': { scope: 'once' },
  '/network/facility/rooms/:roomId': { scope: 'once' },
  '/network/facility/racks/:rackId': { scope: 'once' },
  // Hosts and Kafka (docs/27 §4, ADR-0011 C-335, C-336, SEC-140~144): host names, tags, mount
  // points and process names; cluster, broker, topic and consumer group names. One host, cluster
  // and group: the not-found states until the stack seeds host agents and Kafka.
  '/hosts': { scope: 'once' },
  '/hosts/:entityId': { scope: 'once' },
  '/kafka': { scope: 'once' },
  '/kafka/:entityId': { scope: 'once' },
  '/kafka/:entityId/groups/:groupEntityId': { scope: 'once' },
  // AWS resources (ADR-0011 C-347, SEC-141): names, namespaces, dimensions, tags and labels. The
  // empty and not-found states until the stack seeds an AWS account.
  '/aws/resources': { scope: 'once' },
  '/aws/resources/:entityId': { scope: 'once' },
};

/** Route patterns of `routes` that the plan does not cover, and plan entries of no route. */
export function planCoverage(
  routes: readonly string[],
  plan: Readonly<Record<string, RouteVisitPlan>> = XSS_ROUTE_PLAN,
): { readonly unplanned: string[]; readonly stale: string[] } {
  const planned = new Set(Object.keys(plan));
  const known = new Set(routes);
  return {
    unplanned: routes.filter((r) => !planned.has(r)).sort(),
    stale: [...planned].filter((p) => !known.has(p)).sort(),
  };
}

/** Values of the route parameters of one swept application (64-bit ids stay strings). */
export interface RouteParams {
  readonly appId: number;
  readonly txId: string;
  /** The ts hint of the transaction (ISO-8601). */
  readonly txTs: string;
  readonly instanceId: number;
  readonly serviceId: string;
  readonly sqlId: string;
  readonly hostId: string;
  readonly groupId: string;
  readonly traceId: string;
  readonly traceTs: string;
  readonly ruleId: string;
  /** A user-defined dashboard whose title, description and note carry a payload (C-266). */
  readonly dashboardId: string;
  /** A report of the application made for the sweep (C-275). */
  readonly reportId: string;
  /** An incident whose title, impact and note carry a payload (C-285 (8)). */
  readonly incidentId: string;
  /** An SLO of the primary application whose name and description carry a payload (C-285 (9)). */
  readonly sloId: string;
  /** The first database entity the administrator sees, or a well-formed id of none (C-295 (5)). */
  readonly entityId: string;
  /** The busiest query signature of that database, or a well-formed one of none (C-306). */
  readonly signature: string;
  /** A session of that database's current activity, or a well-formed id of none (C-306). */
  readonly sampleId: string;
  /** A saved topology map whose name carries a payload (C-322). */
  readonly mapId: string;
  /** A room and a rack of a site made by the sweep, names, labels and notes with a payload. */
  readonly roomId: string;
  readonly rackId: string;
  /**
   * A Kafka consumer group of the cluster `entityId` (C-335); the sweep seeds no Kafka, so by
   * default a well-formed id of none (the group page's not-found state).
   */
  readonly groupEntityId?: string;
  /** The absolute range of the application's data. */
  readonly from: string;
  readonly to: string;
}

/**
 * The URL the sweep opens for `pattern` (and `tab`): the parameters filled, the application's
 * range on app routes, the ts hint on the transaction and trace routes.
 */
export function sweepPath(pattern: string, p: RouteParams, tab?: string): string {
  const values: Record<string, string> = {
    appId: String(p.appId),
    txId: p.txId,
    instanceId: String(p.instanceId),
    serviceId: p.serviceId,
    sqlId: p.sqlId,
    hostId: p.hostId,
    groupId: p.groupId,
    traceId: p.traceId,
    ruleId: p.ruleId,
    dashboardId: p.dashboardId,
    reportId: p.reportId,
    incidentId: p.incidentId,
    sloId: p.sloId,
    entityId: p.entityId,
    signature: p.signature,
    sampleId: p.sampleId,
    mapId: p.mapId,
    roomId: p.roomId,
    rackId: p.rackId,
    groupEntityId: p.groupEntityId ?? '18446744073709551614',
  };
  const path = pattern.replace(/:([A-Za-z]+)/g, (_, name: string) => {
    const value = values[name];
    if (value === undefined || value === '') {
      throw new Error(`no value for route parameter :${name} of ${pattern}`);
    }
    return encodeURIComponent(value);
  });
  const query = new URLSearchParams();
  if (pattern.startsWith('/apps/:appId/')) {
    query.set('from', p.from);
    query.set('to', p.to);
  }
  if (pattern === '/apps/:appId/transactions/:txId') {
    query.set('ts', p.txTs);
  }
  if (pattern === '/traces/:traceId') {
    query.set('ts', p.traceTs);
  }
  if (tab !== undefined) {
    query.set('tab', tab);
  }
  const text = query.toString();
  return text === '' ? path : `${path}?${text}`;
}

/** One string of an API answer with an XSS payload and its JSON path. */
export interface PayloadHit {
  readonly path: string;
  readonly value: string;
}

/** Every string of `value` (any JSON) that holds the XSS marker, with its path. */
export function payloadStrings(value: unknown, path = '$'): PayloadHit[] {
  if (typeof value === 'string') {
    return value.includes(XSS_MARKER) ? [{ path, value }] : [];
  }
  if (Array.isArray(value)) {
    return value.flatMap((item, i) => payloadStrings(item, `${path}[${String(i)}]`));
  }
  if (value !== null && typeof value === 'object') {
    return Object.entries(value as Record<string, unknown>).flatMap(([key, item]) =>
      payloadStrings(item, `${path}.${key}`),
    );
  }
  return [];
}

/**
 * JVM system properties of the sweep's shop-boot3 (agent keys of docs/agent-config.md): every
 * capture that keeps an XSS payload of a seed request, and every profile kept (slow threshold 0) so
 * that the external call and batch steps are in the transaction details.
 */
export function xssShopJvmArgs(): string[] {
  return [
    '-Dargos.capture.http-headers=X-Seed',
    '-Dargos.capture.user-id.mode=plain',
    '-Dargos.capture.user-id.source=header:X-User-Id',
    '-Dargos.capture.query-string=full',
    '-Dargos.capture.sql-parameters=full',
    '-Dargos.sampling.profile.slow-threshold-ms=0',
  ];
}

/** Arguments of the smoke runner (sample-apps/smoke) for the XSS seeds of one catalog. */
export function xssSmokeArgs(
  smokeJar: string,
  catalog: 'shop' | 'batch',
  url: string,
  reportDir: string,
): string[] {
  return [
    '-jar',
    smokeJar,
    '--app',
    `xss-seed-${catalog}`,
    '--variant',
    'xss-seed',
    '--kind',
    'url',
    '--url',
    url,
    '--catalog',
    catalog,
    '--only',
    catalog === 'shop' ? 'seed.xss.' : 'seed.xss.batch.',
    '--repeat',
    '1',
    '--report-dir',
    reportDir,
  ];
}
