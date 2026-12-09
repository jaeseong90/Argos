// SPDX-License-Identifier: Apache-2.0
//
// Test data of the period comparison (T-UI-040): service, SQL and external host rows and a
// dashboard answer in the shapes of the generated API types.
import type { Dashboard } from '../../../api/dashboard';
import type { ExternalStats, ServiceStats, SqlStats } from '../../../api/stats';
import { untrusted } from '../../../api/untrusted';

export function serviceRow(
  id: string,
  name: string,
  values: Partial<Pick<ServiceStats, 'count' | 'p95_ms' | 'error_rate'>> = {},
): ServiceStats {
  const count = values.count ?? 10;
  return {
    service_id: id,
    service: untrusted(name),
    count,
    errors: 0,
    error_rate: values.error_rate ?? 0,
    avg_ms: 50,
    p50_ms: 40,
    p95_ms: values.p95_ms ?? 100,
    p99_ms: 150,
    max_ms: 300,
    apdex: 0.98,
    sum_ms: count * 50,
    sql_time_ratio: 0.3,
    ext_time_ratio: 0.1,
  };
}

export function sqlRow(id: string, text: string, sumMs: number, p95 = 10): SqlStats {
  return {
    sql_id: id,
    sql_normalized: untrusted(text),
    sql_truncated: false,
    db: {
      db_id: '77',
      target: untrusted('postgresql://db:5432/shop'),
      vendor: untrusted('postgresql'),
      host: untrusted('db:5432'),
      name: untrusted('shop'),
    },
    count: 10,
    errors: 0,
    sum_ms: sumMs,
    exec_ms: sumMs,
    fetch_ms: 0,
    avg_ms: sumMs / 10,
    max_ms: 100,
    p50_ms: 5,
    p95_ms: p95,
    p99_ms: p95,
    estimated: true,
    fetch_rows: 10,
  };
}

export function externalRow(id: string, host: string, sumMs: number): ExternalStats {
  return {
    host_id: id,
    host: untrusted(host),
    path_pattern: null,
    count: 10,
    errors: 0,
    timeouts: 0,
    connect_failures: 0,
    sum_ms: sumMs,
    avg_ms: sumMs / 10,
    max_ms: 100,
    p50_ms: 10,
    p95_ms: 20,
    p99_ms: 30,
    estimated: true,
  };
}

/** A dashboard answer with tiles and a series of `points` buckets from `from` every minute. */
export function dashboardAnswer(
  from: number,
  tiles: Partial<Dashboard['tiles']> = {},
  points = 3,
  value = 1,
): Dashboard {
  const ts = Array.from({ length: points }, (_, i) => new Date(from + i * 60_000).toISOString());
  const line = (v: number) => Array.from({ length: points }, () => v);
  return {
    tiles: {
      tps: 10,
      count: 600,
      avg_ms: 50,
      p95_ms: 120,
      p99_ms: 200,
      error_rate: 0.01,
      active: 3,
      delta: {
        basis: 'prev',
        tps: null,
        avg_ms: null,
        p95_ms: null,
        p99_ms: null,
        error_rate: null,
        active: null,
      },
      ...tiles,
    },
    series: {
      ts,
      tps: line(value),
      count: line(value * 60),
      avg_ms: line(50),
      p95_ms: line(120 * value),
      p99_ms: line(200),
      error_rate: line(0.01),
      active: line(1),
      cpu: line(0.2),
      system_cpu: line(0.3),
      heap_used: line(100),
      heap_max: line(200),
      gc_pause_ms: line(1),
      tomcat_busy_ratio: line(0.1),
      pool_usage_ratio: {},
      ext_time_ms: line(5),
      ext_errors: null,
    },
    instances: [],
    collection: {
      agent_drops: 0,
      batch_running: 0,
      clock_skew_instances: 0,
      excluded: 0,
      ingest_lag_s: 0,
      late: 0,
      server_drops: 0,
      server_drops_quota: 0,
    },
    events: [],
    outages: [],
    pauses: [],
    firing: [],
  };
}
