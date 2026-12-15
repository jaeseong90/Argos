// SPDX-License-Identifier: Apache-2.0
//
// Monitoring answers of the design review harness: session, applications, overview, dashboard,
// XLog, transactions, traces, active transactions, the map, statistics and search (docs/14 §4).
import { failure, num, ok, route, type MockRequest, type Route } from './http';
import {
  APPS,
  appById,
  appState,
  bigId,
  DAY,
  DBS,
  ERRORS,
  gridOf,
  gridOfQuery,
  hash,
  HOSTS,
  HOUR,
  instanceById,
  iso,
  MINUTE,
  NOW,
  PRIMARY,
  rangeOf,
  rng,
  round,
  SAMPLE_STACK,
  SERVICES,
  SQLS,
  u,
  upInstances,
  wave,
  type AppDef,
  type Grid,
  type Schemas,
} from './world';

/** Options of the signed-in session (router.ts). */
export interface SessionOptions {
  readonly signedIn: boolean;
  readonly role: 'admin' | 'operator' | 'viewer';
  readonly needsSetup: boolean;
}

const TRACE_ID = '4bf92f3577b34da6a3ce929d0e0e4736';
const TX_ID = bigId(9001);

function appBody(app: AppDef): Schemas['App'] {
  return {
    app_id: app.id,
    name: u(app.name),
    env: u(app.env),
    group: app.group === null ? null : u(app.group),
    kinds: [...app.kinds],
    instances_total: app.instances.length,
    instances_up: upInstances(app),
    apdex_t_ms: 500,
    slow_threshold_ms: 3000,
    app_packages: ['com.example.order', 'com.example.common'],
    created_at: iso(NOW - 120 * DAY),
    last_seen_at: iso(NOW - 4_000),
    recommended_rules_applied: app.id !== 10,
    registered_from_app_id: null,
    registration_policy: app.id === 7 ? 'approval' : 'auto',
    registration_policy_inherited: app.id !== 7,
    tokens_active: app.id === 1 ? 3 : 1,
  };
}

function sparkline(app: AppDef): Schemas['OverviewSparkline'] {
  const g = gridOf(NOW - HOUR, NOW);
  const n = g.ts.length;
  const empty = app.tps === null;
  return {
    ts: g.ts,
    tps: empty ? g.ts.map(() => null) : wave(`${app.name}${app.env}tps`, n, app.tps, { digits: 1 }),
    p95: empty
      ? g.ts.map(() => null)
      : wave(`${app.name}${app.env}p95`, n, app.p95 ?? 0, {
          spike: app.status === 'DOWN' ? { at: n - 12, width: 10, factor: 2.4 } : undefined,
          digits: 0,
        }),
    err: empty
      ? g.ts.map(() => null)
      : wave(`${app.name}${app.env}err`, n, app.errorRate ?? 0, { noise: 0.4, digits: 4, min: 0 }),
  };
}

function overview(): Schemas['Overview'] {
  return {
    alerts_firing_total: APPS.reduce((s, a) => s + a.firing.critical + a.firing.warn, 0),
    server: serverHealth(),
    apps: APPS.map((app) => ({
      app_id: app.id,
      name: u(app.name),
      env: u(app.env),
      group: app.group === null ? null : u(app.group),
      status: appState(app),
      instances: {
        up: upInstances(app),
        total: app.instances.length,
      },
      tps: app.tps,
      p95_ms: app.p95,
      error_rate: app.errorRate,
      active: app.active,
      batch_running: app.kinds.includes('BATCH') ? 1 : null,
      firing: app.firing,
      last_deploy:
        app.id % 3 === 0
          ? null
          : { ts: iso(NOW - (app.id * 7 + 3) * HOUR), version: u(app.version) },
      sparkline: sparkline(app),
    })),
  };
}

function serverHealth(): Schemas['ServerHealth'] {
  return {
    ingest_lag_s: 1.4,
    disk_usage_ratio: 0.62,
    channel_failures_24h: 1,
    sessions: 31,
    cert_expiry_days: 23,
  };
}

const METRIC_UNITS: Record<string, Schemas['AlertRuleRef']['unit']> = {
  response_time_p95: 'ms',
  error_rate: 'ratio',
  jdbc_pool_usage_ratio: 'ratio',
  instance_state: 'state',
  ext_call_timeout_ratio: 'ratio',
  jvm_heap_used_ratio: 'ratio',
};

function alertItem(
  n: number,
  app: AppDef,
  metric: Schemas['AlertRuleRef']['metric'],
  name: string,
  severity: 'warn' | 'critical',
  value: number | null,
  threshold: number | null,
  target: Schemas['AlertTarget'],
  acked = false,
): Schemas['AlertEventItem'] {
  const ts = NOW - n * 11 * MINUTE;
  return {
    event_id: `ev-${String(1000 + n)}`,
    ts: iso(ts),
    app: { id: app.id, name: u(app.name) },
    env: u(app.env),
    rule: {
      id: `9c4d0000-0000-4000-8000-0000000000${String(10 + n)}`,
      name: u(name),
      metric,
      unit: METRIC_UNITS[metric] ?? null,
    },
    severity,
    state: acked ? 'ACKED' : 'FIRING',
    target,
    value,
    threshold,
    duration_s: n * 11 * 60 + 42,
    acked_at: acked ? iso(ts + 4 * MINUTE) : null,
    acked_by: acked ? u('kim.minjun') : null,
    note: acked ? u('결제 대행사 장애 공지 확인, 복구 대기 중') : null,
    deeplink: `/apps/${String(app.id)}/dashboard?from=${iso(ts - 30 * MINUTE)}&to=${iso(ts + 30 * MINUTE)}`,
    ack_expires_at: null,
    held_by_maintenance: null,
    group: null,
  };
}

export function firingAlerts(appId?: number): Schemas['AlertEventItem'][] {
  const pay = appById(2);
  const all = [
    alertItem(
      1,
      pay,
      'response_time_p95',
      'Payment confirm p95 > 1.5s (prod)',
      'critical',
      2412,
      1500,
      {
        type: 'service',
        id: bigId(4),
        name: u('POST /api/v1/payments/{paymentKey}/confirm'),
      },
    ),
    alertItem(2, pay, 'instance_state', '인스턴스 다운 (응답 없음 3분)', 'critical', null, null, {
      type: 'instance',
      id: '202',
      name: u(pay.instances[1]?.name ?? 'payment'),
    }),
    alertItem(
      3,
      PRIMARY,
      'jdbc_pool_usage_ratio',
      'HikariPool usage above 90%',
      'warn',
      0.94,
      0.9,
      {
        type: 'app',
        id: '1',
        name: u('order-api'),
      },
    ),
    alertItem(
      4,
      PRIMARY,
      'error_rate',
      'Error rate > 1% for 5 min',
      'critical',
      0.0123,
      0.01,
      {
        type: 'app',
        id: '1',
        name: u('order-api'),
      },
      true,
    ),
    alertItem(
      5,
      pay,
      'ext_call_timeout_ratio',
      'Toss Payments timeout ratio',
      'warn',
      0.041,
      0.02,
      {
        type: 'ext_host',
        id: '201',
        name: u('https://api.tosspayments.com:443'),
      },
    ),
    alertItem(6, appById(10), 'response_time_p95', 'ERP bridge 응답 지연', 'warn', 3420, 3000, {
      type: 'app',
      id: '10',
      name: u('legacy-erp-bridge'),
    }),
    alertItem(7, appById(5), 'instance_state', 'Batch heartbeat missing', 'warn', null, null, {
      type: 'instance',
      id: '501',
      name: u('settlement-batch-7d9f8c6b5-x2k4p'),
    }),
  ];
  return appId === undefined ? all : all.filter((a) => a.app?.id === appId);
}

// ---------------------------------------------------------------------------------------------
// Dashboard

function dashboard(request: MockRequest): Schemas['Dashboard'] {
  const app = appById(num(request, 'appId'));
  const g = gridOfQuery(request.query);
  const n = g.ts.length;
  const tps = app.tps ?? 10;
  const p95 = app.p95 ?? 200;
  const spike = { at: Math.floor(n * 0.62), width: 6, factor: 2.2 };
  const k = (s: string) => `${app.name}${app.env}${s}`;
  const body: Schemas['Dashboard'] = {
    tiles: {
      tps,
      avg_ms: round(p95 * 0.38),
      p95_ms: p95,
      p99_ms: round(p95 * 2.7),
      error_rate: app.errorRate,
      active: app.active,
      count: Math.round((tps * (g.to - g.from)) / 1000),
      delta: {
        basis: request.query.get('tile_ref') ?? 'prev',
        tps: 0.084,
        avg_ms: -0.021,
        p95_ms: 0.312,
        p99_ms: 0.44,
        error_rate: 0.0041,
        active: 0.25,
      },
    },
    series: {
      ts: g.ts,
      count: wave(k('count'), n, (tps * g.step) / 1000, { digits: 0 }),
      tps: wave(k('tps'), n, tps, { digits: 1, gaps: [Math.floor(n * 0.3)] }),
      avg_ms: wave(k('avg'), n, p95 * 0.38, { spike, digits: 0 }),
      p95_ms: wave(k('p95'), n, p95, { spike, digits: 0 }),
      p99_ms: wave(k('p99'), n, p95 * 2.7, { spike, digits: 0, noise: 0.2 }),
      error_rate: wave(k('err'), n, app.errorRate ?? 0, { spike, noise: 0.5, digits: 4, min: 0 }),
      active: wave(k('active'), n, app.active ?? 2, { spike, digits: 0, noise: 0.3 }),
      heap_used: wave(k('heap'), n, 1.9e9, { amplitude: 0.25, digits: 0 }),
      heap_max: g.ts.map(() => 4_294_967_296),
      gc_pause_ms: wave(k('gc'), n, 38, { noise: 0.6, digits: 0 }),
      cpu: wave(k('cpu'), n, 0.37, { spike, digits: 3, max: 1 }),
      system_cpu: wave(k('scpu'), n, 0.52, { spike, digits: 3, max: 1 }),
      tomcat_busy_ratio: wave(k('tomcat'), n, 0.22, { spike, digits: 3, max: 1 }),
      ext_time_ms: wave(k('ext'), n, 210, { spike, digits: 0 }),
      ext_errors: wave(k('exterr'), n, 2, { noise: 0.9, digits: 0, min: 0 }),
      pool_usage_ratio: {
        'HikariPool-1 (order-db-primary)': wave(k('pool1'), n, 0.48, { spike, digits: 3, max: 1 }),
        'HikariPool-2 (member-db-readonly)': wave(k('pool2'), n, 0.17, { digits: 3, max: 1 }),
      },
    },
    events: appEvents(app, g.from, g.to),
    outages: [
      {
        from: iso(g.from + (g.to - g.from) * 0.18),
        to: iso(g.from + (g.to - g.from) * 0.22),
        reason: 'session_lost',
        instance_id: app.instances[4]?.id ?? null,
      },
    ],
    pauses: [],
    instances: app.instances.map((inst, i) => ({
      instance_id: inst.id,
      name: u(inst.name),
      state: inst.state,
      tps:
        inst.state === 'DOWN' ? null : round((tps / app.instances.length) * (1 + (i % 3) * 0.1), 1),
      avg_ms: inst.state === 'DOWN' ? null : round(p95 * 0.36 + i * 9),
      p95_ms: inst.state === 'DOWN' ? null : round(p95 * (i === 2 ? 1.9 : 1 + i * 0.03)),
      error_rate: inst.state === 'DOWN' ? null : round((app.errorRate ?? 0) * (i === 2 ? 3 : 1), 4),
      active: inst.state === 'DOWN' ? null : (i * 3) % 7,
      count: inst.state === 'DOWN' ? 0 : 41_200 + i * 1_180,
      warn_reasons: [...inst.warn],
    })),
    collection: {
      agent_drops: 0,
      server_drops: 0,
      server_drops_quota: null,
      ingest_lag_s: 1.4,
      clock_skew_instances: 1,
      excluded: 12_480,
      late: 3,
      batch_running: app.kinds.includes('BATCH') ? 1 : null,
    },
    firing: firingAlerts(app.id),
  };
  const baseline = request.query.get('baseline');
  if (baseline !== null && baseline !== '' && baseline !== 'none') {
    body.baseline = {
      offset: baseline,
      ts: g.ts,
      count: wave(k('bcount'), n, (tps * g.step) / 1000, { digits: 0 }),
      tps: wave(k('btps'), n, tps * 0.92, { digits: 1 }),
      avg_ms: wave(k('bavg'), n, p95 * 0.33, { digits: 0 }),
      p95_ms: wave(k('bp95'), n, p95 * 0.8, { digits: 0 }),
      p99_ms: wave(k('bp99'), n, p95 * 2.1, { digits: 0 }),
      error_rate: wave(k('berr'), n, (app.errorRate ?? 0) * 0.6, { digits: 4, min: 0 }),
    };
  }
  return body;
}

function appEvents(app: AppDef, from: number, to: number): Schemas['Event'][] {
  const span = to - from;
  const at = (f: number) => iso(from + span * f);
  return [
    {
      event_id: 'ev-deploy-1',
      ts: at(0.4),
      type: 'deploy',
      title: u(`Deploy ${app.version} (blue/green, 6/6 pods)`),
      version: u(app.version),
      detail: u(
        'Jenkins #1842 · commit 9f3c2ab · 주문 취소 API 응답 형식 변경, 결제 재시도 로직 개선',
      ),
      detail_truncated: false,
      instance_id: null,
      actor: u('jenkins-deployer'),
    },
    {
      event_id: 'ev-start-1',
      ts: at(0.42),
      type: 'start',
      title: u('Instance started'),
      version: u(app.version),
      detail: null,
      detail_truncated: false,
      instance_id: app.instances[0]?.id ?? null,
      actor: null,
    },
    {
      event_id: 'ev-config-1',
      ts: at(0.7),
      type: 'config',
      title: u('sampling.normal-rate 0.2 → 0.1'),
      version: null,
      detail: null,
      detail_truncated: false,
      instance_id: null,
      actor: u('lee.seoyeon'),
    },
    {
      event_id: 'ev-alert-1',
      ts: at(0.63),
      type: 'alert',
      title: u('p95 above 1.5s · FIRING'),
      version: null,
      detail: null,
      detail_truncated: false,
      instance_id: null,
      actor: null,
    },
  ];
}

function compare(request: MockRequest): Schemas['InstanceComparison'][] {
  const app = appById(num(request, 'appId'));
  return app.instances.map((inst, i) => ({
    instance_id: inst.id,
    name: u(inst.name),
    state: inst.state,
    tps:
      inst.state === 'DOWN'
        ? null
        : round(((app.tps ?? 1) / app.instances.length) * (1 + i * 0.05), 1),
    avg_ms: inst.state === 'DOWN' ? null : 120 + i * 11,
    p95_ms: inst.state === 'DOWN' ? null : i === 2 ? 1_210 : 380 + i * 14,
    error_rate: inst.state === 'DOWN' ? null : i === 3 ? 0.043 : 0.004,
    active: inst.state === 'DOWN' ? null : (i * 2) % 5,
    count: inst.state === 'DOWN' ? 0 : 52_000 - i * 900,
    heap_ratio: inst.state === 'DOWN' ? null : round(0.41 + i * 0.07, 2),
    cpu: inst.state === 'DOWN' ? null : i === 2 ? 0.91 : round(0.22 + i * 0.04, 2),
    pool_usage_ratio: inst.state === 'DOWN' ? null : round(0.3 + i * 0.1, 2),
    uptime_s: inst.state === 'DOWN' ? null : 86_400 * (i + 1) + 3_600,
    outlier: {
      p95: inst.state === 'DOWN' ? null : i === 2,
      error_rate: inst.state === 'DOWN' ? null : i === 3,
      cpu: inst.state === 'DOWN' ? null : i === 2,
    },
  }));
}

function collectionHealth(request: MockRequest): Schemas['CollectionHealth'] {
  const app = appById(num(request, 'appId'));
  const g = gridOfQuery(request.query);
  const n = g.ts.length;
  return {
    agent_drops: { ts: g.ts, value: wave('drops', n, 0.4, { noise: 1, digits: 0, min: 0 }) },
    server_drops: { ts: g.ts, value: g.ts.map(() => 0) },
    server_drops_quota: { ts: g.ts, value: g.ts.map(() => 0) },
    ingest_lag_s: { ts: g.ts, value: wave('lag', n, 1.4, { digits: 1 }) },
    excluded: {
      ts: g.ts,
      value: wave('excluded', n, 208, { digits: 0 }),
      by_reason: { 'path:/actuator/**': 9_120, 'user-agent:kube-probe/*': 3_360 },
    },
    clock_skew: [{ instance_id: app.instances[2]?.id ?? 1, skew_ms: 2_340 }],
    late_rows: 3,
    outages: [
      {
        from: iso(g.from + (g.to - g.from) * 0.18),
        to: iso(g.from + (g.to - g.from) * 0.22),
        reason: 'session_lost',
        instance_id: app.instances[4]?.id ?? null,
      },
    ],
    pauses: [],
    per_instance: app.instances.map((inst, i) => ({
      instance_id: inst.id,
      name: u(inst.name),
      drops: i === 2 ? 14 : 0,
      excluded: 2_080 + i * 17,
      lag_s: round(1.1 + i * 0.2, 1),
      skew_ms: i === 2 ? 2_340 : 12 + i,
    })),
  };
}

// ---------------------------------------------------------------------------------------------
// XLog and transactions

function xlog(request: MockRequest): unknown {
  const app = appById(num(request, 'appId'));
  const { from, to } = rangeOf(request.query, 10 * MINUTE);
  const r = rng(hash(`xlog${String(app.id)}`));
  const span = to - from;
  const count = Math.min(12_000, Math.max(400, Math.round(span / 60)));
  const ids: string[] = [];
  const ts: number[] = [];
  const elapsed: number[] = [];
  const status: number[] = [];
  const instance: number[] = [];
  const service: string[] = [];
  const kind: number[] = [];
  for (let i = 0; i < count; i += 1) {
    const t = from + Math.floor(r() * span);
    const svc = SERVICES[Math.floor(r() * r() * SERVICES.length)] ?? SERVICES[0];
    const inst = app.instances[Math.floor(r() * app.instances.length)] ?? app.instances[0];
    // log-normal elapsed around the service p95, an incident stripe after 62 % of the range
    let e = Math.exp(Math.log((svc?.p95 ?? 100) / 4) + (r() - 0.5) * 1.8);
    const incident = (t - from) / span > 0.6 && (t - from) / span < 0.66;
    if (incident) {
      e *= 4 + r() * 6;
    }
    e = Math.max(1, Math.round(e));
    const err = r() < (svc?.errorRate ?? 0) * (incident ? 6 : 1);
    ids.push(bigId(10_000 + i));
    ts.push(t);
    elapsed.push(Math.min(e, 60_000));
    status.push(err ? 2 : e >= 3000 ? 1 : 0);
    instance.push(inst?.id ?? 1);
    service.push(svc?.id ?? '1');
    kind.push(0);
  }
  const dictionary = {
    service: Object.fromEntries(SERVICES.map((s) => [s.id, u(s.name)])),
    instance: Object.fromEntries(app.instances.map((i) => [String(i.id), u(i.name)])),
  };
  return {
    data: {
      tx_id: ids,
      ts,
      elapsed_ms: elapsed,
      status,
      instance_id: instance,
      service_id: service,
      kind,
      dictionary,
    },
    meta: {
      request_id: 'req-dr-xlog',
      generated_at: iso(NOW),
      from: iso(from),
      to: iso(to),
      shown: count,
      total: count,
      slow_threshold_ms: 3000,
      sampling: { applied: false },
      outages: [],
    },
  };
}

function xlogSummary(): Schemas['XlogSummary'] {
  return {
    count: 1_842,
    p50_ms: 412,
    p95_ms: 4_870,
    percentiles_estimated: false,
    by_service: SERVICES.slice(0, 8).map((s, i) => ({
      service_id: s.id,
      name: u(s.name),
      count: 620 - i * 70,
      avg_ms: s.p95 * 0.6,
      max_ms: s.p95 * 7,
      errors: Math.round(s.errorRate * 2000),
    })),
    by_instance: PRIMARY.instances.map((inst, i) => ({
      instance_id: inst.id,
      name: u(inst.name),
      count: 400 - i * 40,
      avg_ms: 520 + i * 30,
      max_ms: 14_200 - i * 900,
      errors: 9 - i,
    })),
    by_error_class: ERRORS.slice(0, 4).map((e, i) => ({
      error_class_id: bigId(400 + i),
      name: u(e.cls),
      count: 40 - i * 9,
    })),
    by_status: [
      { http_status: 200, count: 1_701, errors: 0 },
      { http_status: 500, count: 64, errors: 64 },
      { http_status: 504, count: 41, errors: 41 },
      { http_status: 409, count: 36, errors: 0 },
    ],
  };
}

function searchRows(request: MockRequest): Schemas['TransactionSearchRow'][] {
  const app = appById(num(request, 'appId'));
  const r = rng(hash('txsearch'));
  return Array.from({ length: 60 }, (_, i) => {
    const svc = SERVICES[i % SERVICES.length] ?? SERVICES[0];
    const inst = app.instances[i % app.instances.length] ?? app.instances[0];
    const err = i % 7 === 3;
    const e = Math.round((svc?.p95 ?? 100) * (0.5 + r() * 3));
    return {
      tx_id: bigId(20_000 + i),
      ts: iso(NOW - i * 37_000),
      kind: 'HTTP',
      service: u(svc?.name ?? ''),
      service_id: svc?.id ?? null,
      elapsed_ms: e,
      http_status: err ? 500 : i % 11 === 5 ? 409 : 200,
      error: err,
      error_class: err ? u(ERRORS[i % ERRORS.length]?.cls ?? '') : null,
      error_class_id: err ? bigId(400 + (i % 4)) : null,
      instance: u(inst?.name ?? ''),
      instance_id: inst?.id ?? 1,
      sql_count: (i * 3) % 23,
      sql_time_ms: Math.round(e * 0.31),
      ext_count: i % 4,
      ext_time_ms: Math.round(e * 0.22),
      has_profile: i % 3 !== 2,
      user_id: i % 5 === 0 ? null : u(`member-${String(100_234 + i * 17)}`),
      user_id_mode: 'plain',
      version: u(app.version),
      version_id: bigId(500),
    };
  });
}

function txSteps(): Schemas['TransactionStep'][] {
  const steps: Schemas['TransactionStep'][] = [];
  let seq = 0;
  const add = (
    s: Omit<Schemas['TransactionStep'], 'seq' | 'repeat' | 'error'> &
      Partial<Schemas['TransactionStep']>,
  ) => {
    seq += 1;
    steps.push({ seq, repeat: 1, error: false, ...s });
    return seq;
  };
  const m1 = add({
    type: 'METHOD',
    parent_seq: 0,
    start_offset_ms: 1,
    elapsed_ms: 4_812,
    name: u('com.example.order.application.CheckoutFacade.checkout(CheckoutCommand)'),
  });
  add({
    type: 'DBC',
    parent_seq: m1,
    start_offset_ms: 3,
    elapsed_ms: 184,
    name: u('HikariPool-1'),
    target: DBS[0]?.target,
  });
  SQLS.slice(0, 4).forEach((sql, i) => {
    add({
      type: 'SQL',
      parent_seq: m1,
      start_offset_ms: 190 + i * 40,
      elapsed_ms: [32, 11, 214, 8][i] ?? 10,
      exec_ms: [28, 10, 190, 7][i] ?? 9,
      fetch_ms: [4, 1, 24, 1][i] ?? 1,
      rows: [12, 1, 3, 1][i] ?? 1,
      sql_id: sql.id,
      sql: u(sql.text),
      target: DBS[sql.db]?.target,
      params: u(i === 0 ? "[member-100234, '2026-11-04 00:00:00', 20]" : '[Long, String, Integer]'),
      params_mode: i === 0 ? 'plain' : 'masked',
      status: 0,
    });
  });
  add({
    type: 'SQL',
    parent_seq: m1,
    start_offset_ms: 420,
    elapsed_ms: 2,
    exec_ms: 2,
    fetch_ms: 0,
    rows: 1,
    sql_id: SQLS[5]?.id,
    sql: u(SQLS[5]?.text ?? ''),
    target: DBS[0]?.target,
    params: u('[Long]'),
    params_mode: 'masked',
    status: 0,
    repeat: 21,
  });
  const m2 = add({
    type: 'METHOD',
    parent_seq: m1,
    start_offset_ms: 470,
    elapsed_ms: 4_210,
    name: u('com.example.order.payment.PaymentService.confirmPayment(String, Long)'),
  });
  add({
    type: 'HTTP',
    parent_seq: m2,
    start_offset_ms: 480,
    elapsed_ms: 4_010,
    url: u('https://api.tosspayments.com/v1/payments/tgen_20261204142958Kx7/confirm'),
    target: u('https://api.tosspayments.com:443'),
    status: 504,
    error: true,
    failure: 'TIMEOUT',
  });
  add({
    type: 'HTTP',
    parent_seq: m1,
    start_offset_ms: 4_500,
    elapsed_ms: 58,
    url: u(
      'http://inventory-service.prod.svc.cluster.local:8080/api/v1/stocks/SKU-88412-BLK-XL/reserve',
    ),
    target: u('http://inventory-service.prod.svc.cluster.local:8080'),
    status: 200,
  });
  add({
    type: 'SQL',
    parent_seq: m1,
    start_offset_ms: 4_600,
    elapsed_ms: 9,
    exec_ms: 9,
    fetch_ms: 0,
    rows: 1,
    sql_id: SQLS[1]?.id,
    sql: u(SQLS[1]?.text ?? ''),
    target: DBS[0]?.target,
    params: u('[String, Long, Integer]'),
    params_mode: 'masked',
    status: 0,
  });
  add({
    type: 'ROLLBACK',
    parent_seq: m1,
    start_offset_ms: 4_790,
    elapsed_ms: 3,
    target: DBS[0]?.target,
  });
  add({
    type: 'ERROR',
    parent_seq: m1,
    start_offset_ms: 4_800,
    elapsed_ms: 0,
    error: true,
    name: u(
      'org.springframework.web.client.ResourceAccessException: I/O error on POST request for "https://api.tosspayments.com/v1/payments/tgen_20261204142958Kx7/confirm": Read timed out',
    ),
    frames: SAMPLE_STACK.slice(1, 12).map((f) => u(f.trim())),
  });
  return steps;
}

function transaction(request: MockRequest): Schemas['TransactionDetail'] {
  const txId = request.params.txId ?? TX_ID;
  const ts = iso(NOW - 7 * MINUTE);
  const inst = PRIMARY.instances[2] ?? PRIMARY.instances[0];
  const steps = txSteps();
  return {
    tx_id: txId,
    trace_id: TRACE_ID,
    span_id: 'a1b2c3d4e5f60718',
    parent_span_id: null,
    app: { app_id: 1, name: u('order-api'), env: u('prod') },
    instance: { instance_id: inst?.id ?? 103, name: u(inst?.name ?? '') },
    kind: 'HTTP',
    service: u('POST /api/v1/orders/checkout'),
    service_id: bigId(2),
    url: u('/api/v1/orders/checkout?channel=APP_IOS&promotionCode=WINTER2026_VIP_BLACKFRIDAY'),
    http_method: u('POST'),
    http_status: 500,
    ts,
    elapsed_ms: 4_818,
    error: true,
    error_class: u('org.springframework.web.client.ResourceAccessException'),
    error_class_id: bigId(401),
    error_group_id: bigId(302),
    version: u(PRIMARY.version),
    thread: u('http-nio-8080-exec-37'),
    cpu_time_ms: 182,
    alloc_bytes: 48_234_496,
    measured: { cpu: true, alloc: true },
    sql: { count: 26, time_ms: 318, wait_ms: 184 },
    ext: { count: 2, time_ms: 4_068 },
    remote_ip: '211.234.10.0',
    ip_mode: 'masked',
    user_id: u('member-100234'),
    user_id_mode: 'plain',
    request_id: u('req-7f3a9c2e-1b44-4d8a-9e51-0c6b2f8d1a77'),
    headers: {
      'X-Request-Id': u('req-7f3a9c2e-1b44-4d8a-9e51-0c6b2f8d1a77'),
      'User-Agent': u('ShopApp/5.12.0 (iPhone; iOS 18.1; Scale/3.00)'),
      'X-Forwarded-For': u('211.234.10.0'),
      Accept: u('application/json'),
    },
    caller: null,
    profile: {
      state: 'captured',
      steps_pending: false,
      retention_exceeded: false,
      steps,
      self_time_ms: 412,
      self_time_ratio: 0.085,
      step_truncated: false,
      total_steps: steps.length + 20,
      params_mode: 'masked',
    },
    flags: {
      dispatch_count: 0,
      jdbc_issues: [],
      incoming_trace: false,
      late: false,
      leaked: false,
      streaming: false,
      summarized: false,
      timeout: true,
      virtual_thread: false,
    },
    links: { trace: `/traces/${TRACE_ID}?ts=${ts}`, logs: `/apps/1/logs?tx=${txId}` },
    lookup: 'ts_hint',
    duplicates: [],
  };
}

function baseline(request: MockRequest): Schemas['TransactionBaseline'] {
  return {
    tx_id: request.params.txId ?? TX_ID,
    service: u('POST /api/v1/orders/checkout'),
    service_id: bigId(2),
    service_count: 18_420,
    service_p50_ms: 512,
    service_p95_ms: 1_240,
    percentile_of_this: 99.4,
    sample_normal_tx_id: bigId(9100),
    sample_normal_ts: iso(NOW - 9 * MINUTE),
    sample_same_instance: true,
    from: iso(NOW - 25 * HOUR),
    to: iso(NOW - MINUTE),
  };
}

function trace(): Schemas['Trace'] {
  const ts0 = NOW - 7 * MINUTE;
  const node = (
    tx: number,
    app: AppDef,
    inst: number,
    service: string,
    offset: number,
    elapsed: number,
    parent: number | null,
    status = 200,
    error = false,
  ): Schemas['TraceNode'] => ({
    tx_id: bigId(tx),
    app: u(app.name),
    app_id: app.id,
    env: u(app.env),
    service: u(service),
    service_id: bigId(tx + 50),
    instance: u(app.instances[inst]?.name ?? ''),
    instance_id: app.instances[inst]?.id ?? 1,
    ts: iso(ts0 + offset),
    elapsed_ms: elapsed,
    status,
    error,
    version: u(app.version),
    parent_tx_id: parent === null ? null : bigId(parent),
    caller_step: parent === null ? null : { elapsed_ms: elapsed + 14, network_wait_ms: 14 },
    profile_state: 'captured',
    restricted: false,
  });
  return {
    trace_id: TRACE_ID,
    root_tx_id: TX_ID,
    nodes: [
      node(9001, PRIMARY, 2, 'POST /api/v1/orders/checkout', 0, 4_818, null, 500, true),
      node(9002, appById(11), 0, 'POST /internal/coupons/{couponId}/validate', 120, 148, 9001),
      node(9003, appById(9), 1, 'POST /api/v1/stocks/{sku}/reserve', 4_502, 54, 9001),
      node(
        9004,
        appById(2),
        0,
        'POST /api/v1/payments/{paymentKey}/confirm',
        482,
        4_002,
        9001,
        504,
        true,
      ),
      node(9005, appById(8), 2, 'POST /internal/notifications/order-events', 4_700, 22, 9001),
      node(9006, appById(3), 4, 'GET /internal/members/{memberId}/grade', 132, 9, 9002),
    ],
    external_nodes: [
      {
        caller_tx_id: bigId(9004),
        host: u('https://api.tosspayments.com:443'),
        path_pattern: u('/v1/payments/{paymentKey}/confirm'),
        elapsed_ms: 3_980,
        status: null,
        error: true,
      },
    ],
    missing: [{ tx_id: bigId(9007), parent_tx_id: bigId(9005), reason: 'not_yet_collected' }],
    critical_path: [bigId(9001), bigId(9004)],
    window: { basis: 'ts_hint', from: iso(ts0 - HOUR), to: iso(ts0 + HOUR) },
  };
}

// ---------------------------------------------------------------------------------------------
// Logs (also used by the trace and transaction screens)

const LOG_MESSAGES: readonly [Schemas['LogRow']['level'], string, string][] = [
  [
    'ERROR',
    'c.e.order.payment.TossPaymentClient',
    'Payment confirm failed: paymentKey=tgen_20261204142958Kx7, orderId=20261204-000123, elapsed=4010ms (read timeout 4000ms)',
  ],
  [
    'WARN',
    'com.zaxxer.hikari.pool.HikariPool',
    'HikariPool-1 - Thread starvation or clock leap detected (housekeeper delta=1m2s).',
  ],
  [
    'INFO',
    'c.e.order.application.CheckoutFacade',
    '주문 생성 완료 orderId=20261204-000124 memberId=member-100877 amount=128,400원 items=3',
  ],
  ['INFO', 'o.s.web.servlet.DispatcherServlet', 'Completed initialization in 2 ms'],
  [
    'WARN',
    'c.e.order.coupon.CouponValidator',
    '쿠폰 사용 기간 만료로 할인 적용 제외 couponId=WINTER2026_VIP validUntil=2026-11-30T23:59:59+09:00',
  ],
  [
    'ERROR',
    'c.e.common.web.GlobalExceptionHandler',
    'Unhandled exception on POST /api/v1/orders/checkout: org.springframework.web.client.ResourceAccessException: I/O error on POST request for "https://api.tosspayments.com/v1/payments/tgen_20261204142958Kx7/confirm": Read timed out',
  ],
  [
    'INFO',
    'c.e.order.delivery.TrackingSyncJob',
    'Synced 1,284 delivery tracking events from CJ대한통운 in 3.2s (skipped 12 duplicates)',
  ],
  ['INFO', 'c.e.order.api.OrderController', 'GET /api/v1/orders/20261204-000098 200 OK 31ms'],
];

export function logRows(count: number, appId = 1): Schemas['LogRow'][] {
  const app = appById(appId);
  return Array.from({ length: count }, (_, i) => {
    const [level, logger, message] = LOG_MESSAGES[i % LOG_MESSAGES.length] ??
      LOG_MESSAGES[0] ?? ['INFO', '', ''];
    const inst = app.instances[i % app.instances.length] ?? app.instances[0];
    const error = level === 'ERROR';
    const mdc: Schemas['LogRow']['mdc'] = {};
    if (i % 3 === 0) {
      mdc.requestId = u(`req-${String(7_000 + i)}`);
      mdc.memberId = u('member-100234');
    }
    return {
      ts: iso(NOW - i * 23_000 - (i % 7) * 1_000),
      level,
      logger: u(logger),
      message: u(message),
      thread: u(i % 4 === 0 ? 'scheduling-1' : `http-nio-8080-exec-${String(10 + (i % 40))}`),
      app_id: app.id,
      env: u(app.env),
      instance: u(inst?.name ?? ''),
      instance_id: inst?.id ?? 1,
      exception_class: error ? u('org.springframework.web.client.ResourceAccessException') : null,
      stack: error ? u(SAMPLE_STACK.join('\n')) : null,
      tx_id: i % 3 === 0 ? bigId(20_000 + i) : null,
      trace_id: i % 3 === 0 ? TRACE_ID : null,
      mdc,
      truncated: false,
      source: u('java'),
      host_entity_id: null,
      host: null,
      file: null,
      attributes: {},
    };
  });
}

// ---------------------------------------------------------------------------------------------
// Active transactions

function active(request: MockRequest): Schemas['ActiveTransactions'] {
  const app = appById(num(request, 'appId'));
  const states = ['SQL', 'HTTP', 'METHOD', 'DBC', 'SQL', 'METHOD', 'HTTP', 'SQL'];
  const r = rng(hash('active'));
  const live = app.instances.filter((i) => i.state !== 'DOWN');
  const items: Schemas['ActiveTransaction'][] = Array.from({ length: 34 }, (_, i) => {
    const svc = SERVICES[i % SERVICES.length] ?? SERVICES[0];
    const inst = live[i % live.length] ?? live[0];
    const elapsed = Math.round(i < 4 ? 9_000 + r() * 40_000 : r() * r() * 7_000 + 40);
    const state = states[i % states.length] ?? 'METHOD';
    return {
      tx_id: bigId(30_000 + i),
      instance_id: inst?.id ?? 1,
      service: u(svc?.name ?? ''),
      service_id: svc?.id ?? null,
      elapsed_ms: elapsed,
      state,
      state_detail:
        state === 'SQL'
          ? u(SQLS[i % SQLS.length]?.text ?? '')
          : state === 'HTTP'
            ? u(HOSTS[i % HOSTS.length]?.host ?? '')
            : state === 'DBC'
              ? u('HikariPool-1 (waiting for connection)')
              : null,
      thread: u(
        i % 9 === 4
          ? `VirtualThread[#${String(4100 + i)}]/runnable@ForkJoinPool-1-worker-3`
          : `http-nio-8080-exec-${String(i + 3)}`,
      ),
      virtual_thread: i % 9 === 4,
      user_id: i % 4 === 0 ? null : u(`member-${String(100_100 + i * 13)}`),
      user_id_mode: 'plain',
      remote_ip: `211.234.${String(10 + i)}.0`,
      ip_mode: 'masked',
      kind: i === 7 ? 'BATCH' : 'HTTP',
      started_at: iso(NOW - elapsed),
    };
  });
  items.sort((a, b) => b.elapsed_ms - a.elapsed_ms);
  return {
    snapshot_at: iso(NOW - 2_000),
    default_thresholds_ms: [1000, 3000, 8000],
    items,
    per_instance: app.instances.map((inst) => {
      const own = items.filter((it) => it.instance_id === inst.id);
      const buckets = [0, 0, 0, 0];
      for (const it of own) {
        const band =
          it.elapsed_ms < 1000 ? 0 : it.elapsed_ms < 3000 ? 1 : it.elapsed_ms < 8000 ? 2 : 3;
        buckets[band] = (buckets[band] ?? 0) + 1;
      }
      return {
        instance_id: inst.id,
        name: u(inst.name),
        state: inst.state,
        count: own.length,
        buckets,
        max_elapsed_ms: own.length === 0 ? null : Math.max(...own.map((it) => it.elapsed_ms)),
        snapshot_at: inst.state === 'DOWN' ? null : iso(NOW - 2_000),
        truncated: false,
      };
    }),
  };
}

// ---------------------------------------------------------------------------------------------
// Application map

function appMap(request: MockRequest, global: boolean): Schemas['AppMap'] {
  const center = global ? null : num(request, 'appId');
  const appNode = (app: AppDef, calls: number): Schemas['AppMapNode'] => ({
    id: `app:${String(app.id)}`,
    type: 'app',
    app_id: app.id,
    name: u(app.name),
    env: u(app.env),
    status: appState(app),
    db_id: null,
    vendor: null,
    host_id: null,
    hosts: [],
    instrumented: true,
    calls,
    calls_per_min: round(calls / 60, 1),
    tps: app.tps,
    p95_ms: app.p95,
    error_rate: app.errorRate,
    timeout_rate: null,
    sql_time_ms: null,
    estimated: false,
  });
  const ids = global ? [1, 2, 3, 8, 9, 10, 11] : [1, 2, 3, 8, 9, 11];
  const nodes: Schemas['AppMapNode'][] = ids.map((id) => appNode(appById(id), 40_000 + id * 3_000));
  DBS.forEach((db, i) => {
    nodes.push({
      id: `db:${db.db_id}`,
      type: 'db',
      app_id: null,
      name: db.target,
      env: null,
      status: null,
      db_id: db.db_id,
      vendor: db.vendor,
      host_id: null,
      hosts: [],
      instrumented: false,
      calls: 210_000 - i * 60_000,
      calls_per_min: 3_500 - i * 1_000,
      tps: null,
      p95_ms: [48, 210, 6_240][i] ?? 10,
      error_rate: [0, 0, 0.004][i] ?? 0,
      timeout_rate: null,
      sql_time_ms: 410_000 - i * 90_000,
      estimated: true,
    });
  });
  HOSTS.slice(0, 3).forEach((h) => {
    nodes.push({
      id: `ext:${h.id}`,
      type: 'external',
      app_id: null,
      name: u(h.host),
      env: null,
      status: null,
      db_id: null,
      vendor: null,
      host_id: h.id,
      hosts: [u(h.host)],
      instrumented: false,
      calls: Math.round(h.share * 90_000),
      calls_per_min: round(h.share * 1_500, 1),
      tps: null,
      p95_ms: h.p95,
      error_rate: h.errors / 2_000,
      timeout_rate: h.timeouts / 2_000,
      sql_time_ms: null,
      estimated: true,
    });
  });
  const edge = (
    from: string,
    to: string,
    calls: number,
    p95: number,
    err: number,
    basis: 'client' | 'trace' = 'trace',
  ): Schemas['AppMapEdge'] => ({
    from,
    to,
    basis,
    calls,
    calls_per_min: round(calls / 60, 1),
    avg_ms: round(p95 * 0.4),
    p95_ms: p95,
    error_rate: err,
    timeout_rate: basis === 'client' ? err / 2 : null,
    time_share: basis === 'client' ? 0.12 : null,
    estimated: basis === 'client',
  });
  const edges: Schemas['AppMapEdge'][] = [
    edge('app:1', 'app:2', 18_200, 1_940, 0.067),
    edge('app:1', 'app:9', 74_000, 64, 0.001),
    edge('app:1', 'app:11', 31_000, 152, 0.003),
    edge('app:1', 'app:8', 9_800, 22, 0),
    edge('app:11', 'app:3', 31_000, 9, 0),
    edge('app:1', `db:${DBS[0]?.db_id ?? ''}`, 210_000, 48, 0, 'client'),
    edge('app:3', `db:${DBS[1]?.db_id ?? ''}`, 150_000, 210, 0, 'client'),
    edge('app:2', `ext:${HOSTS[0]?.id ?? ''}`, 19_800, 1_940, 0.041, 'client'),
    edge('app:1', `ext:${HOSTS[2]?.id ?? ''}`, 6_300, 320, 0, 'client'),
  ];
  if (global) {
    edges.push(edge('app:10', `db:${DBS[2]?.db_id ?? ''}`, 90_000, 6_240, 0.004, 'client'));
    edges.push(edge('app:1', 'app:10', 1_200, 3_420, 0.018));
  }
  return {
    center_app_id: center,
    depth: global ? null : 1,
    env: u('prod'),
    nodes,
    edges,
    nodes_total: nodes.length,
    range_minutes: 60,
    trace_window: { from: iso(NOW - HOUR), to: iso(NOW) },
  };
}

// ---------------------------------------------------------------------------------------------
// Statistics

function statsDelta(i: number): Schemas['StatsDelta'] {
  return {
    count: [0.12, -0.04, 0.31, null, 1.8, -0.22][i % 6] ?? null,
    p95_ms: [0.08, 0.41, -0.12, 0.02, null, 0.9][i % 6] ?? null,
    error_rate: [0.001, 0, -0.004, 0.012, null, 0][i % 6] ?? null,
  };
}

function serviceStats(request: MockRequest): Schemas['ServiceStats'][] {
  const app = appById(num(request, 'appId'));
  const total = Math.round((app.tps ?? 50) * 3_600);
  const withDelta = request.query.get('compare_prev') === 'true';
  return SERVICES.map((s, i) => {
    const count = Math.max(3, Math.round(total * s.share));
    const avg = round(s.p95 * 0.42);
    return {
      service_id: s.id,
      service: u(s.name),
      count,
      sum_ms: Math.round(count * avg),
      avg_ms: avg,
      p50_ms: round(s.p95 * 0.3),
      p95_ms: s.p95,
      p99_ms: round(s.p95 * 2.4),
      max_ms: round(s.p95 * 9.2),
      errors: Math.round(count * s.errorRate),
      error_rate: s.errorRate,
      apdex: round(Math.max(0.41, 1 - s.p95 / 9_000 - s.errorRate * 3), 2),
      sql_time_ratio: round(0.12 + (i % 5) * 0.11, 2),
      ext_time_ratio: s.name.includes('payments') ? 0.83 : round((i % 4) * 0.07, 2),
      ...(withDelta ? { delta: statsDelta(i) } : {}),
    };
  }).sort((a, b) => b.sum_ms - a.sum_ms);
}

function series(
  seed: string,
  g: Grid,
  base: number,
  p95: number,
  err: number,
  extra = false,
): Schemas['StatsSeries'] {
  const n = g.ts.length;
  const spike = { at: Math.floor(n * 0.62), width: 6, factor: 2.1 };
  return {
    ts: g.ts,
    count: wave(`${seed}c`, n, base, { digits: 0 }),
    avg_ms: wave(`${seed}a`, n, p95 * 0.42, { spike, digits: 0 }),
    p95_ms: wave(`${seed}p`, n, p95, { spike, digits: 0 }),
    p99_ms: wave(`${seed}q`, n, p95 * 2.3, { spike, digits: 0 }),
    errors: wave(`${seed}e`, n, base * err, { spike, noise: 0.7, digits: 0, min: 0 }),
    error_rate: wave(`${seed}r`, n, err, { spike, noise: 0.6, digits: 4, min: 0 }),
    ...(extra
      ? {
          timeouts: wave(`${seed}t`, n, 0.4, { noise: 1, digits: 0, min: 0 }),
          connect_failures: wave(`${seed}f`, n, 0.1, { noise: 1, digits: 0, min: 0 }),
        }
      : {}),
  };
}

function breakdown(names: readonly [string, string][], total: number): Schemas['StatsBreakdown'][] {
  return names.map(([id, name], i) => {
    const share = round(1 / (i + 1.6), 3);
    return {
      id,
      name: u(name),
      count: Math.round(total * share),
      share,
      avg_ms: 120 + i * 30,
      p95_ms: 410 + i * 120,
      errors: i * 3,
    };
  });
}

function serviceDetail(request: MockRequest): Schemas['ServiceDetail'] {
  const app = appById(num(request, 'appId'));
  const svc = SERVICES.find((s) => s.id === request.params.serviceId) ?? SERVICES[1] ?? SERVICES[0];
  const g = gridOfQuery(request.query);
  const total = 18_420;
  return {
    service_id: svc?.id ?? '1',
    service: u(svc?.name ?? ''),
    series: series(
      `svc${svc?.id ?? ''}`,
      g,
      total / g.ts.length,
      svc?.p95 ?? 200,
      svc?.errorRate ?? 0,
    ),
    by_instance: breakdown(
      app.instances.map((i) => [String(i.id), i.name]),
      total,
    ),
    by_version: breakdown(
      [
        [bigId(500), app.version],
        [bigId(501), '2026.12.01+build.1817'],
        [bigId(502), '2026.11.27-hotfix1'],
      ],
      total,
    ),
    top_sql: breakdown(
      SQLS.slice(0, 5).map((s) => [s.id, s.text]),
      total * 3,
    ),
    top_external: breakdown(
      HOSTS.slice(0, 3).map((h) => [h.id, h.host]),
      total,
    ),
    top_error_groups: breakdown(
      ERRORS.slice(0, 4).map((e) => [e.id, `${e.cls}: ${e.message}`]),
      400,
    ),
    raw_window: { from: iso(NOW - 3 * DAY), to: iso(NOW) },
  };
}

function sqlStats(request: MockRequest): Schemas['SqlStats'][] {
  const app = appById(num(request, 'appId'));
  const total = Math.round((app.tps ?? 50) * 3_600 * 3.2);
  const withDelta = request.query.get('compare_prev') === 'true';
  return SQLS.map((s, i) => {
    const count = Math.max(4, Math.round(total * s.share));
    const avg = round(s.p95 * 0.38, 1);
    return {
      sql_id: s.id,
      sql_normalized: u(s.text),
      sql_truncated: s.text.length > 300,
      db: DBS[s.db] ?? (DBS[0] as Schemas['DbTarget']),
      count,
      sum_ms: Math.round(count * avg),
      avg_ms: avg,
      p50_ms: round(s.p95 * 0.25, 1),
      p95_ms: s.p95,
      p99_ms: round(s.p95 * 2.1),
      max_ms: round(s.p95 * 11),
      errors: s.errors,
      exec_ms: Math.round(count * avg * 0.86),
      fetch_ms: Math.round(count * avg * 0.14),
      fetch_rows: count * (i % 3 === 0 ? 14 : 1),
      estimated: i % 4 === 1,
      ...(withDelta ? { delta: statsDelta(i) } : {}),
    };
  }).sort((a, b) => b.sum_ms - a.sum_ms);
}

function sqlDetail(request: MockRequest): Schemas['SqlDetail'] {
  const app = appById(num(request, 'appId'));
  const sql = SQLS.find((s) => s.id === request.params.sqlId) ?? SQLS[0];
  const g = gridOfQuery(request.query);
  const stat = sqlStats(request).find((s) => s.sql_id === sql?.id) ?? sqlStats(request)[0];
  return {
    sql_id: sql?.id ?? '1',
    sql_normalized: u(sql?.text ?? ''),
    sql_text: u(sql?.text ?? ''),
    sql_truncated: false,
    norm_version: 2,
    count: stat?.count ?? 0,
    estimated: false,
    exec_ms_total: stat?.exec_ms ?? 0,
    fetch_ms_total: stat?.fetch_ms ?? 0,
    wait_ms_total: 18_204,
    series: series(
      `sql${sql?.id ?? ''}`,
      g,
      (stat?.count ?? 100) / g.ts.length,
      sql?.p95 ?? 20,
      0.0004,
    ),
    by_db: stat === undefined ? [] : [stat],
    by_instance: breakdown(
      app.instances.map((i) => [String(i.id), i.name]),
      stat?.count ?? 1,
    ),
    by_service: breakdown(
      SERVICES.slice(0, 5).map((s) => [s.id, s.name]),
      stat?.count ?? 1,
    ),
    related_tx: { items: relatedTx(8), note: 'slowest_in_raw_window' },
    raw_window: { from: iso(NOW - 3 * DAY), to: iso(NOW) },
  };
}

function relatedTx(n: number): Schemas['RelatedTransaction'][] {
  return Array.from({ length: n }, (_, i) => {
    const svc = SERVICES[i % SERVICES.length] ?? SERVICES[0];
    return {
      tx_id: bigId(40_000 + i),
      ts: iso(NOW - i * 410_000),
      service: u(svc?.name ?? ''),
      service_id: svc?.id ?? '1',
      instance_id: PRIMARY.instances[i % PRIMARY.instances.length]?.id ?? 101,
      elapsed_ms: 9_840 - i * 870,
    };
  });
}

function externalStats(request: MockRequest): Schemas['ExternalStats'][] {
  const withDelta = request.query.get('compare_prev') === 'true';
  return HOSTS.map((h, i) => {
    const count = Math.round(h.share * 120_000);
    const avg = round(h.p95 * 0.4);
    return {
      host_id: h.id,
      host: u(h.host),
      path_pattern: h.path === null ? null : u(h.path),
      count,
      sum_ms: count * avg,
      avg_ms: avg,
      p50_ms: round(h.p95 * 0.3),
      p95_ms: h.p95,
      p99_ms: round(h.p95 * 1.9),
      max_ms: round(h.p95 * 4),
      errors: h.errors,
      timeouts: h.timeouts,
      connect_failures: i === 4 ? 3 : 0,
      estimated: i === 1,
      ...(withDelta ? { delta: statsDelta(i) } : {}),
    };
  });
}

function externalDetail(request: MockRequest): Schemas['ExternalDetail'] {
  const h = HOSTS.find((x) => x.id === request.params.hostId) ?? HOSTS[0];
  const g = gridOfQuery(request.query);
  return {
    host_id: h?.id ?? '201',
    host: u(h?.host ?? ''),
    estimated: false,
    series: series(`ext${h?.id ?? ''}`, g, 450, h?.p95 ?? 200, 0.02, true),
    by_service: breakdown(
      SERVICES.slice(1, 5).map((s) => [s.id, s.name]),
      26_400,
    ),
    related_tx: { items: relatedTx(6), note: 'slowest_in_raw_window' },
    raw_window: { from: iso(NOW - 3 * DAY), to: iso(NOW) },
  };
}

function errorGroup(
  e: (typeof ERRORS)[number],
  i: number,
  withDelta: boolean,
): Schemas['ErrorGroup'] {
  return {
    group_id: e.id,
    error_class: u(e.cls),
    message_pattern: u(e.message),
    top_frame: u(e.frame),
    count: e.count,
    first_seen: iso(NOW - (e.isNew ? 2 * HOUR : 9 * DAY)),
    first_seen_ever: iso(NOW - (e.isNew ? 2 * HOUR : 40 * DAY)),
    last_seen: iso(NOW - (i + 1) * 3 * MINUTE),
    is_new: e.isNew,
    regressed: e.regressed,
    status: e.regressed ? 'open' : e.status,
    issue:
      e.status === 'open' && !e.regressed
        ? null
        : {
            stored_status: e.status,
            resolved_in_version: e.status === 'resolved' ? u('2026.11.27-hotfix1') : null,
            note: u(
              e.status === 'ignored'
                ? 'Expected under concurrent cart edits; client retries.'
                : '결제 상태 검증 순서 수정 (ORDER-4127)',
            ),
            changed_by_name: u('lee.seoyeon'),
            changed_at: iso(NOW - 6 * DAY),
          },
    services: breakdown(
      SERVICES.slice(i % 3, (i % 3) + 2).map((s) => [s.id, s.name]),
      e.count,
    ),
    versions: [
      { version: u(PRIMARY.version), version_id: bigId(500) },
      { version: u('2026.12.01+build.1817'), version_id: bigId(501) },
    ],
    ...(withDelta
      ? {
          delta: {
            count: [0.4, null, 2.1, -0.3, 0, 0.12, null][i] ?? null,
            p95_ms: null,
            error_rate: null,
          },
        }
      : {}),
  };
}

function errorGroups(request: MockRequest): Schemas['ErrorGroup'][] {
  const withDelta = request.query.get('compare_prev') === 'true';
  return ERRORS.map((e, i) => errorGroup(e, i, withDelta));
}

function errorDetail(request: MockRequest): Schemas['ErrorGroupDetail'] {
  const app = appById(num(request, 'appId'));
  const i = Math.max(
    0,
    ERRORS.findIndex((e) => e.id === request.params.groupId),
  );
  const e = ERRORS[i] ?? ERRORS[1];
  const g = gridOfQuery(request.query);
  if (e === undefined) {
    throw new Error('no error groups');
  }
  return {
    group: errorGroup(e, i, false),
    sample_stack: SAMPLE_STACK.map((l) => u(l)),
    series: series(`err${e.id}`, g, e.count / g.ts.length, 1_900, 1),
    by_version: breakdown(
      [
        [bigId(500), app.version],
        [bigId(501), '2026.12.01+build.1817'],
      ],
      e.count,
    ),
    by_instance: breakdown(
      app.instances.map((x) => [String(x.id), x.name]),
      e.count,
    ),
    by_service: breakdown(
      SERVICES.slice(1, 4).map((s) => [s.id, s.name]),
      e.count,
    ),
    recent_tx: relatedTx(10),
    history: [
      {
        status: 'resolved',
        resolved_in_version: u('2026.11.27-hotfix1'),
        note: u('결제 상태 검증 순서 수정 (ORDER-4127)'),
        changed_by_name: u('lee.seoyeon'),
        changed_at: iso(NOW - 6 * DAY),
      },
      {
        status: 'open',
        resolved_in_version: null,
        note: null,
        changed_by_name: u('kim.minjun'),
        changed_at: iso(NOW - 12 * DAY),
      },
    ],
    raw_window: { from: iso(NOW - 3 * DAY), to: iso(NOW) },
  };
}

function search(request: MockRequest): Schemas['SearchResult'] {
  const q = request.query.get('q') ?? '';
  const matches: Schemas['SearchMatch'][] = [];
  if (q !== '') {
    for (const [i, s] of SERVICES.entries()) {
      if (i < 6) {
        matches.push({
          type: 'service',
          label: u(s.name),
          score: 1 - i * 0.1,
          target: {
            route: '/apps/:appId/services/:serviceId',
            params: { appId: u('1'), serviceId: u(s.id) },
          },
        });
      }
    }
    for (const [i, s] of SQLS.entries()) {
      if (i < 3) {
        matches.push({
          type: 'sql',
          label: u(s.text),
          score: 0.5 - i * 0.1,
          target: { route: '/apps/:appId/sql/:sqlId', params: { appId: u('1'), sqlId: u(s.id) } },
        });
      }
    }
    for (const inst of PRIMARY.instances.slice(0, 3)) {
      matches.push({
        type: 'instance',
        label: u(inst.name),
        score: 0.3,
        target: { route: '/instances/:instanceId', params: { instanceId: u(String(inst.id)) } },
      });
    }
  }
  return { type: request.query.get('type') ?? 'text', matches };
}

/** The monitoring routes. */
export function apmRoutes(session: SessionOptions): Route[] {
  const me = (): Schemas['MeResponse'] => {
    const roles: Schemas['MeResponse']['roles'] = [session.role];
    return {
      user: {
        id: 'u-0001',
        username: u(session.role === 'admin' ? 'admin' : `${session.role}-kim`),
        roles,
        permissions: ['pii.view'],
      },
      roles,
      permissions: ['pii.view'],
      kiosk_allowed: false,
      must_change_password: false,
      session_expires_at: iso(NOW + 8 * HOUR),
      app_access: { scope: 'all', apps: [], groups: [] },
    };
  };
  return [
    route('GET /api/v1/auth/csrf', () => ({
      ...ok({ csrf_token: 'design-review-csrf' }),
      headers: { 'Set-Cookie': 'argos_csrf=design-review-csrf; Path=/; SameSite=Strict' },
    })),
    route('GET /api/v1/auth/me', () =>
      session.signedIn ? ok(me()) : failure(401, 'unauthenticated'),
    ),
    route('POST /api/v1/auth/refresh', () =>
      session.signedIn
        ? ok({ session_expires_at: iso(NOW + 8 * HOUR) })
        : failure(401, 'unauthenticated'),
    ),
    route('GET /api/v1/setup/status', () =>
      ok({ needs_setup: session.needsSetup, demo_mode: false, server_version: '0.1.0' }),
    ),
    route('GET /api/v1/apps', () => ok(APPS.map(appBody), { total: APPS.length })),
    route('GET /api/v1/apps/{appId}', (r) => ok(appBody(appById(num(r, 'appId'))))),
    route('GET /api/v1/overview', () =>
      ok(overview(), { source: '1m', from: iso(NOW - HOUR), to: iso(NOW) }),
    ),
    route('GET /api/v1/overview/alerts', () => ok(firingAlerts())),
    route('GET /api/v1/server/health', () => ok(serverHealth())),
    route('GET /api/v1/apps/{appId}/dashboard', (r) => {
      const g = gridOfQuery(r.query);
      return ok(dashboard(r), {
        from: iso(g.from),
        to: iso(g.to),
        source: g.to - g.from > 6 * HOUR ? '1m' : 'raw',
        slow_threshold_ms: 3000,
      });
    }),
    route('GET /api/v1/apps/{appId}/instances/compare', (r) => ok(compare(r))),
    route('GET /api/v1/apps/{appId}/collection-health', (r) => ok(collectionHealth(r))),
    route('GET /api/v1/apps/{appId}/events', (r) => {
      const { from, to } = rangeOf(r.query);
      return ok(appEvents(appById(num(r, 'appId')), from, to));
    }),
    route('GET /api/v1/apps/{appId}/xlog', (r) => ({ status: 200, body: xlog(r) })),
    route('POST /api/v1/apps/{appId}/xlog/summary', () => ok(xlogSummary())),
    route('POST /api/v1/apps/{appId}/transactions/search', (r) =>
      ok(searchRows(r), { total: 60, shown: 60, next_cursor: 'cursor-2' }),
    ),
    route('GET /api/v1/transactions/{txId}', (r) => ok(transaction(r), { source: 'raw' })),
    route('GET /api/v1/transactions/{txId}/baseline', (r) => ok(baseline(r))),
    route('GET /api/v1/traces/{traceId}', () => ok(trace())),
    route('GET /api/v1/traces/{traceId}/logs', () => ok(logRows(12))),
    route('GET /api/v1/apps/{appId}/active', (r) => ok(active(r))),
    route('GET /api/v1/apps/{appId}/map', (r) => ok(appMap(r, false))),
    route('GET /api/v1/map', (r) => ok(appMap(r, true))),
    route('GET /api/v1/apps/{appId}/services/stats', (r) =>
      ok(serviceStats(r), { source: '1m', total: SERVICES.length }),
    ),
    route('GET /api/v1/apps/{appId}/services/{serviceId}', (r) =>
      ok(serviceDetail(r), { source: '1m' }),
    ),
    route('GET /api/v1/apps/{appId}/sql/stats', (r) =>
      ok(sqlStats(r), { source: '1m', total: SQLS.length }),
    ),
    route('GET /api/v1/apps/{appId}/sql/{sqlId}', (r) => ok(sqlDetail(r), { source: '1m' })),
    route('GET /api/v1/apps/{appId}/external/stats', (r) => ok(externalStats(r), { source: '1m' })),
    route('GET /api/v1/apps/{appId}/external/{hostId}', (r) =>
      ok(externalDetail(r), { source: '1m' }),
    ),
    route('GET /api/v1/apps/{appId}/errors/groups', (r) => ok(errorGroups(r), { source: '1m' })),
    route('GET /api/v1/apps/{appId}/errors/groups/{groupId}', (r) =>
      ok(errorDetail(r), { source: '1m' }),
    ),
    route('GET /api/v1/search', (r) => ok(search(r))),
  ];
}

export { TRACE_ID, TX_ID, instanceById };
