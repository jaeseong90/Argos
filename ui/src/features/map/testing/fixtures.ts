// SPDX-License-Identifier: Apache-2.0
//
// Server answers of the application map for component tests (docs/14 §4.8 map): application 1
// (order-api) called by front (5, traces), calling billing (3, a resolved host), a database and an
// external host; the numbers spread over the three error bands. Test-only module.
import type { AppMap, AppMapEdge, AppMapNode } from '../data/mapApi';

export const FROM_ISO = '2026-11-20T03:00:00.000Z';
export const TO_ISO = '2026-11-20T04:00:00.000Z';
export const RANGE_QUERY = `from=${FROM_ISO}&to=${TO_ISO}`;
export const DB_ID = '18446744073709551615';
export const HOST_ID = '42';

type NodeFields = Partial<AppMapNode> & Pick<AppMapNode, 'id' | 'type'>;

export function mapNode(fields: NodeFields): AppMapNode {
  return {
    app_id: null,
    name: fields.id as AppMapNode['name'],
    env: null,
    status: null,
    db_id: null,
    vendor: null,
    host_id: null,
    hosts: [],
    instrumented: fields.type === 'app',
    calls: 0,
    calls_per_min: null,
    tps: null,
    p95_ms: null,
    error_rate: null,
    timeout_rate: null,
    sql_time_ms: null,
    estimated: fields.type !== 'app',
    ...fields,
  };
}

export function mapEdge(fields: Partial<AppMapEdge> & Pick<AppMapEdge, 'from' | 'to'>): AppMapEdge {
  return {
    basis: 'client',
    calls: 0,
    calls_per_min: null,
    avg_ms: null,
    p95_ms: null,
    error_rate: null,
    timeout_rate: null,
    time_share: null,
    estimated: true,
    ...fields,
  };
}

/** The map of application 1 (depth 1). */
export function appMap(overrides: Partial<AppMap> = {}): AppMap {
  return {
    center_app_id: 1,
    depth: 1,
    env: 'prod' as AppMap['env'],
    nodes: [
      mapNode({
        id: 'app:1',
        type: 'app',
        app_id: 1,
        name: 'order-api' as AppMapNode['name'],
        env: 'prod' as AppMapNode['env'],
        status: 'UP',
        calls: 3600,
        calls_per_min: 60,
        tps: 1,
        p95_ms: 120,
        error_rate: 0.002,
        estimated: false,
      }),
      mapNode({
        id: 'app:5',
        type: 'app',
        app_id: 5,
        name: 'front' as AppMapNode['name'],
        env: 'prod' as AppMapNode['env'],
        status: 'WARN',
        calls: 720,
        calls_per_min: 12,
        tps: 0.2,
        p95_ms: 300,
        error_rate: 0,
        estimated: false,
      }),
      mapNode({
        id: 'app:3',
        type: 'app',
        app_id: 3,
        name: 'billing' as AppMapNode['name'],
        env: 'prod' as AppMapNode['env'],
        status: 'DOWN',
        hosts: ['http://billing-1:8080' as AppMapNode['name']],
        calls: 240,
        calls_per_min: 4,
        tps: 0.066667,
        p95_ms: 45,
        error_rate: 0.02,
        estimated: false,
      }),
      mapNode({
        id: `db:${DB_ID}`,
        type: 'db',
        name: 'postgresql://db-x:5432/orders' as AppMapNode['name'],
        db_id: DB_ID,
        vendor: 'postgresql' as AppMapNode['name'],
        calls: 2400,
        calls_per_min: 40,
        p95_ms: 9,
        error_rate: 0,
        sql_time_ms: 12_000,
      }),
      mapNode({
        id: `ext:${HOST_ID}`,
        type: 'external',
        name: 'https://psp.example:443' as AppMapNode['name'],
        host_id: HOST_ID,
        calls: 120,
        calls_per_min: 2,
        p95_ms: 480,
        error_rate: 0.08,
        timeout_rate: 0.05,
      }),
    ],
    edges: [
      mapEdge({
        from: 'app:1',
        to: `db:${DB_ID}`,
        calls: 2400,
        calls_per_min: 40,
        avg_ms: 5,
        p95_ms: 9,
        error_rate: 0,
        time_share: 0.12,
      }),
      mapEdge({
        from: 'app:5',
        to: 'app:1',
        basis: 'trace',
        calls: 720,
        calls_per_min: 12,
        avg_ms: 80,
        p95_ms: 150,
        error_rate: 0,
        estimated: false,
      }),
      mapEdge({
        from: 'app:1',
        to: 'app:3',
        calls: 240,
        calls_per_min: 4,
        avg_ms: 30,
        p95_ms: 45,
        error_rate: 0.02,
        timeout_rate: 0,
        time_share: 0.05,
      }),
      mapEdge({
        from: 'app:1',
        to: `ext:${HOST_ID}`,
        calls: 120,
        calls_per_min: 2,
        avg_ms: 200,
        p95_ms: 480,
        error_rate: 0.08,
        timeout_rate: 0.05,
        time_share: 0.03,
      }),
    ],
    nodes_total: 5,
    range_minutes: 60,
    trace_window: { from: FROM_ISO, to: TO_ISO },
    ...overrides,
  };
}
