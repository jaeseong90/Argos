// SPDX-License-Identifier: Apache-2.0
//
// Instance answers of the design review harness: instances, metric series, effective
// configuration, remote commands and their results (thread dumps, diagnostics), GC events, crash
// reports, heap dumps, profiling sessions, and the log search of an application (docs/14 §4.10).
import { logRows } from './apm';
import { accepted, num, ok, route, type MockRequest, type Route } from './http';
import {
  APPS,
  appById,
  DAY,
  gridOfQuery,
  hash,
  HOUR,
  instanceById,
  iso,
  MINUTE,
  NOW,
  rng,
  round,
  u,
  USERS,
  wave,
  type InstanceDef,
  type Schemas,
} from './world';

function instanceBody(inst: InstanceDef): Schemas['Instance'] {
  const app = appById(inst.appId);
  const down = inst.state === 'DOWN';
  const seen = down ? NOW - 2 * HOUR : inst.state === 'STALE' ? NOW - 95_000 : NOW - 3_000;
  return {
    instance_id: inst.id,
    app: { app_id: app.id, name: u(app.name), env: u(app.env) },
    name: u(inst.name),
    host: u(inst.host),
    pid: 4_242 + inst.id,
    state: inst.state,
    agent_version: u(inst.id % 5 === 0 ? '0.0.9' : '0.1.0'),
    compat: inst.id % 5 === 0 ? 'outdated' : 'ok',
    config_hash: u('a1b2c3d4e5f6'),
    config_drift: inst.state === 'WARN',
    last_heartbeat_at: iso(seen),
    clock_skew_ms: inst.state === 'WARN' ? 2_340 : 12,
    drops_24h: inst.state === 'WARN' ? 14 : 0,
    modules_disabled: inst.state === 'WARN' ? [u('kafka-consumer')] : [],
    ip_mode: 'masked',
    user_id_mode: 'plain',
    query_string_mode: 'masked',
    sql_param_mode: 'masked',
    virtual_threads: inst.id % 2 === 0,
    cgroup: u('v2 (cpu 2.0, memory 4 GiB)'),
    jvm_version: u('21.0.5+11-LTS'),
    jvm_vendor: u('Eclipse Adoptium'),
    os: u('Linux 6.1.112-124.190.amzn2023.x86_64 amd64'),
    protocol_version: 1,
    remote_config_allow: [u('sampling.*'), u('log.level'), u('profiling.*')],
    started_at: iso(NOW - (inst.id % 7) * DAY - 3 * HOUR),
    connected_at: down ? null : iso(NOW - (inst.id % 7) * DAY - 3 * HOUR + 4_000),
    first_seen_at: iso(NOW - 60 * DAY),
    last_seen_at: iso(seen),
    archived_at: null,
    version: u(app.version),
  };
}

// ---------------------------------------------------------------------------------------------
// Metrics

interface SeriesDef {
  readonly metric: string;
  readonly labels?: Readonly<Record<string, string>>;
  readonly kind?: 'gauge' | 'counter';
  readonly unit?: string;
  readonly base: number;
  readonly flat?: boolean;
  readonly noise?: number;
}

const METRICS: readonly SeriesDef[] = [
  {
    metric: 'jvm_memory_used_bytes',
    labels: { area: 'heap' },
    base: 1.9e9,
    noise: 0.15,
    unit: 'bytes',
  },
  {
    metric: 'jvm_memory_max_bytes',
    labels: { area: 'heap' },
    base: 4_294_967_296,
    flat: true,
    unit: 'bytes',
  },
  { metric: 'jvm_memory_used_bytes', labels: { area: 'nonheap' }, base: 2.4e8, unit: 'bytes' },
  {
    metric: 'jvm_memory_max_bytes',
    labels: { area: 'nonheap' },
    base: -1,
    flat: true,
    unit: 'bytes',
  },
  {
    metric: 'jvm_memory_pool_used_bytes',
    labels: { pool: 'G1 Eden Space' },
    base: 8.4e8,
    noise: 0.5,
    unit: 'bytes',
  },
  {
    metric: 'jvm_memory_pool_used_bytes',
    labels: { pool: 'G1 Old Gen' },
    base: 1.02e9,
    unit: 'bytes',
  },
  {
    metric: 'jvm_memory_pool_used_bytes',
    labels: { pool: 'G1 Survivor Space' },
    base: 3.1e7,
    noise: 0.4,
    unit: 'bytes',
  },
  {
    metric: 'jvm_memory_pool_used_bytes',
    labels: { pool: 'Metaspace' },
    base: 1.9e8,
    unit: 'bytes',
  },
  {
    metric: 'jvm_memory_pool_max_bytes',
    labels: { pool: 'G1 Old Gen' },
    base: 4_294_967_296,
    flat: true,
    unit: 'bytes',
  },
  {
    metric: 'jvm_gc_pause_seconds_total',
    labels: { gc: 'G1 Young Generation' },
    kind: 'counter',
    base: 0.042,
    noise: 0.6,
    unit: 'seconds',
  },
  {
    metric: 'jvm_gc_pause_seconds_total',
    labels: { gc: 'G1 Old Generation' },
    kind: 'counter',
    base: 0.004,
    noise: 1,
    unit: 'seconds',
  },
  {
    metric: 'jvm_gc_collection_count_total',
    labels: { gc: 'G1 Young Generation' },
    kind: 'counter',
    base: 4,
    noise: 0.5,
  },
  {
    metric: 'jvm_gc_collection_count_total',
    labels: { gc: 'G1 Old Generation' },
    kind: 'counter',
    base: 0.1,
    noise: 1,
  },
  { metric: 'jvm_threads_live', base: 214 },
  { metric: 'jvm_threads_daemon', base: 188 },
  { metric: 'jvm_threads_peak', base: 241, flat: true },
  { metric: 'jvm_threads_virtual_started_total', kind: 'counter', base: 1_840, noise: 0.4 },
  { metric: 'jvm_classes_unloaded_total', kind: 'counter', base: 0, flat: true },
  { metric: 'process_cpu_usage_ratio', base: 0.37, unit: 'ratio' },
  { metric: 'system_cpu_usage_ratio', base: 0.52, unit: 'ratio' },
  { metric: 'container_cpu_limit_cores', base: 2, flat: true },
  { metric: 'container_memory_limit_bytes', base: 4_294_967_296, flat: true, unit: 'bytes' },
  { metric: 'system_memory_used_bytes', base: 3.1e9, unit: 'bytes' },
  { metric: 'system_memory_total_bytes', base: 4_294_967_296, flat: true, unit: 'bytes' },
  { metric: 'system_disk_used_bytes', labels: { mount: '/' }, base: 3.7e10, unit: 'bytes' },
  {
    metric: 'system_disk_total_bytes',
    labels: { mount: '/' },
    base: 5.37e10,
    flat: true,
    unit: 'bytes',
  },
  {
    metric: 'system_network_receive_bytes_total',
    labels: { device: 'eth0' },
    kind: 'counter',
    base: 4.2e7,
    unit: 'bytes',
  },
  {
    metric: 'system_network_transmit_bytes_total',
    labels: { device: 'eth0' },
    kind: 'counter',
    base: 9.8e7,
    unit: 'bytes',
  },
  { metric: 'process_open_fds', base: 412 },
  { metric: 'process_max_fds', base: 1_048_576, flat: true },
  { metric: 'tomcat_threads_busy', labels: { connector: 'http-nio-8080' }, base: 38, noise: 0.5 },
  { metric: 'tomcat_threads_current', labels: { connector: 'http-nio-8080' }, base: 120 },
  { metric: 'tomcat_threads_max', labels: { connector: 'http-nio-8080' }, base: 200, flat: true },
  { metric: 'tomcat_connections_current', labels: { connector: 'http-nio-8080' }, base: 314 },
  {
    metric: 'tomcat_connections_max',
    labels: { connector: 'http-nio-8080' },
    base: 8_192,
    flat: true,
  },
  { metric: 'jdbc_pool_active', labels: { pool: 'HikariPool-1' }, base: 17, noise: 0.5 },
  { metric: 'jdbc_pool_idle', labels: { pool: 'HikariPool-1' }, base: 3, noise: 0.5 },
  { metric: 'jdbc_pool_pending', labels: { pool: 'HikariPool-1' }, base: 2, noise: 1 },
  { metric: 'jdbc_pool_max', labels: { pool: 'HikariPool-1' }, base: 20, flat: true },
  { metric: 'jdbc_pool_active', labels: { pool: 'HikariPool-2' }, base: 4, noise: 0.5 },
  { metric: 'jdbc_pool_idle', labels: { pool: 'HikariPool-2' }, base: 6, noise: 0.5 },
  { metric: 'jdbc_pool_max', labels: { pool: 'HikariPool-2' }, base: 10, flat: true },
  {
    metric: 'argos_agent_dropped_total',
    labels: { queue: 'tx' },
    kind: 'counter',
    base: 0.3,
    noise: 1,
  },
  { metric: 'argos_agent_cpu_seconds_total', kind: 'counter', base: 0.6, noise: 0.3 },
  { metric: 'argos_agent_heap_bytes_estimated', base: 1.8e7 },
  { metric: 'argos_agent_stack_capture_seconds_total', kind: 'counter', base: 0.01, noise: 1 },
  {
    metric: 'argos_agent_module_errors_total',
    labels: { module: 'kafka-consumer' },
    kind: 'counter',
    base: 0.2,
    noise: 1,
  },
];

function seriesName(def: SeriesDef): string {
  const labels = Object.entries(def.labels ?? {}).map(([k, v]) => `${k}="${v}"`);
  return labels.length === 0 ? def.metric : `${def.metric}{${labels.join(',')}}`;
}

function brandedLabels(def: SeriesDef): Record<string, ReturnType<typeof u>> {
  return Object.fromEntries(Object.entries(def.labels ?? {}).map(([k, v]) => [k, u(v)]));
}

function metricNames(): Schemas['MetricName'][] {
  return METRICS.map((def) => ({
    name: u(seriesName(def)),
    metric: u(def.metric),
    labels: brandedLabels(def),
    kind: def.kind ?? 'gauge',
    unit: def.unit ?? null,
    last_seen_at: iso(NOW - 5_000),
  }));
}

function metrics(request: MockRequest): Schemas['InstanceMetrics'] {
  const g = gridOfQuery(request.query, 120);
  const wanted = new Set(request.query.getAll('names'));
  const n = g.ts.length;
  const list = METRICS.filter((def) => wanted.size === 0 || wanted.has(seriesName(def))).map(
    (def): Schemas['InstanceMetrics']['series'][number] => {
      const value =
        def.flat === true
          ? g.ts.map(() => def.base)
          : wave(seriesName(def), n, def.base, {
              noise: def.noise ?? 0.08,
              digits: def.base < 10 ? 3 : 0,
              min: 0,
              spike: { at: Math.floor(n * 0.62), width: 6, factor: 1.6 },
            });
      return {
        name: u(seriesName(def)),
        metric: u(def.metric),
        labels: brandedLabels(def),
        kind: def.kind ?? 'gauge',
        unit: def.unit ?? null,
        ts: g.ts,
        value,
        min: value.map((v) => (v === null ? null : round(v * 0.9, 3))),
        max: value.map((v) => (v === null ? null : round(v * 1.1, 3))),
      };
    },
  );
  return { ts: g.ts, series: list };
}

function gcEvents(): Schemas['GcEvents'] {
  const r = rng(hash('gc'));
  const events: Schemas['GcEvent'][] = Array.from({ length: 40 }, (_, i) => {
    const major = i % 13 === 5;
    const before = 2.6e9 + r() * 6e8;
    const after = major ? 9.1e8 : before - 7e8 - r() * 2e8;
    return {
      gc_id: 18_400 + i,
      ts: iso(NOW - i * 87_000),
      gc: u(major ? 'G1 Old Generation' : 'G1 Young Generation'),
      gc_type: u(major ? 'Pause Full' : 'Pause Young (Normal)'),
      collector: u('G1'),
      action: u(major ? 'end of major GC' : 'end of minor GC'),
      cause: u(
        major
          ? 'G1 Humongous Allocation'
          : i % 5 === 0
            ? 'Metadata GC Threshold'
            : 'G1 Evacuation Pause',
      ),
      major,
      pause: true,
      duration_ms: major ? 1_842 : round(12 + r() * 60, 1),
      heap_before_bytes: Math.round(before),
      heap_after_bytes: Math.round(after),
      reclaimed_bytes: Math.round(before - after),
      pools: [
        { name: u('G1 Eden Space'), before_bytes: Math.round(before * 0.4), after_bytes: 0 },
        {
          name: u('G1 Old Gen'),
          before_bytes: Math.round(before * 0.55),
          after_bytes: Math.round(after * 0.95),
        },
        { name: u('G1 Survivor Space'), before_bytes: 3.1e7, after_bytes: 2.9e7 },
      ],
    };
  });
  return {
    events,
    summary: {
      events: 412,
      long_pauses: 3,
      max_pause_ms: 1_842,
      pause_ms: 11_240,
      reclaimed_bytes: 2.84e11,
    },
  };
}

function effectiveConfig(): Schemas['EffectiveConfigEntry'][] {
  const rows: [string, string | null, string | null, boolean, string | null, string | null][] = [
    [
      'server.address',
      'argos-collector.monitoring.svc.cluster.local:9100',
      'file',
      false,
      null,
      null,
    ],
    ['server.tls', 'true', 'default', false, null, null],
    ['app.name', 'order-api', 'env', false, null, null],
    ['app.env', 'prod', 'env', false, null, null],
    ['sampling.normal-rate', '0.1', 'remote', true, 'applied', '0.1'],
    ['sampling.slow-threshold-ms', '3000', 'file', true, null, null],
    ['log.level', 'INFO', 'remote', true, 'pending', 'DEBUG'],
    [
      'profiling.methods',
      'com.example.order.payment.*#confirm*',
      'remote',
      true,
      'applied',
      'com.example.order.payment.*#confirm*',
    ],
    ['ip.mode', 'masked', 'file', false, null, null],
    ['user-id.source', 'header:X-Member-Id', 'file', false, null, null],
    ['sql.params', 'masked', 'default', true, null, null],
    [
      'instrumentation.kafka-consumer.enabled',
      'false',
      'system_property',
      true,
      'rejected',
      'true',
    ],
    [
      'http.exclude-paths',
      '/actuator/**, /health, /favicon.ico, /static/**, /swagger-ui/**, /v3/api-docs/**',
      'file',
      true,
      null,
      null,
    ],
  ];
  return rows.map(([key, value, source, remote, status, server]) => ({
    key,
    value: value === null ? null : u(value),
    source,
    remote_allowed: remote,
    server_status: status,
    server_value: server === null ? null : u(server),
  }));
}

// ---------------------------------------------------------------------------------------------
// Commands

const CMD = (n: number): string => `0a1b2c3d-4e5f-4a6b-8c7d-${n.toString(16).padStart(12, '0')}`;

const COMMANDS: readonly [string, string, string | null, number][] = [
  ['thread_dump', 'done', null, 2],
  ['self_diagnosis', 'done', null, 9],
  ['heap_histogram', 'done', null, 18],
  ['thread_dump', 'done', null, 33],
  ['gc_run', 'done', null, 41],
  ['env_dump', 'failed', 'rejected', 55],
  ['loaded_classes', 'done', null, 70],
  ['thread_stack', 'expired', 'timeout', 92],
  ['thread_dump', 'done', null, 240],
];

function commandViews(instanceId: number, type: string | null): Schemas['CommandView'][] {
  return COMMANDS.map(([t, status, error, ago], i) => {
    const at = NOW - ago * MINUTE;
    const user = USERS[i % 3] ?? USERS[0];
    const args: Schemas['CommandView']['args'] = {};
    if (t === 'loaded_classes') {
      args.prefix = 'com.example.order';
    }
    return {
      command_id: CMD(i + 1),
      instance_id: instanceId,
      type: t,
      args,
      status,
      error,
      requested_by: user?.id ?? 'u-0001',
      requested_by_name: u(user?.name ?? 'admin'),
      requested_at: iso(at),
      sent_at: iso(at + 40),
      finished_at: status === 'done' || status === 'failed' ? iso(at + 900) : null,
      expires_at: iso(at + 60_000),
      duration_ms: status === 'done' ? 812 + i * 40 : null,
      result_size: status === 'done' ? 48_200 + i * 1_000 : null,
      truncated: i === 3,
    };
  }).filter((c) => type === null || type === '' || c.type === type);
}

function dumpThreads(): Schemas['CommandThread'][] {
  const threads: Schemas['CommandThread'][] = [];
  for (let i = 0; i < 40; i += 1) {
    const blocked = i === 2 || i === 3;
    threads.push({
      id: 100 + i,
      name: u(
        i < 30
          ? `http-nio-8080-exec-${String(i + 1)}`
          : i < 34
            ? `HikariPool-1 housekeeper`
            : `kafka-coordinator-heartbeat-thread | order-events-consumer-group-${String(i)}`,
      ),
      state: u(
        blocked ? 'BLOCKED' : i % 4 === 0 ? 'RUNNABLE' : i % 4 === 1 ? 'TIMED_WAITING' : 'WAITING',
      ),
      virtual: false,
      tx_id: i % 5 === 0 ? String(7_312_345_678_901_030_000n + BigInt(i)) : null,
      waiting_on: blocked
        ? u('com.example.order.inventory.StockLock@1b2c3d4e')
        : i % 4 === 2
          ? u('java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject@5e6f7a8b')
          : null,
      locks_held: blocked
        ? [u(`com.example.order.inventory.StockLock@${i === 2 ? '9a8b7c6d' : '1b2c3d4e'}`)]
        : [],
      frames: [
        u('java.base/sun.nio.ch.Net.poll(Native Method)'),
        u('java.base/sun.nio.ch.NioSocketImpl.timedRead(NioSocketImpl.java:278)'),
        u('com.mysql.cj.protocol.ReadAheadInputStream.fill(ReadAheadInputStream.java:107)'),
        u(
          'com.mysql.cj.jdbc.ClientPreparedStatement.executeQuery(ClientPreparedStatement.java:1003)',
        ),
        u(
          'com.zaxxer.hikari.pool.HikariProxyPreparedStatement.executeQuery(HikariProxyPreparedStatement.java)',
        ),
        u(
          'com.example.order.infra.OrderJdbcRepository.findByMemberId(OrderJdbcRepository.java:212)',
        ),
        u('com.example.order.application.OrderService.list(OrderService.java:88)'),
        u('org.springframework.web.servlet.FrameworkServlet.service(FrameworkServlet.java:885)'),
        u('java.base/java.lang.Thread.run(Thread.java:1583)'),
      ],
    });
  }
  return threads;
}

function commandResult(request: MockRequest): Schemas['CommandResultView'] {
  const id = request.params.commandId ?? CMD(1);
  const index = Number.parseInt(id.slice(-4), 16) - 1;
  const [type] = COMMANDS[index] ?? COMMANDS[0] ?? ['thread_dump'];
  const base = {
    command_id: id,
    instance_id: 103,
    type,
    format: 'json',
    content_type: 'application/json',
    size_bytes: 48_200,
    truncated: false,
    active_profile: null,
  };
  if (type === 'thread_dump') {
    return { ...base, text: null, threads: dumpThreads(), deadlocks: [{ thread_ids: [102, 103] }] };
  }
  const text = ((): string => {
    switch (type) {
      case 'self_diagnosis':
        return JSON.stringify({
          format: 1,
          threadlocal_contexts_live: 14,
          active_registry_size: 31,
          weakmap_size: 2_048,
          weakmap_entries: 1_912,
          agent_threads_cpu_seconds_total: 184.2,
          direct_memory_bytes: 8_388_608,
          premain_ms: 412,
          counters: {
            'argos_agent_dropped_total{queue="tx"}': 14,
            'argos_agent_module_errors_total{module="kafka-consumer"}': 3,
          },
          modules: [
            { name: 'servlet', state: 'active', classes: 42 },
            { name: 'jdbc', state: 'active', classes: 118 },
            { name: 'httpclient-okhttp', state: 'active', classes: 9 },
            {
              name: 'kafka-consumer',
              state: 'disabled',
              reason: 'module error limit reached (3 errors in 60s)',
            },
          ],
          effective_config: { 'sampling.normal-rate': '0.1', 'log.level': 'INFO' },
        });
      case 'heap_histogram':
        return JSON.stringify({
          classes: Array.from({ length: 30 }, (_, i) => ({
            rank: i + 1,
            instances: 1_840_221 - i * 51_000,
            bytes: 412_884_992 - i * 12_400_000,
            name: [
              '[B',
              'java.lang.String',
              'java.util.HashMap$Node',
              '[Ljava.lang.Object;',
              'com.example.order.domain.OrderItemSnapshot',
              'java.util.concurrent.ConcurrentHashMap$Node',
              'com.mysql.cj.result.ByteArrayRow',
            ][i % 7],
            module: i % 7 === 4 ? null : 'java.base',
          })),
          total_instances: 18_402_118,
          total_bytes: 1_942_118_400,
          total_classes: 14_210,
          shown: 30,
          full_gc: false,
        });
      case 'gc_run':
        return JSON.stringify({
          heap_used_before_bytes: 2_684_354_560,
          heap_used_after_bytes: 912_261_120,
          heap_freed_bytes: 1_772_093_440,
          duration_ms: 1_842,
          collections: 1,
        });
      case 'loaded_classes':
        return JSON.stringify({
          total: 21_884,
          prefix: 'com.example.order',
          matched: 412,
          shown: 40,
          truncated: true,
          classes: Array.from(
            { length: 40 },
            (_, i) =>
              `com.example.order.${['api', 'application', 'domain', 'infra', 'payment'][i % 5] ?? 'x'}.Generated${String(i)}$$SpringCGLIB$$0`,
          ),
        });
      default:
        return '';
    }
  })();
  return { ...base, text: u(text), threads: null, deadlocks: null };
}

function crashes(instanceId: number): Schemas['CrashReport'][] {
  return [0, 1, 2].map((i) => ({
    crash_id: 50 + i,
    instance_id: instanceId,
    pid: 4_100 + i,
    ts: iso(NOW - (i * 3 + 1) * DAY),
    received_at: iso(NOW - (i * 3 + 1) * DAY + 40_000),
    file_name: u(`hs_err_pid${String(4100 + i)}.log`),
    file_modified_at: iso(NOW - (i * 3 + 1) * DAY + 2_000),
    file_size: 184_220 - i * 9_000,
    body_size: 65_536,
    truncated: i === 0,
    summary: u(
      i === 0
        ? 'SIGSEGV (0xb) at pc=0x00007f3a2c1b4e10, pid=4100, tid=4188 · Problematic frame: C [libnetty_transport_native_epoll_x86_64.so+0x1e10]'
        : 'Out of Memory Error (os_linux.cpp:2798), pid=4101 · Native memory allocation (mmap) failed to map 268435456 bytes for G1 virtual space',
    ),
  }));
}

function crashDetail(request: MockRequest): Schemas['CrashReportDetail'] {
  const report = crashes(num(request, 'instanceId', 103))[0];
  if (report === undefined) {
    throw new Error('no crash');
  }
  return {
    report,
    body: u(
      [
        '#',
        '# A fatal error has been detected by the Java Runtime Environment:',
        '#',
        '#  SIGSEGV (0xb) at pc=0x00007f3a2c1b4e10, pid=4100, tid=4188',
        '#',
        '# JRE version: OpenJDK Runtime Environment Temurin-21.0.5+11 (21.0.5+11) (build 21.0.5+11-LTS)',
        '# Java VM: OpenJDK 64-Bit Server VM Temurin-21.0.5+11 (21.0.5+11-LTS, mixed mode, sharing, tiered, compressed oops, compressed class ptrs, g1 gc, linux-amd64)',
        '# Problematic frame:',
        '# C  [libnetty_transport_native_epoll_x86_64.so+0x1e10]  netty_epoll_native_epollWait0+0x40',
        '#',
        '---------------  S U M M A R Y ------------',
        '',
        'Command Line: -XX:MaxRAMPercentage=75 -javaagent:/opt/argos/argos-agent.jar -Dspring.profiles.active=prod com.example.order.OrderApiApplication',
        'Host: Intel(R) Xeon(R) Platinum 8375C CPU @ 2.90GHz, 2 cores, 3G, Amazon Linux release 2023',
        'Time: Fri Dec  1 03:12:44 2026 UTC elapsed time: 412233.118 seconds (4d 18h 30m 33s)',
      ].join('\n'),
    ),
  };
}

function heapDumps(instanceId: number): Schemas['HeapDumpList'] {
  const inst = instanceById(instanceId);
  const row = (
    n: number,
    status: string,
    extra: Partial<Schemas['HeapDump']>,
  ): Schemas['HeapDump'] => ({
    command_id: CMD(500 + n),
    app_id: inst.appId,
    instance_id: inst.id,
    instance_name: u(inst.name),
    requested_by: 'u-0001',
    requested_by_name: u('admin'),
    status,
    error_code: null,
    source_bytes: null,
    received_source_bytes: null,
    progress: null,
    stored_bytes: null,
    sha256: null,
    agent_path: null,
    requested_at: iso(NOW - n * 3 * HOUR),
    upload_started_at: null,
    completed_at: null,
    expires_at: null,
    deleted_at: null,
    ...extra,
  });
  return {
    items: [
      row(0, 'uploading', {
        source_bytes: 1_942_118_400,
        received_source_bytes: 1_204_000_000,
        progress: 0.62,
        upload_started_at: iso(NOW - 4 * MINUTE),
        agent_path: u('/tmp/argos/heap/order-api-7d9f8c6b5-h7wn2-20261204-142601.hprof'),
      }),
      row(1, 'available', {
        source_bytes: 1_884_221_440,
        stored_bytes: 402_118_221,
        sha256: '9f3c2ab1e4d5c6b7a8f9e0d1c2b3a4f5e6d7c8b9a0f1e2d3c4b5a6f7e8d9c0b1',
        completed_at: iso(NOW - 3 * HOUR + 9 * MINUTE),
        expires_at: iso(NOW + 4 * DAY),
      }),
      row(2, 'failed', { error_code: 'disk_full' }),
      row(3, 'too_large', { source_bytes: 8_589_934_592 }),
      row(4, 'deleted', { deleted_at: iso(NOW - 10 * HOUR) }),
    ],
    used_bytes: 402_118_221,
    max_total_bytes: 10_737_418_240,
    retention_days: 7,
  };
}

function profilingSession(
  n: number,
  instanceId: number,
  status: string,
): Schemas['ProfilingSession'] {
  const live = status === 'active';
  return {
    session_id: `6c1e0000-0000-4000-8000-${n.toString(16).padStart(12, '0')}`,
    app_id: instanceById(instanceId).appId,
    instance_id: instanceId,
    methods: [
      'com.example.order.payment.*#confirm*',
      'com.example.order.pricing.DiscountCalculator#apply',
    ],
    ttl_s: 600,
    status,
    requested_by: 'u-0001',
    requested_by_name: u('admin'),
    requested_at: iso(NOW - n * HOUR - 4 * MINUTE),
    started_at: iso(NOW - n * HOUR - 4 * MINUTE + 3_000),
    ends_at: live ? iso(NOW + 6 * MINUTE) : null,
    ended_at: live ? null : iso(NOW - n * HOUR + 6 * MINUTE),
    remaining_s: live ? 360 : null,
    end_reason: live ? null : 'ttl',
    reject_code: null,
    retransformed_classes: 3,
    agent_reverted_at: live ? null : iso(NOW - n * HOUR + 6 * MINUTE + 2_000),
  };
}

function profilingSummary(request: MockRequest): Schemas['ProfilingSummary'] {
  const session = profilingSession(0, 103, 'active');
  return {
    session: { ...session, session_id: request.params.sessionId ?? session.session_id },
    from: session.started_at,
    to: iso(NOW),
    methods: [
      'com.example.order.payment.TossPaymentClient.confirm(String, ConfirmRequest)',
      'com.example.order.payment.PaymentService.confirmPayment(String, Long)',
      'com.example.order.pricing.DiscountCalculator.apply(Order, List)',
      'com.example.order.pricing.DiscountCalculator.applyMemberGrade(Order, MemberGrade)',
    ].map((m, i) => ({
      method_id: String(800 + i),
      method: u(m),
      calls: 1_840 - i * 400,
      transactions: 1_210 - i * 300,
      total_ms: 3_412_000 - i * 900_000,
      avg_ms: round(1_854 - i * 520, 1),
      max_ms: 9_840 - i * 2_000,
      example_tx_id: String(7_312_345_678_901_050_000n + BigInt(i)),
      example_ts: iso(NOW - (i + 1) * 40_000),
    })),
  };
}

// ---------------------------------------------------------------------------------------------
// Logs

function histogram(request: MockRequest): Schemas['LogHistogram'] {
  const body = (request.body ?? {}) as { from?: string; to?: string };
  const q = new URLSearchParams();
  if (body.from !== undefined) {
    q.set('from', body.from);
  }
  if (body.to !== undefined) {
    q.set('to', body.to);
  }
  const g = gridOfQuery(q, 60);
  const n = g.ts.length;
  const info = wave('loginfo', n, 820, { digits: 0 });
  const warn = wave('logwarn', n, 64, { digits: 0, noise: 0.5 });
  const error = wave('logerr', n, 9, {
    digits: 0,
    noise: 0.8,
    spike: { at: Math.floor(n * 0.62), width: 5, factor: 8 },
  });
  return {
    step_seconds: g.step / 1000,
    buckets: g.ts.map((ts, i) => ({
      ts,
      info: info[i] ?? 0,
      warn: warn[i] ?? 0,
      error: error[i] ?? 0,
    })),
  };
}

/** The instance and log routes. */
export function opsRoutes(): Route[] {
  return [
    route('GET /api/v1/apps/{appId}/instances', (r) =>
      ok(appById(num(r, 'appId')).instances.map(instanceBody)),
    ),
    route('GET /api/v1/instances/{instanceId}', (r) =>
      ok(instanceBody(instanceById(num(r, 'instanceId', 103)))),
    ),
    route('GET /api/v1/instances/{instanceId}/metrics/names', () => ok(metricNames())),
    route('GET /api/v1/instances/{instanceId}/metrics', (r) => ok(metrics(r), { source: 'raw' })),
    route('GET /api/v1/instances/{instanceId}/effective-config', () => ok(effectiveConfig())),
    route('GET /api/v1/instances/{instanceId}/gc-events', () => ok(gcEvents())),
    route('GET /api/v1/instances/{instanceId}/commands', (r) =>
      ok(commandViews(num(r, 'instanceId', 103), r.query.get('type'))),
    ),
    route('GET /api/v1/instances/{instanceId}/commands/cooldowns', () =>
      ok({ cooldowns: { heap_histogram: iso(NOW + 7 * MINUTE) } }),
    ),
    route('POST /api/v1/instances/{instanceId}/commands', () =>
      accepted({ command_id: CMD(1), status: 'queued', ttl_s: 60 }),
    ),
    route('GET /api/v1/commands/{commandId}', (r) => {
      const all = commandViews(103, null);
      return ok(all.find((c) => c.command_id === r.params.commandId) ?? all[0]);
    }),
    route('GET /api/v1/commands/{commandId}/result', (r) => ok(commandResult(r))),
    route('GET /api/v1/instances/{instanceId}/crashes', (r) =>
      ok(crashes(num(r, 'instanceId', 103))),
    ),
    route('GET /api/v1/instances/{instanceId}/crashes/{crashId}', (r) => ok(crashDetail(r))),
    route('GET /api/v1/instances/{instanceId}/heap-dumps', (r) =>
      ok(heapDumps(num(r, 'instanceId', 103))),
    ),
    route('GET /api/v1/heap-dumps/{commandId}', () => ok(heapDumps(103).items[0])),
    route('GET /api/v1/instances/{instanceId}/profiling-sessions', (r) => {
      const id = num(r, 'instanceId', 103);
      return ok([
        profilingSession(0, id, 'active'),
        profilingSession(5, id, 'expired'),
        profilingSession(30, id, 'stopped'),
      ]);
    }),
    route('GET /api/v1/profiling-sessions/{sessionId}', () =>
      ok(profilingSession(0, 103, 'active')),
    ),
    route('GET /api/v1/profiling-sessions/{sessionId}/summary', (r) => ok(profilingSummary(r))),
    route('GET /api/v1/apps/{appId}/logs/loggers', () =>
      ok(
        [
          'c.e.order.payment.TossPaymentClient',
          'com.zaxxer.hikari.pool.HikariPool',
          'c.e.order.application.CheckoutFacade',
          'c.e.common.web.GlobalExceptionHandler',
          'c.e.order.coupon.CouponValidator',
          'o.s.web.servlet.DispatcherServlet',
        ].map((logger, i) => ({ logger: u(logger), count: 18_400 - i * 2_900 })),
      ),
    ),
    route('POST /api/v1/apps/{appId}/logs/histogram', (r) => ok(histogram(r))),
    route('POST /api/v1/apps/{appId}/logs/search', (r) =>
      ok(logRows(80, num(r, 'appId')), { total: 18_402, shown: 80, next_cursor: 'cursor-2' }),
    ),
  ];
}

export { APPS };
