// SPDX-License-Identifier: Apache-2.0
//
// Response bodies of the host, Kafka, AWS account and host agent APIs for the infrastructure
// screens' tests (docs/27 §4, ADR-0011 C-333~C-337). `patch` replaces fields.

export const HOST_ROCKY = '7001';
export const HOST_EC2 = '7002';
export const HOST_DOWN = '7003';
export const CLUSTER_ID = '8001';
export const CLUSTER_MSK = '8002';
export const GROUP_ID = '8101';
export const BROKER_ENTITY = '8201';

type Body = Record<string, unknown>;

export function hostRow(entityId: string, name: string, patch: Body = {}): Body {
  return {
    entity_id: entityId,
    name,
    status: 'up',
    sources: ['host_agent'],
    env: 'prod',
    tags: { env: 'prod', team: 'Payments', os: 'rocky' },
    cpu_utilization: 42.5,
    memory_utilization: 61,
    disk_max_utilization: 70,
    load_5m_per_cpu: 0.4,
    last_report: '2026-12-13T09:59:30.000Z',
    last_seen: '2026-12-13T09:59:30.000Z',
    agent_version: null,
    agent_outdated: null,
    settings: null,
    ...patch,
  };
}

export function hostList(rows: readonly Body[], truncated = false): Body {
  return { hosts: rows, truncated };
}

export function hostDetail(row: Body, patch: Body = {}): Body {
  return {
    host: row,
    aliases: [],
    agent: {
      agent_version: '0.166.0',
      os: 'Rocky Linux 9.4',
      first_report: '2026-12-01T00:00:00.000Z',
      last_report: '2026-12-13T09:59:30.000Z',
      state: 'active',
      up: true,
      agent_outdated: false,
      expected_version: '0.166.0',
      settings: null,
    },
    cpu_count: 8,
    memory_total_bytes: 16 * 1024 ** 3,
    swap_utilization: 3,
    uptime_seconds: 86_400 * 12,
    filesystems: [
      {
        mountpoint: '/',
        size_bytes: 50 * 1024 ** 3,
        used_bytes: 47 * 1024 ** 3,
        utilization: 96,
        inodes_utilization: 12,
      },
      {
        mountpoint: '/data',
        size_bytes: 500 * 1024 ** 3,
        used_bytes: 100 * 1024 ** 3,
        utilization: 20,
        inodes_utilization: 3,
      },
    ],
    processes: [
      { process: 'java', count: 2, cpu_percent: 35, memory_rss_bytes: 2 * 1024 ** 3 },
      { process: 'nginx', count: 0, cpu_percent: null, memory_rss_bytes: null },
    ],
    nginx: [
      {
        endpoint: 'http://127.0.0.1:8080/nginx_status',
        up: 1,
        connections_active: 12,
        last_seen: '2026-12-13T09:59:30.000Z',
      },
    ],
    instances: [{ entity_id: '9001', app_id: 3, instance_id: 41, name: 'order-api-1' }],
    ...patch,
  };
}

export function ec2Instance(entityId: string, name: string, patch: Body = {}): Body {
  return {
    entity_id: entityId,
    account_id: 'acc-1',
    instance_id: 'i-0abc1234def567890',
    instance_type: 'm6i.large',
    availability_zone: 'ap-northeast-2a',
    region: 'ap-northeast-2',
    state: 'running',
    status_checks: { system: 'ok', instance: 'impaired', ebs: 'ok' },
    scheduled_events: [
      {
        code: 'system-reboot',
        description: 'Scheduled reboot',
        not_before: '2026-12-20T01:00:00.000Z',
      },
    ],
    launch_time: '2026-11-01T00:00:00.000Z',
    name,
    private_dns_name: 'ip-10-0-0-1.ec2.internal',
    seen_at: '2026-12-13T09:59:00.000Z',
    tags: { Name: name },
    // C-347: the CloudWatch period of the instance (an integer on the wire).
    period_seconds: 300,
    ...patch,
  };
}

export function clusterRow(entityId: string, name: string, patch: Body = {}): Body {
  return {
    entity_id: entityId,
    name,
    state: 'up',
    reason: null,
    hint: null,
    sources: ['admin_client'],
    env: 'prod',
    kafka_cluster_id: 'kc-abc',
    msk_cluster_arn: null,
    brokers_up: 3,
    brokers_expected: 3,
    controller_present: true,
    partitions_offline: 0,
    partitions_under_replicated: 0,
    partitions_under_min_isr: 0,
    topics: 12,
    topics_inflow_stopped: 0,
    consumer_groups: 4,
    groups_stalled: 0,
    groups_inactive_with_lag: 0,
    max_lag_seconds: 3,
    last_poll_at: '2026-12-13T09:59:40.000Z',
    ...patch,
  };
}

export function brokerRow(id: string, patch: Body = {}): Body {
  return {
    broker_id: id,
    entity_id: null,
    host: `kafka-${id}.internal`,
    host_entity_id: null,
    port: 9092,
    rack: 'az-a',
    up: true,
    cpu_user_percent: null,
    disk_used_percent: null,
    last_seen: '2026-12-13T09:59:40.000Z',
    ...patch,
  };
}

export function topicRow(name: string, patch: Body = {}): Body {
  return {
    name,
    internal: false,
    partitions: 6,
    partitions_offline: 0,
    partitions_under_replicated: 0,
    partitions_under_min_isr: 0,
    messages_in_per_sec: 120.5,
    watched: false,
    idle_seconds: null,
    max_idle_seconds: null,
    inflow_stopped: false,
    ...patch,
  };
}

export function groupRow(groupId: string, patch: Body = {}): Body {
  return {
    entity_id: GROUP_ID,
    group_id: groupId,
    state: 'Stable',
    members: 3,
    topics: 1,
    lag: 120,
    lag_seconds: 4,
    stalled: false,
    inactive_with_lag: false,
    offsets_unavailable: false,
    ...patch,
  };
}

export function clusterDetail(row: Body, patch: Body = {}): Body {
  return {
    cluster: row,
    controller_id: 1,
    brokers: [brokerRow('1'), brokerRow('2'), brokerRow('3')],
    topics: [topicRow('orders')],
    groups: [groupRow('order-consumer')],
    limit_exceeded: false,
    snapshot_at: '2026-12-13T09:59:40.000Z',
    ...patch,
  };
}

export function groupDetail(patch: Body = {}): Body {
  return {
    cluster_entity_id: CLUSTER_ID,
    cluster_name: 'orders-kafka',
    group: groupRow('order-consumer'),
    sources: ['admin_client'],
    snapshot_at: '2026-12-13T09:59:40.000Z',
    topics: [
      {
        topic: 'orders',
        partitions: 6,
        lag: 100,
        lag_max: 60,
        lag_seconds: 4,
        lag_seconds_lower_bound: false,
        stalled: false,
      },
      {
        topic: 'refunds',
        partitions: 3,
        lag: 20,
        lag_max: 20,
        lag_seconds: 900,
        lag_seconds_lower_bound: true,
        stalled: true,
      },
    ],
    ...patch,
  };
}

export function mskCluster(entityId: string, name: string, patch: Body = {}): Body {
  return {
    entity_id: entityId,
    account_id: 'acc-1',
    arn: `arn:aws:kafka:ap-northeast-2:123456789012:cluster/${name}/uuid`,
    name,
    region: 'ap-northeast-2',
    state: 'ACTIVE',
    cluster_type: 'PROVISIONED',
    kafka_version: '3.6.0',
    broker_instance_type: 'kafka.m5.large',
    broker_count: 3,
    broker_ids: [1, 2, 3],
    storage_gib: 1000,
    consumer_groups: 2,
    flow_watched: true,
    seen_at: '2026-12-13T09:59:00.000Z',
    ...patch,
  };
}

export function activeAlert(id: string, group: Record<string, string>, patch: Body = {}): Body {
  return {
    event_id: id,
    ts: '2026-12-13T09:50:00.000Z',
    state: 'FIRING',
    severity: 'critical',
    app: null,
    env: 'prod',
    target: { type: 'host', id: '0', name: 'host' },
    rule: { id: `rule-${id}`, name: 'Host down', metric: 'host_agent_up', unit: 'count' },
    value: 0,
    threshold: 1,
    duration_s: 600,
    acked_by: null,
    acked_at: null,
    note: null,
    deeplink: `/alerts?alert=${id}`,
    ack_expires_at: null,
    held_by_maintenance: null,
    group,
    ...patch,
  };
}

// ---------------------------------------------------------------------------------------------
// Administration
// ---------------------------------------------------------------------------------------------

export const AWS_ACCOUNT_ID = '11111111-2222-4333-8444-555555555555';
export const KAFKA_CONFIG_ID = '22222222-3333-4444-8555-666666666666';
export const TOKEN_ID = '33333333-4444-4555-8666-777777777777';

export function costView(patch: Body = {}): Body {
  return {
    status: 'ok',
    estimate_usd: 12.5,
    requested_usd: 12.5,
    limit_usd: 50,
    metrics_per_poll: 145,
    requested_per_poll: 145,
    dropped_per_poll: 0,
    dropped_targets: 0,
    checked_at: '2026-12-13T09:55:00.000Z',
    ...patch,
  };
}

export function inventory(patch: Body = {}): Body {
  return {
    instances: 12,
    clusters: 1,
    brokers: 3,
    burstable: 2,
    consumer_lag_pairs: 4,
    metrics_per_poll: 145,
    cwagent_series: 0,
    extra_series: 0,
    ...patch,
  };
}

export function awsAccount(patch: Body = {}): Body {
  return {
    id: AWS_ACCOUNT_ID,
    name: 'prod-aws',
    enabled: true,
    auth: 'access_key',
    access_key_id: 'AKIA************WXYZ',
    secret_set: true,
    role_arn: null,
    external_id: null,
    regions: ['ap-northeast-2'],
    services: ['ec2', 'msk'],
    ec2_tag_filters: { Environment: 'prod' },
    env_tag: 'Environment',
    team_tag: 'Team',
    name_tag: null,
    flow_watch_clusters: ['orders-msk'],
    status_interval_seconds: 60,
    cloudwatch_interval_seconds: 300,
    monthly_cost_limit_usd: 50,
    estimate_usd: 12.5,
    cost: costView(),
    inventory: inventory(),
    // C-347 CloudWatch depth (defaults of a connection saved before it).
    period: 'auto',
    settle_minutes: 3,
    cwagent_namespace: 'CWAgent',
    extra_metrics: [],
    import_tags: true,
    exclude_tag_keys: [],
    endpoints: [],
    teams: [],
    region_status: [
      {
        region: 'ap-northeast-2',
        aws_account: '123456789012',
        inventory: inventory(),
        serverless_clusters: 0,
        extra_metrics: [],
        items: [
          {
            item: 'ec2',
            status: 'ok',
            reason: null,
            hint: null,
            permission: null,
            detail: null,
            checked_at: '2026-12-13T09:55:00.000Z',
            last_ok_at: '2026-12-13T09:55:00.000Z',
          },
          {
            item: 'cloudwatch',
            status: 'critical',
            reason: 'aws_access_denied',
            hint: 'Grant cloudwatch:GetMetricData',
            permission: 'cloudwatch:GetMetricData',
            detail: null,
            checked_at: '2026-12-13T09:55:00.000Z',
            last_ok_at: null,
          },
        ],
      },
    ],
    created_at: '2026-12-01T00:00:00.000Z',
    updated_at: '2026-12-12T00:00:00.000Z',
    ...patch,
  };
}

export function awsTestResult(patch: Body = {}): Body {
  return {
    ok: false,
    aws_account: null,
    estimate_usd: 0,
    monthly_cost_limit_usd: 50,
    inventory: inventory({ instances: 0, clusters: 0, brokers: 0, metrics_per_poll: 0 }),
    steps: [
      {
        region: 'ap-northeast-2',
        item: 'sts',
        status: 'critical',
        reason: 'aws_auth_failed',
        hint: 'Check the access key ID and the secret access key.',
        permission: null,
        detail: 'The security token included in the request is invalid.',
        found: {},
      },
    ],
    ...patch,
  };
}

export function kafkaHealth(patch: Body = {}): Body {
  return {
    state: 'ok',
    reason: null,
    hint: null,
    detail: null,
    duration_ms: 120,
    facts: {},
    last_ok_at: '2026-12-13T09:59:40.000Z',
    last_run_at: '2026-12-13T09:59:40.000Z',
    next_run_at: '2026-12-13T10:00:10.000Z',
    ...patch,
  };
}

export function kafkaConfig(patch: Body = {}): Body {
  return {
    id: KAFKA_CONFIG_ID,
    name: 'orders-kafka',
    enabled: true,
    env: 'prod',
    bootstrap_servers: ['b-1.kafka.internal:9096', 'b-2.kafka.internal:9096'],
    security_protocol: 'sasl_ssl',
    sasl_mechanism: 'scram_sha_512',
    username: 'argos-monitor',
    password_set: true,
    aws_role_arn: null,
    msk_cluster_arn: null,
    ca_bundle: null,
    ca_bundle_sha256: null,
    tls_verify_hostname: true,
    topic_include: null,
    topic_exclude: null,
    group_include: null,
    group_exclude: null,
    watched_topics: [{ pattern: 'orders', regex: false, max_idle_seconds: 600 }],
    stall_window_seconds: 300,
    expected_brokers: 3,
    interval_seconds: 30,
    team_ids: [],
    entity_id: CLUSTER_ID,
    kafka_cluster_id: 'kc-abc',
    health: kafkaHealth(),
    created_at: '2026-12-01T00:00:00.000Z',
    created_by: 'admin',
    updated_at: '2026-12-12T00:00:00.000Z',
    updated_by: 'admin',
    ...patch,
  };
}

export function kafkaTestResult(patch: Body = {}): Body {
  return {
    status: 'failed',
    reason: 'kafka_unreachable',
    hint: 'Check the bootstrap servers and the firewall.',
    duration_ms: 5000,
    facts: {},
    steps: [
      {
        step: 'connect',
        status: 'failed',
        reason: 'kafka_unreachable',
        detail: 'Connection to node -1 could not be established',
        duration_ms: 5000,
      },
      { step: 'topics', status: 'skipped', reason: null, detail: null, duration_ms: 0 },
    ],
    ...patch,
  };
}

export function hostToken(patch: Body = {}): Body {
  return {
    token_id: TOKEN_ID,
    name: 'rocky-prod',
    prefix: 'argos_h_ab12',
    state: 'active',
    created_at: '2026-12-01T00:00:00.000Z',
    created_by: 'admin',
    expires_at: null,
    last_used_at: '2026-12-13T09:59:30.000Z',
    revoked_at: null,
    teams: [],
    hosts: 2,
    default_profile_id: null,
    ...patch,
  };
}

export function hostAgentRow(entityId: string, host: string, patch: Body = {}): Body {
  return {
    entity_id: entityId,
    host,
    agent_version: '0.166.0',
    os: 'Rocky Linux 9.4',
    up: true,
    state: 'active',
    first_report: '2026-12-01T00:00:00.000Z',
    last_report: '2026-12-13T09:59:30.000Z',
    retired_at: null,
    token_id: TOKEN_ID,
    bound_at: '2026-12-01T00:00:00.000Z',
    nginx: [],
    agent_outdated: false,
    settings: null,
    ...patch,
  };
}

export function hostAgentConfig(patch: Body = {}): Body {
  return {
    file_name: 'config.yaml',
    collector_version: '0.166.0',
    config: 'receivers:\n  hostmetrics: {}\n',
    install_command:
      "sudo sh install.sh --server argos.internal:9100 --token-file /root/argos-host-token --ec2 auto --process 'java=java' --package <otelcol-contrib rpm>",
    mode: 'local',
    ...patch,
  };
}

// ---------------------------------------------------------------------------------------------
// Host agent remote settings and data (ADR-0011 C-342~C-344)
// ---------------------------------------------------------------------------------------------

export const PROFILE_DEFAULT = '11111111-2222-4333-8444-555555555555';
export const PROFILE_WEB = '66666666-7777-4888-8999-aaaaaaaaaaaa';

/** The `settings` of a host agent host (HostSettingsFacts). */
export function hostSettings(patch: Body = {}): Body {
  return {
    profile_id: PROFILE_WEB,
    profile_name: 'web',
    profile_source: 'host',
    desired_version: 3,
    applied_version: 3,
    sync_state: 'applied',
    reason: null,
    last_sync: '2026-12-13T09:59:00.000Z',
    last_status: '2026-12-13T09:58:00.000Z',
    sync_version: '1',
    mode: 'remote',
    policy: { remote_settings: 'on', logs: 'on', log_roots: '/var/log,/opt', caps: 'logs' },
    reported_version: 3,
    reported_mode: 'remote',
    ...patch,
  };
}

/** A collection profile (ProfileResponse). */
export function hostAgentProfile(patch: Body = {}): Body {
  return {
    id: PROFILE_WEB,
    name: 'web',
    description: 'nginx front ends',
    built_in: false,
    version: 3,
    options:
      '--env prod\n--process java=^java$\n--log /var/log/app/*.log=file\n--journald=sshd.service\n',
    lines: [
      '--env prod',
      '--process java=^java$',
      '--log /var/log/app/*.log=file',
      '--journald=sshd.service',
    ],
    hosts: 2,
    tokens: 1,
    updated_at: '2026-12-13T09:00:00.000Z',
    updated_by: 'admin',
    warnings: [],
    ...patch,
  };
}

/** The built-in Default profile. */
export function defaultProfile(patch: Body = {}): Body {
  return hostAgentProfile({
    id: PROFILE_DEFAULT,
    name: 'Default',
    description: '',
    built_in: true,
    version: 1,
    options: '',
    lines: [],
    hosts: 5,
    tokens: 0,
    updated_by: null,
    ...patch,
  });
}

/** A profile preview (PreviewResponse). */
export function profilePreview(patch: Body = {}): Body {
  return {
    valid: true,
    version: 0,
    collector_version: '0.166.0',
    lines: [],
    problems: [],
    warnings: [],
    settings_body: '',
    config: 'receivers:\n  hostmetrics: {}\n',
    ...patch,
  };
}

export function hostTopProcesses(entityId: string, patch: Body = {}): Body {
  return {
    entity_id: entityId,
    at: '2026-12-13T10:00:00.000Z',
    snapshot_at: '2026-12-13T09:59:40.000Z',
    sort: 'cpu',
    processes: [
      { name: 'java', processes: 2, cpu_percent: 85.5, rss_bytes: 2 * 1024 ** 3 },
      { name: 'nginx', processes: 5, cpu_percent: 4, rss_bytes: 64 * 1024 ** 2 },
    ],
    ...patch,
  };
}

export function hostChecks(entityId: string, patch: Body = {}): Body {
  return {
    entity_id: entityId,
    checks: [
      {
        name: 'health',
        up: true,
        status: 200,
        duration_ms: 12.5,
        last_at: '2026-12-13T09:59:00.000Z',
        since: '2026-12-13T08:00:00.000Z',
        since_window_start: false,
        stale: false,
      },
      {
        name: 'payment',
        up: false,
        status: 0,
        duration_ms: 10000,
        last_at: '2026-12-13T09:59:00.000Z',
        since: '2026-12-13T09:40:00.000Z',
        since_window_start: false,
        stale: false,
      },
    ],
    ...patch,
  };
}

export function hostAgentHealth(entityId: string, patch: Body = {}): Body {
  return {
    entity_id: entityId,
    reporting: true,
    // As the agent reports them: the metrics queue counts requests, the persistent log queue bytes.
    queues: [
      { exporter: 'otlp_grpc/argos', signal: 'metrics', size: 1, capacity: 100, percent: 1 },
      {
        exporter: 'otlp_grpc/argos_logs',
        signal: 'logs',
        size: 966_367_642,
        capacity: 1_073_741_824,
        percent: 90,
      },
    ],
    send_failed_1h: { logs: 12, metrics: 0 },
    refused_1h: { metrics: 0 },
    memory_bytes: 120 * 1024 ** 2,
    uptime_seconds: 3600 * 5,
    ...patch,
  };
}

export function hostLogSources(entityId: string, patch: Body = {}): Body {
  return {
    entity_id: entityId,
    mode: 'remote',
    settings_version: 3,
    truncated: false,
    sources: [
      {
        source: 'app',
        pattern: '/var/log/app/*.log',
        option: 'log',
        state: 'receiving',
        last_line: '2026-12-13T09:59:50.000Z',
        lines_1h: 1200,
        lines_24h: 30000,
        files: [
          {
            file: '/var/log/app/a.log',
            last_line: '2026-12-13T09:59:50.000Z',
            lines_1h: 1200,
            lines_24h: 30000,
          },
        ],
      },
      {
        source: 'nginx',
        pattern: '/var/log/nginx/access.log',
        option: 'nginx_access_log',
        state: 'silent',
        last_line: '2026-12-13T06:00:00.000Z',
        lines_1h: 0,
        lines_24h: 500,
        files: [],
      },
      {
        source: 'journald',
        pattern: null,
        option: 'journald',
        state: 'not_seen',
        last_line: null,
        lines_1h: 0,
        lines_24h: 0,
        files: [],
      },
    ],
    ...patch,
  };
}
