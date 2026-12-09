// SPDX-License-Identifier: Apache-2.0
//
// Answers of the database monitoring reads added by ADR-0011 C-323 (query groups, the sample
// explorer, the cluster and its role changes, events, calling services with APM figures, the
// deadlock graph), in the contract's wire form (docs/api/openapi.yaml `Dbm*`). Test-only module.
import type { DbmWire } from '../../../api/dbm';
import { untrusted } from '../../../api/untrusted';

import { activitySession, queryRow, T0, T0_ISO } from './dbmFixtures';

type Schemas = DbmWire;
type Facets = Schemas['DbmSampleExplorer']['facets'];
type GraphProcess = Schemas['DbmDeadlockGraph']['processes'][number];
type GraphResource = Schemas['DbmDeadlockGraph']['resources'][number];

const MINUTE = 60_000;

/** One group of GET /databases/{id}/dbm/query-groups with two top queries. */
export function queryGroup(
  overrides: Partial<Schemas['DbmQueryGroup']> = {},
): Schemas['DbmQueryGroup'] {
  return {
    database: untrusted('orders'),
    user: untrusted('app'),
    queries: 7,
    calls: 4200,
    total_time_ms: 90_000,
    avg_ms: 21.4,
    rows: 8000,
    errors: 0,
    share: 0.6,
    top: [
      queryRow('1001', 'SELECT * FROM orders WHERE id = ?'),
      queryRow('1002', 'UPDATE orders SET state = ? WHERE id = ?'),
    ],
    more: true,
    other: false,
    ...overrides,
  };
}

/** The empty facets of the explorer, one dimension filled by `facets`. */
export function explorerAnswer(
  overrides: Partial<Schemas['DbmSampleExplorer']> = {},
): Schemas['DbmSampleExplorer'] {
  const empty: Facets = {
    wait_group: [],
    state: [],
    user: [],
    database: [],
    application: [],
    client: [],
    signature: [],
  };
  return {
    samples: [
      activitySession('61', { wait_group: 'lock', wait_event: untrusted('Lock:transactionid') }),
      activitySession('62', {
        ts: new Date(T0 - MINUTE).toISOString(),
        statement_elapsed_ms: 400,
      }),
    ],
    total: 2,
    elapsed: { count: 2, p50: 950, p75: 1225, p90: 1390, p99: 1489, max: 1500, avg: 950 },
    facets: {
      ...empty,
      wait_group: [
        { value: untrusted('lock'), count: 1, text: null },
        { value: untrusted('cpu'), count: 1, text: null },
      ],
      state: [{ value: untrusted('active'), count: 2, text: null }],
      user: [{ value: untrusted('app'), count: 2, text: null }],
      database: [{ value: untrusted('orders'), count: 2, text: null }],
      application: [{ value: untrusted('shop'), count: 2, text: null }],
      client: [{ value: untrusted('10.0.0.5'), count: 2, text: null }],
      signature: [
        {
          value: untrusted('1001'),
          count: 2,
          text: untrusted('SELECT * FROM orders WHERE id = ?'),
        },
      ],
    },
    top: null,
    series: {
      buckets: [
        new Date(T0 - 2 * MINUTE).toISOString(),
        new Date(T0 - MINUTE).toISOString(),
        T0_ISO,
      ],
      step_seconds: 60,
      counts: [0, 1, 1],
      by_wait_group: {
        none: [0, 0, 0],
        cpu: [0, 1, 0],
        io: [0, 0, 0],
        lock: [0, 0, 1],
        commit_log: [0, 0, 0],
        network: [0, 0, 0],
        other: [0, 0, 0],
      },
    },
    ...overrides,
  };
}

/** One event of GET /databases/{id}/dbm/events (or a cluster's role_changes). */
export function dbmEvent(
  id: string,
  type: Schemas['DbmEvent']['type'],
  overrides: Partial<Schemas['DbmEvent']> = {},
): Schemas['DbmEvent'] {
  return {
    id,
    ts: T0_ISO,
    type,
    entity_id: '18446744073709551615',
    entity_name: untrusted('orders-db'),
    cluster_entity_id: null,
    from_role: null,
    to_role: null,
    signature: null,
    text: null,
    plan_signature: null,
    previous_plan_signature: null,
    cost: null,
    previous_cost: null,
    cost_ratio: null,
    database: null,
    category: null,
    message: null,
    ...overrides,
  };
}

/** GET /databases/{id}/dbm/cluster: the instance as a reader of a two-member cluster. */
export function clusterAnswer(
  entityId: string,
  clusterId: string,
  overrides: Partial<Schemas['DbmCluster']> = {},
): Schemas['DbmCluster'] {
  return {
    entity_id: entityId,
    cluster_entity_id: clusterId,
    cluster_name: untrusted('orders-cluster'),
    members: [
      {
        entity_id: entityId,
        name: untrusted('orders-1'),
        replication_role: 'reader',
        role_changed_at: new Date(T0 - 30 * MINUTE).toISOString(),
        role_seen_at: T0_ISO,
      },
      {
        entity_id: '78',
        name: untrusted('orders-2'),
        replication_role: 'writer',
        role_changed_at: new Date(T0 - 30 * MINUTE).toISOString(),
        role_seen_at: T0_ISO,
      },
    ],
    role_changes: [
      dbmEvent('rc-1', 'role_change', {
        ts: new Date(T0 - 30 * MINUTE).toISOString(),
        entity_id: entityId,
        entity_name: untrusted('orders-1'),
        cluster_entity_id: clusterId,
        from_role: 'writer',
        to_role: 'reader',
      }),
    ],
    ...overrides,
  };
}

/** One row of GET /databases/{id}/dbm/services with the APM figures. */
export function callingService(
  appId: number,
  name: string | null,
  overrides: Partial<Schemas['DbmCallingService']> = {},
): Schemas['DbmCallingService'] {
  return {
    app_id: appId,
    app_name: name === null ? null : untrusted(name),
    queries: 12,
    calls: 3400,
    calls_per_second: 0.94,
    requests_per_second: 25.5,
    error_rate: 0.012,
    avg_latency_ms: 120,
    last_deploy: {
      ts: new Date(T0 - 2 * 3_600_000).toISOString(),
      version: untrusted('2.4.1'),
      title: null,
    },
    relation_only: false,
    ...overrides,
  };
}

/** A two-session deadlock graph: process A (victim) and B each hold a key the other waits for. */
export function deadlockGraph(
  overrides: Partial<Schemas['DbmDeadlockGraph']> = {},
): Schemas['DbmDeadlockGraph'] {
  const process = (id: string, session: string, victim: boolean, text: string): GraphProcess => ({
    id: untrusted(id),
    session_id: untrusted(session),
    victim,
    database: untrusted('orders'),
    login: untrusted('app'),
    application: untrusted('shop'),
    wait_resource: untrusted('KEY: 7:72057594043039744 (8194443284a0)'),
    wait_time_ms: 4200,
    lock_mode: untrusted('U'),
    isolation_level: untrusted('read committed (2)'),
    transaction_name: untrusted('user_transaction'),
    signature: victim ? '1001' : null,
    text: untrusted(text),
  });
  const resource = (id: string, owner: string, waiter: string): GraphResource => ({
    id: untrusted(id),
    type: untrusted('keylock'),
    object: untrusted('orders.dbo.orders'),
    index: untrusted('PK_orders'),
    mode: untrusted('X'),
    owners: [{ process: untrusted(owner), mode: untrusted('X'), request_type: null }],
    waiters: [
      { process: untrusted(waiter), mode: untrusted('U'), request_type: untrusted('wait') },
    ],
  });
  return {
    victims: [untrusted('processA')],
    survivors: [untrusted('processB')],
    processes: [
      process('processA', '61', true, 'UPDATE orders SET state = ? WHERE id = ?'),
      process('processB', '62', false, 'UPDATE orders SET note = ? WHERE id = ?'),
    ],
    resources: [resource('keyA', 'processB', 'processA'), resource('keyB', 'processA', 'processB')],
    edges: [
      {
        waiter: untrusted('processA'),
        resource: untrusted('keyA'),
        owner: untrusted('processB'),
        waiter_mode: untrusted('U'),
        owner_mode: untrusted('X'),
      },
      {
        waiter: untrusted('processB'),
        resource: untrusted('keyB'),
        owner: untrusted('processA'),
        waiter_mode: untrusted('U'),
        owner_mode: untrusted('X'),
      },
    ],
    truncated: false,
    ...overrides,
  };
}
