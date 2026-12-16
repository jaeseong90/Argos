// SPDX-License-Identifier: Apache-2.0
//
// Alerting, administration, report and dashboard answers of the design review harness (docs/14
// §4.6-§4.9, §4.13-§4.16).
import { firingAlerts } from './apm';
import { failure, num, ok, route, type MockRequest, type Route } from './http';
import {
  APPS,
  appById,
  bigId,
  CHANNELS,
  DAY,
  ERRORS,
  HOSTS,
  HOUR,
  iso,
  MINUTE,
  NOW,
  PRIMARY,
  round,
  SERVICES,
  SQLS,
  u,
  USERS,
  uuid,
  wave,
  gridOf,
  type Schemas,
} from './world';

// ---------------------------------------------------------------------------------------------
// Alerts

const RULE_ID = (n: number): string =>
  `9c4d0000-0000-4000-8000-${n.toString(16).padStart(12, '0')}`;

interface RuleSeed {
  readonly name: string;
  readonly metric: string;
  readonly op: Schemas['AlertRuleCondition']['operator'];
  readonly warn: number | null;
  readonly critical: number | null;
  readonly app: number | null;
  readonly target: Schemas['AlertRuleTarget']['type'];
  readonly enabled: boolean;
  readonly template: string | null;
}

const RULES: readonly RuleSeed[] = [
  {
    name: 'Payment confirm p95 > 1.5s (prod)',
    metric: 'response_time_p95',
    op: '>',
    warn: 1000,
    critical: 1500,
    app: 2,
    target: 'service',
    enabled: true,
    template: null,
  },
  {
    name: 'Error rate > 1% for 5 min',
    metric: 'error_rate',
    op: '>',
    warn: 0.005,
    critical: 0.01,
    app: 1,
    target: 'app',
    enabled: true,
    template: 'error_rate',
  },
  {
    name: 'HikariPool usage above 90%',
    metric: 'jdbc_pool_usage_ratio',
    op: '>=',
    warn: 0.9,
    critical: 0.98,
    app: 1,
    target: 'app',
    enabled: true,
    template: 'jdbc_pool',
  },
  {
    name: '인스턴스 다운 (응답 없음 3분)',
    metric: 'instance_state',
    op: '==',
    warn: null,
    critical: 1,
    app: null,
    target: 'instance',
    enabled: true,
    template: 'instance_down',
  },
  {
    name: 'Toss Payments timeout ratio',
    metric: 'ext_call_timeout_ratio',
    op: '>',
    warn: 0.02,
    critical: 0.05,
    app: 2,
    target: 'ext_host',
    enabled: true,
    template: null,
  },
  {
    name: 'ERP bridge 응답 지연',
    metric: 'response_time_p95',
    op: '>',
    warn: 3000,
    critical: 6000,
    app: 10,
    target: 'app',
    enabled: true,
    template: 'p95',
  },
  {
    name: 'Old gen after GC > 85% (memory leak suspect)',
    metric: 'jvm_old_gen_after_gc_ratio',
    op: '>',
    warn: 0.85,
    critical: 0.95,
    app: 1,
    target: 'instance',
    enabled: false,
    template: 'old_gen',
  },
  {
    name: 'Batch heartbeat missing',
    metric: 'instance_state',
    op: '==',
    warn: 1,
    critical: null,
    app: 5,
    target: 'instance',
    enabled: true,
    template: null,
  },
  {
    name: 'Collector disk usage > 80%',
    metric: 'argos_server_disk_usage_ratio',
    op: '>',
    warn: 0.8,
    critical: 0.9,
    app: null,
    target: 'server',
    enabled: true,
    template: 'server_disk',
  },
  {
    name: 'New error group in prod',
    metric: 'error_group_new',
    op: '>',
    warn: 0,
    critical: null,
    app: 1,
    target: 'app',
    enabled: true,
    template: 'error_new',
  },
];

function ruleDefaults(seed: RuleSeed): Schemas['AlertRuleDefaults'] {
  const app = seed.app === null ? null : appById(seed.app);
  return {
    name: u(seed.name),
    metric: seed.metric,
    kind: 'HTTP',
    evaluation_unit: seed.target === 'instance' ? 'instance' : 'app',
    target: {
      type: seed.target,
      app_id: app?.id ?? null,
      env: app === null ? null : u(app.env),
      ids: seed.target === 'service' ? [bigId(4)] : [],
    },
    condition: { operator: seed.op, warn: seed.warn, critical: seed.critical },
    window: '5m',
    for: '3m',
    min_samples: 30,
    no_data: 'ignore',
    recover: null,
    renotify_interval: '30m',
    warmup_grace: '3m',
    channels: {
      warn: [CHANNELS[0]?.id ?? ''],
      critical: [CHANNELS[0]?.id ?? '', CHANNELS[2]?.id ?? ''],
    },
    active_time: [],
    mute_schedules: seed.name.includes('Batch')
      ? [{ cron: '0 2 * * *', duration: '1h', reason: u('정기 배치 점검 시간') }]
      : [],
    labels: { team: u(seed.app === 2 ? 'payments' : 'commerce-sre'), tier: u('1') },
    message_template: null,
    runbook_url: u('https://wiki.example.internal/runbooks/order-api/high-error-rate'),
    template_key: seed.template,
    template_version: seed.template === null ? null : 2,
    enabled: seed.enabled,
    renotify_max: 0,
    on_fire_capture: 'none',
    declare_incident: 'off',
    query: null,
  };
}

function rule(seed: RuleSeed, i: number): Schemas['AlertRule'] {
  const d = ruleDefaults(seed);
  return {
    ...d,
    message_template: d.message_template === null ? null : u(d.message_template),
    runbook_url: d.runbook_url === null ? null : u(d.runbook_url),
    rule_id: RULE_ID(i + 1),
    version: 3 + i,
    created_at: iso(NOW - (40 - i) * DAY),
    created_by: 'u-0002',
    updated_at: iso(NOW - i * 5 * HOUR),
    evaluation: null,
  };
}

function alertEvents(request: MockRequest): Schemas['AlertEvent'][] {
  const states: Schemas['AlertEvent']['state'][] = [
    'FIRING',
    'ACKED',
    'RESOLVED',
    'PENDING',
    'FIRING',
    'RESOLVED',
    'NO_DATA',
    'RESOLVED',
  ];
  const reasons = [
    'condition',
    'acked',
    'cleared',
    'condition',
    'escalated',
    'cleared',
    'no_data',
    'resolved',
  ] as const;
  const firing = firingAlerts();
  const rows: Schemas['AlertEvent'][] = [];
  for (let i = 0; i < 48; i += 1) {
    const f = firing[i % firing.length];
    if (f === undefined) {
      break;
    }
    const state = states[i % states.length] ?? 'FIRING';
    rows.push({
      event_id: `ev-${String(2000 + i)}`,
      group: null,
      ts: iso(NOW - i * 41 * MINUTE),
      app: f.app,
      env: f.env,
      target: f.target,
      rule: f.rule,
      severity: f.severity,
      from_state: i % 3 === 0 ? 'PENDING' : 'FIRING',
      state,
      reason: reasons[i % reasons.length] ?? null,
      value: f.value,
      threshold: f.threshold,
      duration_s: state === 'RESOLVED' ? 1_260 + i * 30 : null,
      deliveries: [
        {
          channel_id: CHANNELS[0]?.id ?? '',
          status: 'sent',
          attempts: 1,
          last_error_code: null,
          policy_id: null,
          target_kind: 'channel' as const,
          target_id: CHANNELS[0]?.id ?? '',
          recipient_user_id: null,
          escalation_step: null,
        },
        ...(i % 5 === 2
          ? [
              {
                channel_id: CHANNELS[3]?.id ?? '',
                status: 'failed' as const,
                attempts: 3,
                last_error_code: 'http_502',
                policy_id: 'pol-1',
                target_kind: 'channel' as const,
                target_id: CHANNELS[3]?.id ?? '',
                recipient_user_id: null,
                escalation_step: null,
              },
            ]
          : []),
      ],
      inhibited_by:
        i % 11 === 6
          ? {
              event_id: 'ev-1002',
              rule_id: RULE_ID(4),
              rule_name: u('인스턴스 다운 (응답 없음 3분)'),
            }
          : null,
      acked_by: state === 'ACKED' ? u('kim.minjun') : null,
      acked_at: state === 'ACKED' ? iso(NOW - i * 41 * MINUTE + 3 * MINUTE) : null,
      note:
        state === 'ACKED'
          ? u('결제 대행사 장애 공지 확인 (status.tosspayments.com), 복구 후 재확인 예정')
          : null,
      deeplink: f.deeplink,
      held_by_maintenance: null,
      ack_expires_at: null,
    });
  }
  const state = request.query.get('state');
  return state === null || state === ''
    ? rows
    : rows.filter((r) => state.split(',').includes(r.state));
}

function channels(): Schemas['ChannelView'][] {
  return CHANNELS.map((c, i) => ({
    channel_id: c.id,
    name: u(c.name),
    type: c.type,
    enabled: i !== 3,
    status: i === 3 ? 'failing' : 'ok',
    consecutive_failures: i === 3 ? 7 : 0,
    last_success_at: i === 3 ? iso(NOW - 3 * DAY) : iso(NOW - (i + 1) * 9 * MINUTE),
    last_failure_at: i === 3 ? iso(NOW - 40 * MINUTE) : null,
    target_masked:
      c.type === 'slack'
        ? 'https://hooks.slack.com/services/T0****/B0****/****'
        : c.type === 'email'
          ? 'order-oncall@example.co.kr, sre-***@example.co.kr'
          : 'https://events.pagerduty.com/v2/enqueue (****)',
    signing_enabled: c.type === 'webhook',
    allow_http: false,
    created_at: iso(NOW - 90 * DAY),
    updated_at: iso(NOW - 2 * DAY),
    settings: null,
    warnings: [],
  }));
}

function templates(): Schemas['AlertTemplate'][] {
  return RULES.filter((r) => r.template !== null).map((r) => ({
    key: r.template ?? '',
    name: r.name,
    version: 2,
    applies_when: r.target === 'server' ? 'server' : 'always',
    defaults: [{ scope: r.target === 'server' ? 'server' : 'app', rule: ruleDefaults(r) }],
  }));
}

const matcher = (
  label: string,
  op: Schemas['AlertLabelMatcher']['op'],
  value: string | null,
  values: string[] | null = null,
): Schemas['AlertLabelMatcher'] => ({
  label: u(label),
  op,
  value: value === null ? null : u(value),
  values: values === null ? null : values.map(u),
});

function policies(): Schemas['AlertPolicy'][] {
  return [
    {
      name: 'Payments team — critical to PagerDuty',
      matchers: [matcher('team', '=', 'payments'), matcher('severity', '=', 'critical')],
      channels: [CHANNELS[2]?.id ?? ''],
      cont: false,
    },
    {
      name: '주문 서비스 전체 → 주문팀 당직 메일',
      matchers: [
        matcher('app', 'in', null, ['order-api', 'inventory-service', 'coupon-promotion-engine']),
      ],
      channels: [CHANNELS[1]?.id ?? ''],
      cont: true,
    },
    {
      name: 'Everything in prod → #ops-alerts',
      matchers: [matcher('env', '=', 'prod')],
      channels: [CHANNELS[0]?.id ?? ''],
      cont: true,
    },
    {
      name: 'Legacy NOC (disabled after migration)',
      matchers: [matcher('app', 'glob', 'legacy-*')],
      channels: [CHANNELS[3]?.id ?? ''],
      cont: false,
    },
  ].map((p, i) => ({
    policy_id: `pol-${String(i + 1)}`,
    position: i,
    name: u(p.name),
    matchers: p.matchers,
    channels: p.channels,
    teams: [],
    users: [],
    continue: p.cont,
    enabled: i !== 3,
    group_by: i === 0 ? ['app', 'rule'] : null,
    renotify_interval: i === 0 ? '15m' : null,
    renotify_max: 0,
    escalation: [],
    version: 2 + i,
    created_at: iso(NOW - 30 * DAY),
    updated_at: iso(NOW - i * DAY),
    updated_by_name: u('lee.seoyeon'),
  }));
}

function inhibitions(): Schemas['AlertInhibition'][] {
  return [
    {
      inhibition_id: 'inh-1',
      name: u('Instance down silences its latency and error alerts'),
      enabled: true,
      source: [matcher('rule', '=', '인스턴스 다운 (응답 없음 3분)')],
      target: [matcher('metric', 'in', null, ['response_time_p95', 'error_rate'])],
      equal: ['app', 'instance'],
      version: 1,
      created_at: iso(NOW - 20 * DAY),
      updated_at: iso(NOW - 20 * DAY),
      updated_by_name: u('admin'),
    },
  ];
}

// ---------------------------------------------------------------------------------------------
// Administration

function appConfig(): Schemas['AppConfig'] {
  return {
    current: {
      'sampling.normal-rate': u('0.1'),
      'sampling.slow-threshold-ms': u('3000'),
      'log.level': u('INFO'),
      'http.exclude-paths': u('/actuator/**, /health, /favicon.ico, /static/**'),
      'profiling.methods': u('com.example.order.payment.*#confirm*'),
    },
    remote_allowed_keys: ['sampling.*', 'log.level', 'profiling.*', 'http.exclude-paths'],
    remote_allowed_by_instance: PRIMARY.instances.map((i, n) => ({
      instance_id: i.id,
      name: u(i.name),
      online: i.state !== 'STALE',
      patterns: n === 2 ? [u('sampling.*')] : [u('sampling.*'), u('log.level'), u('profiling.*')],
    })),
    drift: [
      {
        instance_id: PRIMARY.instances[2]?.id ?? 103,
        key: 'log.level',
        reason: 'local_override',
        value: u('DEBUG'),
      },
    ],
  };
}

function configChanges(): Schemas['ConfigChange'][] {
  return [0, 1, 2, 3].map((i) => ({
    change_id: uuid(700 + i),
    app_id: 1,
    kind: i === 3 ? 'kill_switch' : 'config',
    status: ['applied', 'partially_applied', 'pending', 'reverted'][i] ?? 'applied',
    reason: u(
      [
        'Black Friday 트래픽 대비 샘플링 축소',
        'Debug payment timeouts on one pod',
        'Exclude new health endpoints',
        'Emergency: disable kafka-consumer module',
      ][i] ?? '',
    ),
    requested_at: iso(NOW - i * 26 * HOUR),
    requested_by: 'u-0003',
    applied_at: i === 2 ? null : iso(NOW - i * 26 * HOUR + 4_000),
    applied_by: i === 2 ? null : 'u-0003',
    revert_of: null,
    targets: { all: i !== 1, instance_ids: i === 1 ? [103] : [] },
    preview: {
      diff: [
        {
          key:
            [
              'sampling.normal-rate',
              'log.level',
              'http.exclude-paths',
              'instrumentation.kafka-consumer.enabled',
            ][i] ?? 'x',
          before: u(['0.2', 'INFO', '/actuator/**', 'true'][i] ?? ''),
          after: u(['0.1', 'DEBUG', '/actuator/**, /health', 'false'][i] ?? ''),
        },
      ],
      rejected_keys_by_instance: [],
    },
    results: PRIMARY.instances.slice(0, 4).map((inst, n) => ({
      instance_id: inst.id,
      status: i === 1 && n === 2 ? 'rejected' : 'applied',
      applied_keys: ['sampling.normal-rate'],
      rejected_keys: i === 1 && n === 2 ? ['log.level'] : [],
      rejected: i === 1 && n === 2 ? [{ key: 'log.level', code: 'not_allowed', by: 'agent' }] : [],
      error: null,
      pushed_at: iso(NOW - i * 26 * HOUR + 1_000),
      applied_at: iso(NOW - i * 26 * HOUR + 2_400),
      duration_ms: 1_400 + n * 80,
      effective_config_hash: u('a1b2c3d4e5f6'),
    })),
  }));
}

function tokens(appId: number): Schemas['AgentTokenView'][] {
  const states: Schemas['AgentTokenView']['state'][] = [
    'active',
    'rotating',
    'active',
    'revoked',
    'expired',
  ];
  return states.map((state, i) => ({
    token_id: uuid(800 + i),
    app_id: appId,
    prefix: `argos_${['k3Xq', 'p9Lm', 'z2Wn', 'b7Rt', 'c1Hv'][i] ?? 'xxxx'}`,
    state,
    created_at: iso(NOW - (i * 90 + 10) * DAY),
    created_by: u(USERS[i % 3]?.name ?? 'admin'),
    expires_at: i === 0 ? iso(NOW + 300 * DAY) : i === 2 ? iso(NOW + 12 * DAY) : iso(NOW - DAY),
    grace_until: state === 'rotating' ? iso(NOW + 2 * DAY) : null,
    revoked_at: state === 'revoked' ? iso(NOW - 30 * DAY) : null,
    last_used_at:
      state === 'active' || state === 'rotating' ? iso(NOW - 4_000) : iso(NOW - 31 * DAY),
    instances_using: state === 'active' ? 4 - i : state === 'rotating' ? 2 : 0,
  }));
}

function audit(): Schemas['AuditRecord'][] {
  const actions = [
    'LOGIN_SUCCESS',
    'CONFIG_CHANGE_APPLIED',
    'TOKEN_ISSUED',
    'COMMAND_REQUESTED',
    'RULE_UPDATED',
    'LOGIN_FAILED',
    'ROLE_CHANGED',
    'PRIVACY_DELETE_REQUESTED',
    'HEAP_DUMP_DELETED',
    'KILL_SWITCH',
    'APP_ACCESS_CHANGED',
  ];
  return Array.from({ length: 60 }, (_, i) => {
    const action = actions[i % actions.length] ?? 'LOGIN_SUCCESS';
    const user = USERS[i % USERS.length] ?? USERS[0];
    const failed = action === 'LOGIN_FAILED';
    return {
      id: String(90_000 - i),
      ts: iso(NOW - i * 23 * MINUTE),
      action,
      actor: {
        type: i % 9 === 8 ? 'system' : 'user',
        id: user?.id ?? null,
        name: u(user?.name ?? 'admin'),
      },
      target: {
        type: action.startsWith('TOKEN')
          ? 'token'
          : action.startsWith('CONFIG')
            ? 'app'
            : action.startsWith('COMMAND')
              ? 'instance'
              : 'user',
        id: String(100 + i),
        name: u(i % 2 === 0 ? 'order-api (prod)' : (PRIMARY.instances[i % 6]?.name ?? '')),
      },
      result: failed ? 'failure' : i % 17 === 4 ? 'rejected' : 'success',
      ip: `10.20.${String(30 + (i % 4))}.${String(12 + i)}`,
      user_agent: u(
        'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36',
      ),
      request_id: u(`req-${String(7_100 + i)}`),
      reason: action === 'CONFIG_CHANGE_APPLIED' ? u('Black Friday 트래픽 대비 샘플링 축소') : null,
      before: action === 'ROLE_CHANGED' ? { roles: ['viewer'] } : null,
      after: action === 'ROLE_CHANGED' ? { roles: ['operator'] } : null,
      pii_subject:
        action === 'PRIVACY_DELETE_REQUESTED' ? { user_id: u('member-100234'), tx_id: null } : null,
    };
  });
}

function adminUsers(): Schemas['AdminUserView'][] {
  return USERS.map((user, i) => ({
    id: user.id,
    username: u(user.name),
    roles: [...user.roles],
    permissions: i < 2 ? ['pii.view'] : [],
    enabled: i !== 4,
    must_change_password: i === 5,
    locked_until: i === 3 ? iso(NOW + 12 * MINUTE) : null,
    app_access:
      i === 5
        ? { scope: 'listed', apps: [1, 9], groups: [u('commerce')] }
        : { scope: 'all', apps: [], groups: [] },
    kiosk_session: { allowed: i === 4, ip_cidrs: i === 4 ? ['10.20.0.0/16'] : [] },
    created_at: iso(NOW - (200 - i * 20) * DAY),
    updated_at: iso(NOW - i * DAY),
    email: null,
    team_ids: [],
  }));
}

function retention(): Schemas['RetentionView'] {
  const values = {
    xlog_days: 14,
    profile_days: 7,
    stat_raw_days: 3,
    rollup_1m_days: 31,
    rollup_1h_days: 400,
    metric_raw_days: 14,
    logs_days: 7,
  };
  return {
    values,
    config: values,
    sources: {
      xlog_days: 'settings',
      profile_days: 'config',
      stat_raw_days: 'config',
      rollup_1m_days: 'config',
      rollup_1h_days: 'config',
      metric_raw_days: 'settings',
      logs_days: 'settings',
    },
    pending_drops: 2,
    tables: [
      ['xlog', 'xlog_days', 412_884_221_440, 2_840_221_118],
      ['profile_step', 'profile_days', 188_221_004_800, 9_120_441_009],
      ['sql_stat_raw', 'stat_raw_days', 12_400_221_000, 412_002_118],
      ['app_stat_1m', 'rollup_1m_days', 2_100_884_000, 48_220_118],
      ['instance_metric_raw', 'metric_raw_days', 31_448_002_000, 1_204_118_441],
      ['app_log', 'logs_days', 88_002_118_400, 410_221_008],
    ].map(([table, field, bytes, rows]) => ({
      table: String(table),
      field: String(field),
      bytes: Number(bytes),
      rows: Number(rows),
      partitions: 15,
      current_days: 14,
      desired_days: values[String(field) as keyof typeof values],
      oldest_partition: '2026-11-20',
    })),
  };
}

function storageHealth(): Schemas['StorageHealth'] {
  return {
    disk: {
      name: 'default',
      total_bytes: 2_199_023_255_552,
      free_bytes: 835_628_837_109,
      used_ratio: 0.62,
    },
    disks: [
      {
        name: 'default',
        total_bytes: 2_199_023_255_552,
        free_bytes: 835_628_837_109,
        used_ratio: 0.62,
      },
      { name: 'wal', total_bytes: 107_374_182_400, free_bytes: 96_636_764_160, used_ratio: 0.1 },
    ],
    active_parts: 1_842,
    partitions: 214,
    parts: [
      { table: 'xlog', partition: '20261204', active: 41, rows: 98_221_004, bytes: 14_221_884_221 },
      {
        table: 'profile_step',
        partition: '20261204',
        active: 88,
        rows: 412_008_221,
        bytes: 8_002_118_400,
      },
      {
        table: 'app_log',
        partition: '20261204',
        active: 19,
        rows: 28_441_002,
        bytes: 4_100_221_008,
      },
    ],
    merges: { running: 3, avg_progress: 0.41, longest_s: 184 },
    mutations_pending: 1,
    oldest_unmerged_part_age_s: 412,
    delayed_inserts: 0,
    rejected_inserts: 0,
    inserted_rows: 1_284_221_008,
    dictionary_unresolved: 12,
    emergency_retention_active: false,
    ttl_last_run_at: iso(NOW - 2 * HOUR),
    wal: { bytes: 41_943_040, segments: 3 },
    dead_letter: { blocks: 0, bytes: 0 },
  };
}

function about(): Schemas['About'] {
  return {
    version: u('0.1.0-SNAPSHOT'),
    commit: '4fccb98',
    protocol_version: 1,
    uptime_s: 1_204_221,
    support_policy_url:
      'https://github.com/argos-apm/argos/blob/main/SECURITY.md#supported-versions',
    agent_versions: [
      { version: u('0.1.0'), count: 31 },
      { version: u('0.0.9'), count: 4 },
      { version: null, count: 1 },
    ],
    agent_download: {
      version: u('0.1.0-SNAPSHOT'),
      tarball_sha256: '3f6c1e0b9a2d4c8e7f5a1b3c9d0e2f4a6b8c0d1e3f5a7b9c2d4e6f8a0b1c3d5e',
      jar_sha256: '9a8b7c6d5e4f30211f2e3d4c5b6a79880f1e2d3c4b5a69788796a5b4c3d2e1f0',
    },
    host_agent_download: null,
  };
}

function licenses(): Schemas['AboutLicenses'] {
  const section = (names: [string, string, string][]): Schemas['AboutLicenseSection'] => ({
    available: true,
    truncated: false,
    reason: null,
    components: names.map(([name, version, license]) => ({
      name: u(name),
      version: u(version),
      license: u(license),
    })),
  });
  return {
    server: section([
      ['org.springframework.boot:spring-boot', '3.5.7', 'Apache-2.0'],
      ['io.grpc:grpc-netty-shaded', '1.76.0', 'Apache-2.0'],
      ['com.clickhouse:clickhouse-jdbc', '0.9.4', 'Apache-2.0'],
      ['org.postgresql:postgresql', '42.7.8', 'BSD-2-Clause'],
      ['org.flywaydb:flyway-core', '11.14.1', 'Apache-2.0'],
      ['com.fasterxml.jackson.core:jackson-databind', '2.20.1', 'Apache-2.0'],
    ]),
    agent: section([
      ['net.bytebuddy:byte-buddy', '1.17.8', 'Apache-2.0'],
      ['io.grpc:grpc-netty', '1.76.0', 'Apache-2.0'],
      ['com.google.protobuf:protobuf-java', '4.33.0', 'BSD-3-Clause'],
    ]),
    ui: section([
      ['react', '19.3.1', 'MIT'],
      ['antd', '6.7.0', 'MIT'],
      ['uplot', '1.6.32', 'MIT'],
      ['@tanstack/react-query', '5.107.1', 'MIT'],
      ['i18next', '26.4.7', 'MIT'],
      ['zod', '4.6.7', 'MIT'],
    ]),
  };
}

// ---------------------------------------------------------------------------------------------
// User-defined dashboards

const DASHBOARD_ID = (n: number): string =>
  `d4a50000-0000-4000-8000-${n.toString(16).padStart(12, '0')}`;

function dashboardSummaries(): Schemas['CustomDashboardSummary'][] {
  const titles = [
    '주문 서비스 운영 현황 (prod)',
    'Payments latency war room',
    'DB 커넥션 풀 / 슬로우 쿼리',
    'Black Friday 2026 capacity',
    'My scratch dashboard',
  ];
  return titles.map((title, i) => ({
    dashboard_id: DASHBOARD_ID(i + 1),
    title: u(title),
    description:
      i === 1
        ? u(
            'Toss Payments confirm latency, timeouts and the pods that serve them. Shared with the payments on-call rotation.',
          )
        : null,
    visibility: i === 4 ? 'private' : 'shared',
    owner_id: USERS[i % 3]?.id ?? 'u-0001',
    owner_name: u(USERS[i % 3]?.name ?? 'admin'),
    can_edit: i !== 1,
    revision: 4 + i,
    widget_count: [9, 6, 4, 12, 1][i] ?? 1,
    created_at: iso(NOW - (60 - i) * DAY),
    updated_at: iso(NOW - i * 9 * HOUR),
    updated_by_name: u(USERS[(i + 1) % 3]?.name ?? 'admin'),
    team_ids: [],
  }));
}

function customDashboard(request: MockRequest): Schemas['CustomDashboard'] {
  const summary =
    dashboardSummaries().find((d) => d.dashboard_id === request.params.dashboardId) ??
    dashboardSummaries()[0];
  if (summary === undefined) {
    throw new Error('no dashboards');
  }
  return {
    ...summary,
    definition_version: 1,
    definition: {
      version: 1,
      variables: { apps: [1, 2], env: 'prod', instance: null },
      widgets: [
        {
          id: 'w1',
          type: 'number',
          title: 'TPS',
          x: 0,
          y: 0,
          w: 3,
          h: 1,
          options: { app: '$apps', metric: 'tps' },
        },
        {
          id: 'w2',
          type: 'number',
          title: 'p95',
          x: 3,
          y: 0,
          w: 3,
          h: 1,
          options: {
            app: '$apps',
            metric: 'p95_ms',
            warn: 800,
            critical: 1500,
            direction: 'above',
          },
        },
        {
          id: 'w3',
          type: 'number',
          title: '에러율',
          x: 6,
          y: 0,
          w: 3,
          h: 1,
          options: {
            app: '$apps',
            metric: 'error_rate',
            warn: 0.005,
            critical: 0.01,
            direction: 'above',
          },
        },
        {
          id: 'w4',
          type: 'number',
          title: 'Active',
          x: 9,
          y: 0,
          w: 3,
          h: 1,
          options: { app: '$apps', metric: 'active' },
        },
        {
          id: 'w5',
          type: 'timeseries',
          title: 'Throughput and latency',
          x: 0,
          y: 1,
          w: 6,
          h: 2,
          options: { source: 'app', app: 1, series: ['tps', 'p95_ms'] },
        },
        {
          id: 'w6',
          type: 'timeseries',
          title: 'Connection pool usage',
          x: 6,
          y: 1,
          w: 6,
          h: 2,
          options: { source: 'app', app: 1, series: ['pool_usage_ratio'] },
        },
        {
          id: 'w7',
          type: 'toplist',
          title: 'Slowest services (p95)',
          x: 0,
          y: 3,
          w: 6,
          h: 2,
          options: { app: 1, stats: 'services', sort: 'p95_ms', limit: 8 },
        },
        {
          id: 'w8',
          type: 'alerts',
          title: 'Firing alerts',
          x: 6,
          y: 3,
          w: 6,
          h: 2,
          options: { app: null },
        },
        {
          id: 'w9',
          type: 'note',
          title: 'Runbook',
          x: 0,
          y: 5,
          w: 12,
          h: 1,
          options: {
            text: '장애 시: 1) 결제 대행사 상태 페이지 확인 2) #ops-alerts 채널 공지 3) 필요하면 결제 재시도 큐 일시 중지 (runbook: wiki/order-api/payment-timeout)',
          },
        },
      ],
    },
  };
}

// ---------------------------------------------------------------------------------------------
// Reports

const REPORT_ID = (n: number): string =>
  `5b0a${n.toString(16).padStart(4, '0')}-0000-4000-8000-000000000000`;

function reportSummary(i: number): Schemas['ReportSummary'] {
  const day = NOW - (i + 1) * DAY;
  const weekly = i % 4 === 3;
  const app = i % 3 === 2 ? null : appById(i % 3 === 0 ? 1 : 2);
  const dayIso = new Date(day).toISOString().slice(0, 10);
  return {
    report_id: REPORT_ID(i + 1),
    kind: weekly ? 'weekly' : 'daily',
    app_id: app?.id ?? null,
    app_name: app === null ? null : u(app.name),
    env: u('prod'),
    first_day: weekly ? new Date(day - 6 * DAY).toISOString().slice(0, 10) : dayIso,
    last_day: dayIso,
    period_from: iso(day - (weekly ? 7 : 1) * DAY),
    period_to: iso(day),
    timezone: 'Asia/Seoul',
    schedule_id: i % 2 === 0 ? 'sch-1' : null,
    schedule_name: i % 2 === 0 ? u('주문 서비스 일일 리포트') : null,
    created_at: iso(day + 30 * MINUTE),
    created_by_name: i % 2 === 0 ? null : u('kim.minjun'),
  };
}

function report(request: MockRequest): Schemas['Report'] {
  const summary = reportSummary(0);
  const g = gridOf(NOW - DAY, NOW, 24);
  const req = wave('rep-req', g.ts.length, 620_000, { digits: 0 });
  return {
    summary: { ...summary, report_id: request.params.reportId ?? summary.report_id },
    deliveries: [0, 1].map((i) => ({
      delivery_id: `del-${String(i)}`,
      report_id: summary.report_id,
      channel_id: CHANNELS[i]?.id ?? '',
      channel_name: u(CHANNELS[i]?.name ?? ''),
      channel_type: CHANNELS[i]?.type ?? null,
      status: i === 0 ? 'sent' : 'failed',
      status_code: i === 0 ? 200 : 502,
      error: i === 0 ? null : 'http_502',
      attempt: i === 0 ? 1 : 3,
      period_from: summary.period_from,
      period_to: summary.period_to,
      created_at: iso(NOW - 23 * HOUR),
      updated_at: iso(NOW - 23 * HOUR + 4 * MINUTE),
    })),
    body: {
      schema_version: 1,
      kind: 'daily',
      transaction_kind: 'HTTP',
      scope: { app_id: null, app_name: null, env: u('prod') },
      period: {
        first_day: summary.first_day,
        last_day: summary.last_day,
        from: summary.period_from,
        to: summary.period_to,
        timezone: 'Asia/Seoul',
      },
      previous: {
        first_day: '2026-12-02',
        last_day: '2026-12-02',
        from: iso(NOW - 3 * DAY),
        to: iso(NOW - 2 * DAY),
        timezone: 'Asia/Seoul',
      },
      kpis: {
        requests: { current: 15_284_221, previous: 14_102_884 },
        errors: { current: 41_220, previous: 18_004 },
        error_rate: { current: 0.0027, previous: 0.0013 },
        p95_ms: { current: 412, previous: 388 },
        apdex: { current: 0.93, previous: 0.95 },
        outage_minutes: { current: 14, previous: 0 },
      },
      trend: {
        bucket: '1h',
        buckets: g.starts.map((from, i) => ({
          from: iso(from),
          to: iso(from + g.step),
          requests: req[i] ?? 0,
          errors: Math.round((req[i] ?? 0) * 0.0027),
          error_rate: 0.0027,
          avg_ms: 140 + (i % 5) * 9,
        })),
      },
      apps: APPS.filter((a) => a.env === 'prod').map((a) => ({
        app_id: a.id,
        app_name: u(a.name),
        env: u(a.env),
        requests: {
          current: Math.round((a.tps ?? 0) * 86_400),
          previous: Math.round((a.tps ?? 0) * 80_000),
        },
        errors: Math.round((a.tps ?? 0) * 86_400 * (a.errorRate ?? 0)),
        error_rate: {
          current: a.errorRate,
          previous: a.errorRate === null ? null : a.errorRate * 0.7,
        },
        p95_ms: { current: a.p95, previous: a.p95 === null ? null : Math.round(a.p95 * 0.9) },
        alerts: a.firing.critical + a.firing.warn,
        outage_minutes: a.status === 'DOWN' ? 14 : 0,
      })),
      top_services: SERVICES.slice(0, 10).map((s) => ({
        service_id: s.id,
        service: u(s.name),
        requests: Math.round(s.share * 15_000_000),
        errors: Math.round(s.share * 15_000_000 * s.errorRate),
        error_rate: s.errorRate,
        avg_ms: round(s.p95 * 0.4),
        p95_ms: s.p95,
        apdex: round(Math.max(0.4, 1 - s.p95 / 9_000), 2),
        sum_ms: Math.round(s.share * 15_000_000 * s.p95 * 0.4),
      })),
      top_sql: SQLS.slice(0, 6).map((s) => ({
        sql_id: s.id,
        sql_normalized: u(s.text),
        sql_truncated: false,
        db_name: u(['order', 'member', 'ERPPRD'][s.db] ?? 'order'),
        count: Math.round(s.share * 40_000_000),
        errors: s.errors,
        avg_ms: round(s.p95 * 0.38, 1),
        p95_ms: s.p95,
        sum_ms: Math.round(s.share * 40_000_000 * s.p95 * 0.38),
      })),
      top_hosts: HOSTS.slice(0, 5).map((h) => ({
        host_id: h.id,
        host: u(h.host),
        count: Math.round(h.share * 2_000_000),
        errors: h.errors,
        timeouts: h.timeouts,
        connect_failures: 0,
        avg_ms: round(h.p95 * 0.4),
        p95_ms: h.p95,
        sum_ms: Math.round(h.share * 2_000_000 * h.p95 * 0.4),
      })),
      top_errors: ERRORS.slice(0, 5).map((e) => ({
        group_id: e.id,
        error_class: u(e.cls),
        message_pattern: u(e.message),
        count: e.count * 8,
        is_new: e.isNew,
        regressed: e.regressed,
        first_seen: iso(NOW - (e.isNew ? 1 : 30) * DAY),
        last_seen: iso(NOW - HOUR),
      })),
      deploys: [
        {
          app_id: 1,
          app_name: u('order-api'),
          ts: iso(NOW - 30 * HOUR),
          version: u(PRIMARY.version),
          title: u('Deploy 2026.12.03-rc2 (blue/green)'),
        },
        {
          app_id: 2,
          app_name: u('payment-gateway-service'),
          ts: iso(NOW - 27 * HOUR),
          version: u('5.14.0'),
          title: null,
        },
      ],
      alerts: {
        critical: 4,
        warn: 11,
        open: 3,
        previous_total: 6,
        avg_time_to_ack_s: 412,
        avg_time_to_resolve_s: 2_184,
        top_rules: RULES.slice(0, 4).map((r, i) => ({
          rule_id: RULE_ID(i + 1),
          name: u(r.name),
          firings: 6 - i,
        })),
      },
      notes: {
        apps_truncated: false,
        services_truncated: true,
        retention_exceeded: false,
        trend_unavailable: false,
      },
      network: null,
    },
  };
}

function schedules(): Schemas['ReportSchedule'][] {
  return [
    { name: '주문 서비스 일일 리포트', kind: 'daily' as const, app: 1 },
    { name: 'Weekly prod summary for management', kind: 'weekly' as const, app: null },
    { name: 'Payments weekly (deleted app)', kind: 'weekly' as const, app: 2 },
  ].map((s, i) => ({
    schedule_id: `sch-${String(i + 1)}`,
    name: u(s.name),
    kind: s.kind,
    enabled: i !== 2,
    app_id: s.app,
    app_name: s.app === null ? null : u(appById(s.app).name),
    app_deleted: i === 2,
    env: u('prod'),
    send_time: i === 0 ? '09:00' : '08:30',
    weekday: 1,
    timezone: 'Asia/Seoul',
    channels: [
      {
        channel_id: CHANNELS[0]?.id ?? '',
        name: u(CHANNELS[0]?.name ?? ''),
        type: 'slack',
        available: true,
      },
      {
        channel_id: CHANNELS[1]?.id ?? '',
        name: u(CHANNELS[1]?.name ?? ''),
        type: 'email',
        available: i !== 1,
      },
    ],
    last_run_at: iso(NOW - (i + 1) * 21 * HOUR),
    last_status: i === 1 ? 'build_failed' : 'ok',
    last_report_id: REPORT_ID(1),
    last_delivery: { sent: 2, failed: i === 0 ? 1 : 0 },
    next_send_at: i === 2 ? null : iso(NOW + (i + 1) * 18 * HOUR),
    updated_at: iso(NOW - 4 * DAY),
    updated_by_name: u('lee.seoyeon'),
  }));
}

/** The alerting, administration, report and dashboard routes. */
export function adminRoutes(): Route[] {
  return [
    route('GET /api/v1/alerts/events', (r) => ok(alertEvents(r), { total: 48 })),
    route('GET /api/v1/alerts/rules', () => ok(RULES.map(rule))),
    route('GET /api/v1/alerts/rules/{ruleId}', (r) => {
      const index = RULES.findIndex((_, i) => RULE_ID(i + 1) === r.params.ruleId);
      const seed = RULES[Math.max(0, index)] ?? RULES[0];
      if (seed === undefined) {
        return failure(404, 'not_found');
      }
      return ok({
        rule: rule(seed, Math.max(0, index)),
        history: [0, 1, 2].map((v) => ({
          version: 5 - v,
          changed_at: iso(NOW - v * 3 * DAY),
          changed_by: 'u-0003',
          changed_by_name: u('lee.seoyeon'),
        })),
        template_diff:
          seed.template === null
            ? null
            : {
                template_key: seed.template,
                template_version: 3,
                rule_version: 2,
                changes: [{ field: 'for', rule: '3m', template: '5m' }],
              },
      });
    }),
    route('POST /api/v1/alerts/rules/preview', () => {
      const g = gridOf(NOW - DAY, NOW, 96);
      return ok({
        step_s: g.step / 1000,
        series: {
          ts: g.ts,
          value: wave('preview', g.ts.length, 0.008, {
            noise: 0.6,
            digits: 4,
            spike: { at: 70, width: 6, factor: 3 },
          }),
        },
        count: 2,
        max_duration_s: 1_260,
        firings: [
          { ts_start: iso(NOW - 6 * HOUR), ts_end: iso(NOW - 5.6 * HOUR), peak_value: 0.0241 },
        ],
        // Per-group preview and unit of a metric query rule (ADR-0011 C-295): not this rule.
        group_count: null,
        groups: null,
        groups_truncated: null,
        unit: null,
      });
    }),
    route('GET /api/v1/alerts/templates', () => ok(templates())),
    route('GET /api/v1/alerts/channels', () => ok(channels())),
    route('GET /api/v1/alerts/mutes', () =>
      ok([
        {
          mute_id: 'mute-1',
          target: { app: 5, env: u('prod'), instance: null, rule: null },
          from: iso(NOW - HOUR),
          to: iso(NOW + 3 * HOUR),
          reason: u('정산 배치 서버 OS 패치 작업 (CHG-20261204-07)'),
          created_at: iso(NOW - 2 * HOUR),
          created_by: 'u-0003',
        },
      ]),
    ),
    route('GET /api/v1/alerts/stats', () =>
      ok(
        RULES.slice(0, 7).map((r, i) => ({
          rule_id: RULE_ID(i + 1),
          name: u(r.name),
          firings: 14 - i * 2,
          avg_duration_s: 1_260 - i * 100,
          avg_time_to_ack_s: i === 3 ? null : 300 + i * 40,
          avg_time_to_resolve_s: 2_400 - i * 200,
        })),
      ),
    ),
    route('GET /api/v1/alerts/routing/policies', () => ok(policies())),
    route('GET /api/v1/alerts/routing/inhibitions', () => ok(inhibitions())),
    route('GET /api/v1/alerts/routing/history', () =>
      ok(
        [0, 1, 2, 3].map((i) => ({
          id: `rh-${String(i)}`,
          object_kind: i === 2 ? 'policy_order' : i === 3 ? 'inhibition' : 'policy',
          object_id: i === 2 ? null : `pol-${String(i + 1)}`,
          name:
            i === 2
              ? null
              : u(policies()[i]?.name ?? 'Instance down silences its latency and error alerts'),
          action: (['created', 'updated', 'reordered', 'created'] as const)[i] ?? 'created',
          version: i + 1,
          changed_at: iso(NOW - i * DAY),
          changed_by_name: u('lee.seoyeon'),
        })),
      ),
    ),
    route('POST /api/v1/alerts/routing/preview', () =>
      ok({
        results: [
          {
            labels: {
              app: u('payment-gateway-service'),
              env: u('prod'),
              team: u('payments'),
              severity: u('critical'),
            },
            severity: 'critical',
            matched_policies: [
              {
                policy_id: 'pol-1',
                name: u(policies()[0]?.name ?? ''),
                position: 0,
                continue: false,
              },
            ],
            channels: [
              { channel_id: CHANNELS[2]?.id ?? '', policy_id: 'pol-1', source: 'policy' },
              { channel_id: CHANNELS[0]?.id ?? '', policy_id: null, source: 'rule' },
            ],
            // Team and user recipients (ADR-0010 C-284 (5)): none in this world.
            teams: [],
            users: [],
            users_omitted: 0,
            inhibited_by: null,
            inhibition_rules: [],
          },
        ],
      }),
    ),
    route('GET /api/v1/admin/apps/{appId}/config', () => ok(appConfig())),
    route('GET /api/v1/admin/apps/{appId}/config/changes', () => ok(configChanges())),
    route('GET /api/v1/admin/config/changes/{changeId}', () => ok(configChanges()[1])),
    route('GET /api/v1/admin/apps/{appId}/tokens', (r) => ok(tokens(num(r, 'appId')))),
    route('GET /api/v1/admin/audit', () => ok(audit(), { next_cursor: 'cursor-2' })),
    route('GET /api/v1/admin/pending-registrations', () =>
      ok(
        [0, 1, 2].map((i) => ({
          id: 60 + i,
          name: u(
            [
              'order-api-canary-5f8d7c9b4-q2w3e',
              'payment-gateway-service-dr-0',
              'unknown-app-from-10.30.4.18',
            ][i] ?? '',
          ),
          env: u(i === 1 ? 'dr' : 'prod'),
          host: u(`ip-10-30-4-${String(18 + i)}.ap-northeast-2.compute.internal`),
          home_app_id: i === 2 ? null : i + 1,
          attempts: 3 + i * 9,
          first_attempt_at: iso(NOW - (i + 1) * HOUR),
          last_attempt_at: iso(NOW - (i + 1) * MINUTE),
        })),
      ),
    ),
    route('GET /api/v1/admin/settings/privacy', () =>
      ok({ default_ip_mode: 'masked', default_ip_mode_source: 'settings' }),
    ),
    route('GET /api/v1/admin/privacy/jobs/{jobId}', () => ok({ job_id: 'job-1', status: 'done' })),
    route('GET /api/v1/admin/settings/retention', () => ok(retention())),
    route('GET /api/v1/admin/storage/health', () => ok(storageHealth())),
    route('GET /api/v1/admin/users', () => ok(adminUsers())),
    route('GET /api/v1/auth/sessions', () =>
      ok(
        [0, 1, 2].map((i) => ({
          session_id: `sess-${String(i)}`,
          current: i === 0,
          kiosk: i === 2,
          created_at: iso(NOW - (i + 1) * 5 * HOUR),
          last_seen_at: iso(NOW - i * 40 * MINUTE),
          expires_at: iso(NOW + 8 * HOUR),
          ip: `10.20.31.${String(40 + i)}`,
          user_agent: u(
            [
              'Chrome 131 on Windows 11',
              'Safari 18 on macOS 15.1 (MacBook Pro)',
              'Chrome 131 on Linux (NOC wall display, kiosk)',
            ][i] ?? '',
          ),
        })),
      ),
    ),
    route('GET /api/v1/about', () => ok(about())),
    route('GET /api/v1/about/licenses', () => ok(licenses())),
    route('GET /api/v1/dashboards', () => ok(dashboardSummaries())),
    route('GET /api/v1/dashboards/{dashboardId}', (r) => ok(customDashboard(r))),
    route('GET /api/v1/reports', () => ok(Array.from({ length: 14 }, (_, i) => reportSummary(i)))),
    route('GET /api/v1/reports/schedules', () => ok(schedules())),
    route('GET /api/v1/reports/schedules/{scheduleId}', () => ok(schedules()[0])),
    route('GET /api/v1/reports/schedules/{scheduleId}/deliveries', () =>
      ok(
        report({ method: 'GET', path: '', query: new URLSearchParams(), body: null, params: {} })
          .deliveries,
      ),
    ),
    route('GET /api/v1/reports/{reportId}', (r) => ok(report(r))),
  ];
}
