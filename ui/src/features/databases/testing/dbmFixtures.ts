// SPDX-License-Identifier: Apache-2.0
//
// Database monitoring answers for the Databases area tests (docs/21 §8, ADR-0011 C-306), typed as
// the generated contract (docs/api/openapi.yaml → api/generated/schema.ts) so a contract change
// breaks these fixtures at compile time: the collection state of a database
// (GET /databases/{id}/monitoring), the overview, queries, query detail, activity, plans,
// blocking, waits, deadlocks, recommendations, procedures and install-SQL reads, the list summary
// and the APM links. Collected strings are Untrusted (untrusted()). Test-only module. Times are ISO
// strings around T0 (2026-12-08T09:00:00Z); ids are decimal strings.
import type { DbmWire } from '../../../api/dbm';
import { untrusted } from '../../../api/untrusted';

type Schemas = DbmWire;

export const T0_ISO = '2026-12-08T09:00:00.000Z';
export const T0 = Date.parse(T0_ISO);
const MIN = 60_000;

function iso(ms: number): string {
  return new Date(ms).toISOString();
}

/** GET /databases/{id}/monitoring: one instance with its collection items. */
export function monitoringView(
  entityId: string,
  options: {
    readonly vendor?: string;
    readonly variant?: string;
    readonly serverVersion?: string | null;
    readonly items?: readonly {
      readonly item: string;
      readonly status: 'ok' | 'warning' | 'critical' | 'unknown';
      readonly reason?: string | null;
    }[];
    readonly state?: Schemas['InstanceView']['state'];
  } = {},
): Schemas['MonitoringView'] {
  const items: Schemas['ItemView'][] = (
    options.items ?? [{ item: 'connection', status: 'ok' }]
  ).map((i) => ({
    item: i.item,
    status: i.status,
    reason: i.reason ?? null,
    last_run_at: iso(T0 - MIN),
    last_ok_at: i.status === 'ok' ? iso(T0 - MIN) : iso(T0 - 60 * MIN),
  }));
  const overall = items.some((i) => i.status === 'critical')
    ? 'critical'
    : items.some((i) => i.status === 'warning')
      ? 'warning'
      : 'ok';
  return {
    entity_id: entityId,
    monitored: true,
    overall,
    reason: null,
    last_check_at: iso(T0 - MIN),
    instances: [
      {
        entity_id: entityId,
        name: untrusted('orders-db'),
        role: 'instance',
        vendor: options.vendor ?? 'postgresql',
        variant: options.variant ?? 'self_hosted',
        enabled: true,
        state: options.state ?? 'connected',
        overall,
        reason: null,
        server_version: options.serverVersion === undefined ? '16.4' : options.serverVersion,
        last_check_at: iso(T0 - MIN),
        next_check_at: iso(T0 + MIN),
        items,
      },
    ],
  };
}

const BUCKETS = [0, 1, 2, 3].map((i) => iso(T0 - (3 - i) * 5 * MIN));

/** GET /databases/{id}/dbm/overview over four 5-minute steps. */
export function overviewAnswer(
  overrides: Partial<Schemas['DbmOverview']> = {},
): Schemas['DbmOverview'] {
  return {
    buckets: BUCKETS,
    step_seconds: 300,
    load_by_wait_group: {
      cpu: [0.5, 0.6, 0.7, 0.8],
      lock: [0, 0, 1.5, 2],
      io: [0.1, 0.1, 0.2, 0.1],
    },
    blocked_sessions: [0, 0, 2, 3],
    calls_per_second: [120, 130, 110, 90],
    avg_latency_ms: [2.5, 2.4, 9.8, 14.2],
    rows_per_second: [500, 510, 480, 400],
    errors_per_second: [0, 0, 0.2, 0.5],
    connections_used: [40, 42, 80, 95],
    connections_max: [100, 100, 100, 100],
    stats_truncated: false,
    totals: {
      calls: 135_000,
      calls_per_second: 112.5,
      avg_ms: 7.2,
      errors: 210,
      rows: 567_000,
      total_time_ms: 972_000,
    },
    ...overrides,
  };
}

/** One row of GET /databases/{id}/dbm/queries. */
export function queryRow(
  signature: string,
  text: string | null,
  overrides: Partial<Schemas['DbmQueryRow']> = {},
): Schemas['DbmQueryRow'] {
  return {
    signature,
    text: text === null ? null : untrusted(text),
    truncated: false,
    command: 'SELECT',
    procedure: null,
    database: untrusted('orders'),
    user: untrusted('app'),
    calls: 1200,
    total_time_ms: 36_000,
    avg_ms: 30,
    rows: 2400,
    errors: 0,
    share: 0.4,
    columns: { shared_blks_hit: 9000, shared_blks_read: 120 },
    services: 2,
    other: false,
    ...overrides,
  };
}

/** GET /databases/{id}/dbm/queries/{sig}. */
export function queryDetail(
  signature: string,
  text: string,
  overrides: Partial<Schemas['DbmQueryDetail']> = {},
): Schemas['DbmQueryDetail'] {
  return {
    signature,
    text: untrusted(text),
    truncated: false,
    command: 'SELECT',
    procedure: null,
    first_seen: iso(T0 - 7 * 24 * 60 * MIN),
    last_seen: iso(T0 - MIN),
    step_seconds: 300,
    totals: queryRow(signature, text),
    buckets: BUCKETS,
    series: {
      calls: [300, 300, 300, 300],
      avg_ms: [20, 25, 35, 40],
      total_time_ms: [6000, 7500, 10_500, 12_000],
      rows: [600, 600, 600, 600],
      errors: [0, 0, 0, 0],
      share: [0.3, 0.35, 0.45, 0.5],
      columns: { shared_blks_hit: [2000, 2200, 2400, 2400] },
    },
    breakdown: [
      {
        database: untrusted('orders'),
        user: untrusted('app'),
        calls: 1200,
        total_time_ms: 36_000,
        avg_ms: 30,
      },
    ],
    plans: [planSummary('501')],
    services: [{ app_id: 7, app_name: untrusted('shop'), sql_id: '-123' }],
    ...overrides,
  };
}

/** One plan of a query (DbmPlanSummary). */
export function planSummary(
  planSignature: string,
  overrides: Partial<Schemas['DbmPlanSummary']> = {},
): Schemas['DbmPlanSummary'] {
  return {
    plan_signature: planSignature,
    format: 'postgresql_json',
    total_cost: 120.5,
    estimated_rows: 10,
    samples: 30,
    first_seen: iso(T0 - 60 * MIN),
    last_seen: iso(T0 - MIN),
    relative_cost: 1,
    ...overrides,
  };
}

/** GET /databases/{id}/dbm/plans/{planSignature}: a PostgreSQL plan with its node rows. */
export function planAnswer(
  planSignature: string,
  signature: string,
  overrides: Partial<Schemas['DbmPlan']> = {},
): Schemas['DbmPlan'] {
  return {
    plan_signature: planSignature,
    signature,
    format: 'postgresql_json',
    plan: untrusted(
      JSON.stringify([
        {
          Plan: {
            'Node Type': 'Index Scan',
            'Relation Name': 'orders',
            'Index Name': 'orders_pkey',
            'Total Cost': 8.3,
            'Plan Rows': 1,
          },
        },
      ]),
    ),
    nodes: [
      {
        id: 0,
        parent_id: null,
        depth: 0,
        operation: untrusted('Index Scan'),
        object: untrusted('orders'),
        index: untrusted('orders_pkey'),
        detail: null,
        estimated_rows: 1,
        total_cost: 8.3,
      },
    ],
    total_cost: 8.3,
    estimated_rows: 1,
    last_seen: iso(T0 - MIN),
    ...overrides,
  };
}

/** A session of GET /databases/{id}/dbm/activity (strings are collected text). */
export function activitySession(
  id: string,
  overrides: Partial<Schemas['DbmSample']> = {},
): Schemas['DbmSample'] {
  return {
    ts: T0_ISO,
    session_id: untrusted(id),
    database: untrusted('orders'),
    user: untrusted('app'),
    application: untrusted('shop'),
    client_addr: untrusted('10.0.0.5'),
    state: 'active',
    background: false,
    wait_group: 'cpu',
    wait_event: untrusted(''),
    statement_elapsed_ms: 1500,
    transaction_elapsed_ms: 2000,
    state_elapsed_ms: 1500,
    blocked_by: [],
    blocking_count: 0,
    root_blocker: false,
    signature: '1001',
    text: untrusted('SELECT * FROM orders WHERE id = ?'),
    truncated: false,
    matched_app: { app_id: 7, app_name: untrusted('shop') },
    ...overrides,
  };
}

/** GET /databases/{id}/dbm/activity: a snapshot at `ts` with its sessions. */
export function activityAnswer(
  sessions: readonly Schemas['DbmSample'][],
  ts = T0_ISO,
): Schemas['DbmActivity'] {
  const blocked = sessions.filter((s) => s.blocked_by.length > 0);
  return {
    snapshot: {
      ts,
      sessions: sessions.length,
      active: sessions.filter((s) => s.state === 'active').length,
      blocked: blocked.length,
      idle_in_transaction: sessions.filter((s) => s.state === 'idle_in_transaction').length,
      truncated: false,
    },
    sessions: sessions.map((s) => ({ ...s, ts })),
    blocking_tree: [],
  };
}

/** GET /databases/{id}/dbm/activity/snapshots: the snapshot times of the range. */
export function snapshotsAnswer(times: readonly number[]): Schemas['DbmSnapshot'][] {
  return times.map((ts) => ({
    ts: iso(ts),
    sessions: 5,
    active: 3,
    blocked: 1,
    idle_in_transaction: 0,
    truncated: false,
  }));
}

/** GET /databases/{id}/dbm/blocking: one root blocker and one waiting query. */
export function blockingAnswer(
  overrides: Partial<Schemas['DbmBlocking']> = {},
): Schemas['DbmBlocking'] {
  return {
    buckets: BUCKETS,
    step_seconds: 300,
    blocked_sessions: [0, 0, 2, 3],
    blocking_duration_max_seconds: [0, 0, 12, 40],
    blocking_seconds: 52,
    blocked_executions: 5,
    root_blockers: [
      {
        session_id: untrusted('77'),
        user: untrusted('batch'),
        application: untrusted('nightly-job'),
        max_blocked: 3,
        max_duration_seconds: 40,
        samples: 4,
        first_seen: iso(T0 - 10 * MIN),
        last_seen: iso(T0 - MIN),
        active: true,
        signature: '2002',
        text: untrusted('UPDATE orders SET status = ? WHERE id = ?'),
      },
    ],
    waiting_queries: [
      {
        signature: '1001',
        text: untrusted('SELECT * FROM orders WHERE id = ?'),
        samples: 6,
        max_wait_seconds: 40,
      },
    ],
    ...overrides,
  };
}

/** GET /databases/{id}/dbm/waits: CPU and Lock load, the events and queries behind them. */
export function waitsAnswer(overrides: Partial<Schemas['DbmWaits']> = {}): Schemas['DbmWaits'] {
  return {
    buckets: BUCKETS,
    step_seconds: 300,
    groups: [
      { wait_group: 'cpu', load: 0.65, series: [0.5, 0.6, 0.7, 0.8] },
      { wait_group: 'lock', load: 0.9, series: [0, 0, 1.5, 2] },
    ],
    events: [
      { wait_group: 'lock', wait_event: untrusted('Lock:transactionid'), load: 0.9 },
      { wait_group: 'cpu', wait_event: untrusted(''), load: 0.65 },
    ],
    queries: [
      {
        signature: '1001',
        text: untrusted('SELECT * FROM orders WHERE id = ?'),
        load: 1.2,
        by_group: { cpu: 0.3, io: 0, lock: 0.9, commit_log: 0, network: 0, other: 0 },
      },
    ],
    ...overrides,
  };
}

/** One deadlock of GET /databases/{id}/dbm/deadlocks (and its detail). */
export function deadlockAnswer(
  id: string,
  overrides: Partial<Schemas['DbmDeadlock']> = {},
): Schemas['DbmDeadlock'] {
  return {
    deadlock_id: untrusted(id),
    ts: iso(T0 - 5 * MIN),
    victim_session: untrusted('61'),
    report: null,
    report_truncated: false,
    processes: [
      {
        session_id: untrusted('61'),
        victim: true,
        database: untrusted('orders'),
        user: untrusted('app'),
        application: untrusted('shop'),
        lock_mode: untrusted('X'),
        wait_resource: untrusted('KEY: 5:72057594043236352 (8194443284a0)'),
        signature: '2002',
        text: untrusted('UPDATE orders SET status = ? WHERE id = ?'),
      },
      {
        session_id: untrusted('62'),
        victim: false,
        database: untrusted('orders'),
        user: untrusted('batch'),
        application: untrusted(''),
        lock_mode: untrusted('U'),
        wait_resource: untrusted('KEY: 5:72057594043301888 (a0c1b2d3e4f5)'),
        signature: null,
        text: null,
      },
    ],
    graph: null,
    ...overrides,
  };
}

/** One recommendation of GET /databases/{id}/dbm/recommendations. */
export function recommendation(
  kind: Schemas['DbmRecommendation']['kind'],
  overrides: Partial<Schemas['DbmRecommendation']> = {},
): Schemas['DbmRecommendation'] {
  return {
    kind,
    severity: 'warning',
    database: null,
    schema: null,
    table: null,
    index: null,
    signature: null,
    text: null,
    detail: {},
    first_seen: null,
    last_seen: null,
    state: null,
    resolved_at: null,
    ...overrides,
  };
}

/** One module of GET /databases/{id}/dbm/procedures (SQL Server). */
export function procedureRow(
  name: string,
  overrides: Partial<Schemas['DbmProcedure']> = {},
): Schemas['DbmProcedure'] {
  return {
    database: untrusted('orders'),
    schema: untrusted('dbo'),
    name: untrusted(name),
    type: 'P',
    calls: 500,
    total_time_ms: 25_000,
    avg_ms: 50,
    columns: { worker_time_ms: 20_000, logical_reads: 90_000 },
    ...overrides,
  };
}

/** GET /admin/integrations/install-sql. */
export function installSqlAnswer(
  vendor = 'postgresql',
  variant = 'self_hosted',
): Schemas['DbmInstallSql'] {
  return {
    vendor,
    variant,
    steps: [
      {
        purpose: 'Create the monitoring user',
        sql: untrusted("CREATE USER argos WITH PASSWORD '<password>';"),
        connect_as: 'superuser',
        database: null,
        required_for: ['connection'],
      },
      {
        purpose: 'Read query statistics',
        sql: untrusted('CREATE EXTENSION IF NOT EXISTS pg_stat_statements;'),
        connect_as: 'superuser',
        database: untrusted('orders'),
        required_for: ['postgresql_query_metrics'],
      },
    ],
    notes: ['Add pg_stat_statements to shared_preload_libraries and restart.'],
  };
}

/** One row of GET /databases/dbm/summary. */
export function summaryRow(
  entityId: string,
  overrides: Partial<Schemas['DbmSummary']> = {},
): Schemas['DbmSummary'] {
  return {
    entity_id: entityId,
    load: 2.5,
    load_by_wait_group: { cpu: 1, lock: 1.5 },
    avg_latency_ms: 4.2,
    calls_per_second: 350,
    blocked_ratio: 0.05,
    connections_used: 85,
    connections_max: 100,
    connection_usage: null,
    collection_status: 'warning',
    calling_services: 3,
    replication_role: null,
    role_changed_at: null,
    cluster_entity_id: null,
    status: null,
    alert_severity: null,
    alerts_firing: 0,
    alert_event_id: null,
    longest_running_seconds: null,
    longest_blocking_seconds: null,
    replication_lag_seconds: null,
    load_trend: [],
    ...overrides,
  };
}

/** One row of GET /apps/{appId}/sql/dbm-links. */
export function dbmLink(sqlId: string, entityId: string, signature: string): Schemas['DbmSqlLink'] {
  return { sql_id: sqlId, entity_id: entityId, signature };
}
