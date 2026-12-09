// SPDX-License-Identifier: Apache-2.0
//
// Database monitoring targets (ADR-0011 C-295 (4), docs/14 `/api/v1/admin/integrations/*`,
// docs/15 `/admin/integrations`): the registered databases with the runner's status, their health
// per collection item, the dry connection test, the JDBC drivers and the collection items.
// Administrators only (`integrations.manage`).
//
// Until these operations are in the generated contract (docs/api/openapi.yaml → generated/
// schema.ts) this module calls them through the shared transport (CSRF, 401 refresh) and checks
// every answer with zod: an answer of another form is an `invalid_response` ApiError (an error
// state), never a half-rendered row. At integration the local schemas give way to the generated
// types.
//
// The password is write-only: requests carry it, no answer does (`password_set` only); the screen
// keeps a typed password in component state while the form is open and never in a query cache,
// browser storage or the URL. Names, hosts, accounts, driver file names, certificate subjects and
// the databases' own messages are Untrusted: SafeText only.
import { useQuery } from '@tanstack/react-query';

import { z } from '../../app/zod';
import { api } from '../client';
import { ApiError, networkError, toApiError } from '../errors';
import { untrusted, type Untrusted } from '../untrusted';

const BASE = '/api/v1/admin/integrations';

/** Monitored databases at most (TargetRules.MAX_TARGETS). */
export const TARGETS_MAX = 200;
/** Longest name, host, account, service and database name, password (TargetRules). */
export const NAME_MAX = 100;
export const HOST_MAX = 253;
export const IDENTIFIER_MAX = 128;
export const PASSWORD_MAX = 256;
/** Largest CA bundle (CaBundle.MAX_BYTES). */
export const CA_BUNDLE_MAX_BYTES = 1024 * 1024;
/** How often the list and the health refresh while the screen is open. */
export const STATUS_REFRESH_MS = 15_000;

export const VENDORS = ['postgresql', 'mysql', 'sqlserver', 'oracle'] as const;
export type Vendor = (typeof VENDORS)[number];
export const VARIANTS = ['self_hosted', 'aws_rds', 'aws_aurora'] as const;
export type Variant = (typeof VARIANTS)[number];
export const TLS_MODES = ['verify_full', 'require', 'native_encryption', 'disable'] as const;
export type TlsMode = (typeof TLS_MODES)[number];

/** Default ports (DatabaseIdentity.Vendor). */
/** CloudWatch credentials (docs/21 section 5.4): off, an IAM user's access key, the server's own role. */
export const CLOUDWATCH_MODES = ['off', 'access_key', 'instance_role'] as const;
export type CloudWatchMode = (typeof CLOUDWATCH_MODES)[number];
/** CloudWatch poll interval bounds in seconds (CloudWatchSettings). */
export const CLOUDWATCH_INTERVAL_MIN = 60;
export const CLOUDWATCH_INTERVAL_MAX = 3600;
/** AWS key formats (AwsRules): checked again by the server. */
export const ACCESS_KEY_ID_PATTERN = /^AKIA[A-Z0-9]{16}$/;
export const SECRET_ACCESS_KEY_PATTERN = /^[A-Za-z0-9/+=]{40}$/;
export const ROLE_ARN_PATTERN =
  /^arn:(aws|aws-cn|aws-us-gov):iam::[0-9]{12}:role\/[A-Za-z0-9+=,.@_/-]{1,512}$/;

/**
 * The read-only IAM policy the CloudWatch collection needs (the form shows it to copy). AssumeRole
 * is needed only on the role side when a role ARN is set.
 */
export const CLOUDWATCH_IAM_POLICY = `{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "ArgosCloudWatchRead",
      "Effect": "Allow",
      "Action": [
        "cloudwatch:GetMetricData",
        "rds:DescribeDBInstances",
        "rds:DescribeDBClusters",
        "rds:DescribeEvents"
      ],
      "Resource": "*"
    }
  ]
}`;

export const DEFAULT_PORT: Readonly<Record<Vendor, number>> = {
  postgresql: 5432,
  mysql: 3306,
  sqlserver: 1433,
  oracle: 1521,
};

/** TLS modes a vendor's driver supports (TlsMode.supportedBy). */
export function tlsModesFor(vendor: Vendor): readonly TlsMode[] {
  return vendor === 'oracle'
    ? ['verify_full', 'native_encryption', 'disable']
    : ['verify_full', 'require', 'disable'];
}

/** Variants a vendor exists in (Variant.supports: Aurora is PostgreSQL and MySQL only). */
export function variantsFor(vendor: Vendor): readonly Variant[] {
  return vendor === 'postgresql' || vendor === 'mysql' ? VARIANTS : ['self_hosted', 'aws_rds'];
}

// ---------------------------------------------------------------------------------------------
// The answers as this module expects them
// ---------------------------------------------------------------------------------------------

const Text = z.string().max(4096);
const Instant = z.string().max(40);
const Status = z.enum(['ok', 'warning', 'critical', 'unknown']);
const Support = z.enum(['supported', 'unverified', 'unsupported', 'unknown']);

const StatusDto = z.object({
  state: z.enum(['pending', 'connected', 'backoff', 'disabled', 'runner_disabled']),
  overall: Status,
  reason: Text.nullable(),
  hint: Text.nullable(),
  connected_since: Instant.nullable(),
  last_check_at: Instant.nullable(),
  next_check_at: Instant.nullable(),
  consecutive_failures: z.number().int().min(0),
});

const CloudWatchDto = z.object({
  enabled: z.boolean(),
  auth: z.enum(['access_key', 'instance_role']),
  access_key_id: z.string().max(32).nullable(),
  secret_set: z.boolean(),
  role_arn: Text.nullable(),
  external_id: Text.nullable(),
  instance_identifier: Text.nullable(),
  interval_seconds: z.number().int(),
  updated_at: Instant,
});

const TargetDto = z.object({
  target_id: z.string().max(64),
  name: Text,
  vendor: z.enum(VENDORS),
  variant: z.enum(VARIANTS),
  host: Text,
  port: z.number().int(),
  oracle_service: Text.nullable(),
  database: Text.nullable(),
  username: Text,
  password_set: z.boolean(),
  tls_mode: z.enum(TLS_MODES),
  ca_bundle: z
    .object({
      certificates: z.number().int(),
      sha256: z.string().max(64),
      earliest_expiry: Instant,
      subjects: z.array(Text).max(10),
    })
    .nullable(),
  driver: Text,
  driver_in_use: Text.nullable(),
  driver_version: Text.nullable(),
  driver_support: Support,
  aws_region: Text.nullable(),
  cluster_identifier: Text.nullable(),
  cluster_endpoint: Text.nullable(),
  reader_endpoint: Text.nullable(),
  items: z
    .array(
      z.object({
        id: z.string().max(64),
        enabled: z.boolean(),
        interval_seconds: z.number().int().nullable(),
        effective_interval_seconds: z.number().int(),
      }),
    )
    .max(64),
  enabled: z.boolean(),
  entity_id: z.string().max(24),
  identity_key: Text,
  cluster_entity_id: z.string().max(24).nullable(),
  server_version: Text.nullable(),
  server_version_text: Text.nullable(),
  status: StatusDto,
  warnings: z.array(z.string().max(64)).max(16),
  created_at: Instant,
  created_by: Text.nullable(),
  updated_at: Instant,
  updated_by: Text.nullable(),
  cloudwatch: CloudWatchDto.nullable().optional(),
});

const CloudWatchTestDto = z.object({
  status: z.enum(['ok', 'warning', 'failed']),
  reason: Text.nullable(),
  hint: Text.nullable(),
  duration_ms: z.number(),
  steps: z
    .array(
      z.object({
        step: z.enum(['credentials', 'instance', 'metrics', 'events']),
        status: z.enum(['ok', 'warning', 'failed', 'skipped']),
        reason: Text.nullable(),
        detail: Text.nullable(),
        duration_ms: z.number(),
      }),
    )
    .max(8),
  facts: z.record(z.string().max(64), Text),
});

const HealthDto = z.object({
  target_id: z.string().max(64),
  status: StatusDto,
  server_version: Text.nullable(),
  server_version_text: Text.nullable(),
  driver_in_use: Text.nullable(),
  driver_version: Text.nullable(),
  driver_support: Support,
  items: z
    .array(
      z.object({
        item: z.string().max(64),
        status: Status,
        reason: Text.nullable(),
        hint: Text.nullable(),
        detail: Text.nullable(),
        facts: z.record(z.string().max(64), Text),
        last_run_at: Instant.nullable(),
        last_ok_at: Instant.nullable(),
        duration_ms: z.number(),
        next_run_at: Instant.nullable(),
      }),
    )
    .max(64),
});

const TestDto = z.object({
  status: z.enum(['ok', 'warning', 'failed']),
  reason: Text.nullable(),
  hint: Text.nullable(),
  detail: Text.nullable(),
  duration_ms: z.number(),
  steps: z
    .array(
      z.object({
        step: z.enum(['driver', 'connect', 'version']),
        status: z.enum(['ok', 'warning', 'failed', 'skipped']),
        reason: Text.nullable(),
        duration_ms: z.number(),
      }),
    )
    .max(8),
  server_version: Text.nullable(),
  server_version_text: Text.nullable(),
  driver: Text.nullable(),
  driver_version: Text.nullable(),
  driver_support: Support,
  unsupported_settings: z.array(Text).max(16),
  refused_settings: z.array(Text).max(16),
  warnings: z.array(z.string().max(64)).max(16),
});

const JarDto = z.object({
  file: Text,
  size_bytes: z.number(),
  sha256: z.string().max(64).nullable(),
  version: Text.nullable(),
  vendor: z.string().max(32).nullable(),
  note: z.string().max(64).nullable(),
});

const DriversDto = z.object({
  directory: Text,
  directory_state: z.enum(['ok', 'missing', 'not_directory', 'unreadable', 'insecure_permissions']),
  scanned_at: Instant,
  vendors: z
    .array(
      z.object({
        vendor: z.enum(VENDORS),
        shipped: z.boolean(),
        candidates: z
          .array(
            z.object({
              id: Text,
              source: z.enum(['shipped', 'directory']),
              driver_class: Text,
              version: Text.nullable(),
              supported_servers: Text.nullable(),
              jar: JarDto.nullable(),
              helpers: z.array(JarDto).max(32),
              usable: z.boolean(),
              reason: z.string().max(64).nullable(),
              detail: Text.nullable(),
              used_by: z
                .array(z.object({ target_id: z.string().max(64), name: Text }))
                .max(TARGETS_MAX),
            }),
          )
          .max(64),
      }),
    )
    .max(8),
  ignored: z.array(JarDto).max(64),
});

const ItemDto = z.object({
  id: z.string().max(64),
  vendors: z.array(z.enum(VENDORS)).max(8),
  default_interval_seconds: z.number().int(),
  minimum_interval_seconds: z.number().int(),
  enabled_by_default: z.boolean(),
  optional: z.boolean(),
});

const Envelope = z.object({
  data: z.unknown(),
  meta: z.looseObject({ truncated: z.boolean().optional() }).nullable().optional(),
});

// ---------------------------------------------------------------------------------------------
// The normalised values the screen uses (collected and operator text branded Untrusted)
// ---------------------------------------------------------------------------------------------

export type ItemStatus = z.infer<typeof Status>;
export type DriverSupport = z.infer<typeof Support>;
export type TargetStatus = Omit<z.infer<typeof StatusDto>, 'reason' | 'hint'> & {
  readonly reason: string | null;
  readonly hint: Untrusted | null;
};

export interface Target {
  readonly id: string;
  readonly name: Untrusted;
  readonly vendor: Vendor;
  readonly variant: Variant;
  readonly host: Untrusted;
  readonly port: number;
  readonly oracleService: Untrusted | null;
  readonly database: Untrusted | null;
  readonly username: Untrusted;
  readonly passwordSet: boolean;
  readonly tlsMode: TlsMode;
  readonly caBundle: {
    readonly certificates: number;
    readonly sha256: string;
    readonly earliestExpiry: string;
    readonly subjects: readonly Untrusted[];
  } | null;
  /** `auto`, `shipped` or a jar file name. */
  readonly driver: Untrusted;
  readonly driverInUse: Untrusted | null;
  readonly driverVersion: Untrusted | null;
  readonly driverSupport: DriverSupport;
  readonly awsRegion: Untrusted | null;
  readonly clusterIdentifier: Untrusted | null;
  readonly clusterEndpoint: Untrusted | null;
  readonly readerEndpoint: Untrusted | null;
  readonly items: readonly {
    readonly id: string;
    readonly enabled: boolean;
    readonly intervalSeconds: number | null;
    readonly effectiveIntervalSeconds: number;
  }[];
  readonly enabled: boolean;
  readonly entityId: string;
  readonly identityKey: Untrusted;
  readonly serverVersion: Untrusted | null;
  readonly serverVersionText: Untrusted | null;
  readonly status: TargetStatus;
  readonly warnings: readonly string[];
  readonly createdAt: string;
  readonly createdBy: Untrusted | null;
  readonly updatedAt: string;
  readonly updatedBy: Untrusted | null;
  /** The CloudWatch settings of an AWS target, or null (docs/21 section 5.4). */
  readonly cloudwatch: CloudWatch | null;
}

/** CloudWatch settings as answered: the secret access key never, only `secretSet`. */
export interface CloudWatch {
  readonly enabled: boolean;
  readonly auth: 'access_key' | 'instance_role';
  /** The last four characters, the rest masked. */
  readonly accessKeyId: string | null;
  readonly secretSet: boolean;
  readonly roleArn: Untrusted | null;
  readonly externalId: Untrusted | null;
  readonly instanceIdentifier: Untrusted | null;
  readonly intervalSeconds: number;
  readonly updatedAt: string;
}

/** The CloudWatch fields of the form. */
export interface CloudWatchInput {
  readonly mode: CloudWatchMode;
  /** Whether the target has stored settings (off then removes them). */
  readonly stored: boolean;
  /** Empty with a stored secret: keep it (the masked id is not sent back). */
  readonly accessKeyId: string;
  /** Empty: keep the stored secret (same key id) or none (rejected). */
  readonly secretAccessKey: string;
  readonly roleArn: string;
  readonly externalId: string;
  readonly instanceIdentifier: string;
  readonly intervalSeconds: number | null;
}

export interface CloudWatchTestStep {
  readonly step: 'credentials' | 'instance' | 'metrics' | 'events';
  readonly status: 'ok' | 'warning' | 'failed' | 'skipped';
  readonly reason: string | null;
  readonly detail: Untrusted | null;
  readonly durationMs: number;
}

export interface CloudWatchTestResult {
  readonly status: 'ok' | 'warning' | 'failed';
  readonly reason: string | null;
  readonly hint: Untrusted | null;
  readonly durationMs: number;
  readonly steps: readonly CloudWatchTestStep[];
  readonly facts: readonly (readonly [string, Untrusted])[];
}

export interface ItemHealth {
  readonly item: string;
  readonly status: ItemStatus;
  readonly reason: string | null;
  readonly hint: Untrusted | null;
  readonly detail: Untrusted | null;
  readonly facts: readonly (readonly [string, Untrusted])[];
  readonly lastRunAt: string | null;
  readonly lastOkAt: string | null;
  readonly durationMs: number;
  readonly nextRunAt: string | null;
}

export interface TargetHealth {
  readonly status: TargetStatus;
  readonly serverVersion: Untrusted | null;
  readonly serverVersionText: Untrusted | null;
  readonly driverInUse: Untrusted | null;
  readonly driverVersion: Untrusted | null;
  readonly driverSupport: DriverSupport;
  readonly items: readonly ItemHealth[];
}

export interface TestStep {
  readonly step: 'driver' | 'connect' | 'version';
  readonly status: 'ok' | 'warning' | 'failed' | 'skipped';
  readonly reason: string | null;
  readonly durationMs: number;
}

export interface TestResult {
  readonly status: 'ok' | 'warning' | 'failed';
  readonly reason: string | null;
  readonly hint: Untrusted | null;
  readonly detail: Untrusted | null;
  readonly durationMs: number;
  readonly steps: readonly TestStep[];
  readonly serverVersion: Untrusted | null;
  readonly serverVersionText: Untrusted | null;
  readonly driver: Untrusted | null;
  readonly driverVersion: Untrusted | null;
  readonly driverSupport: DriverSupport;
  readonly unsupportedSettings: readonly Untrusted[];
  readonly refusedSettings: readonly Untrusted[];
  readonly warnings: readonly string[];
}

export interface DriverJar {
  readonly file: Untrusted;
  readonly sizeBytes: number;
  readonly sha256: string | null;
  readonly version: Untrusted | null;
  readonly vendor: string | null;
  readonly note: string | null;
}

export interface DriverCandidate {
  readonly id: Untrusted;
  readonly source: 'shipped' | 'directory';
  readonly driverClass: string;
  readonly version: Untrusted | null;
  readonly supportedServers: string | null;
  readonly jar: DriverJar | null;
  readonly helpers: readonly DriverJar[];
  readonly usable: boolean;
  readonly reason: string | null;
  readonly detail: Untrusted | null;
  readonly usedBy: readonly { readonly targetId: string; readonly name: Untrusted }[];
}

export interface Drivers {
  readonly directory: Untrusted;
  readonly directoryState: z.infer<typeof DriversDto>['directory_state'];
  readonly scannedAt: string;
  readonly vendors: readonly {
    readonly vendor: Vendor;
    readonly shipped: boolean;
    readonly candidates: readonly DriverCandidate[];
  }[];
  readonly ignored: readonly DriverJar[];
}

export type CollectionItem = z.infer<typeof ItemDto>;

/** The fields of a create, update or test request (absent fields are omitted). */
export interface TargetInput {
  readonly vendor: Vendor;
  readonly variant: Variant;
  readonly name: string;
  readonly host: string;
  readonly port: number | null;
  readonly oracleService: string;
  readonly database: string;
  readonly username: string;
  /** Empty: keep the stored password (update) or none (rejected on create). */
  readonly password: string;
  readonly tlsMode: TlsMode;
  /** null: keep the stored bundle; '': remove it; text: replace it. */
  readonly caBundle: string | null;
  /** `auto`, `shipped` or a jar file name. */
  readonly driver: string;
  readonly awsRegion: string;
  readonly clusterIdentifier: string;
  readonly clusterEndpoint: string;
  readonly readerEndpoint: string;
  readonly items: Readonly<Record<string, { enabled: boolean; intervalSeconds: number | null }>>;
  readonly enabled: boolean;
  /** AWS variants: the CloudWatch fields; absent keeps the stored settings. */
  readonly cloudwatch?: CloudWatchInput | undefined;
}

function u(value: string): Untrusted {
  return untrusted(value);
}

function un(value: string | null | undefined): Untrusted | null {
  return value === null || value === undefined ? null : untrusted(value);
}

function status(s: z.infer<typeof StatusDto>): TargetStatus {
  return { ...s, reason: s.reason, hint: un(s.hint) };
}

function target(t: z.infer<typeof TargetDto>): Target {
  return {
    id: t.target_id,
    name: u(t.name),
    vendor: t.vendor,
    variant: t.variant,
    host: u(t.host),
    port: t.port,
    oracleService: un(t.oracle_service),
    database: un(t.database),
    username: u(t.username),
    passwordSet: t.password_set,
    tlsMode: t.tls_mode,
    caBundle:
      t.ca_bundle === null
        ? null
        : {
            certificates: t.ca_bundle.certificates,
            sha256: t.ca_bundle.sha256,
            earliestExpiry: t.ca_bundle.earliest_expiry,
            subjects: t.ca_bundle.subjects.map(u),
          },
    driver: u(t.driver),
    driverInUse: un(t.driver_in_use),
    driverVersion: un(t.driver_version),
    driverSupport: t.driver_support,
    awsRegion: un(t.aws_region),
    clusterIdentifier: un(t.cluster_identifier),
    clusterEndpoint: un(t.cluster_endpoint),
    readerEndpoint: un(t.reader_endpoint),
    items: t.items.map((i) => ({
      id: i.id,
      enabled: i.enabled,
      intervalSeconds: i.interval_seconds,
      effectiveIntervalSeconds: i.effective_interval_seconds,
    })),
    enabled: t.enabled,
    entityId: t.entity_id,
    identityKey: u(t.identity_key),
    serverVersion: un(t.server_version),
    serverVersionText: un(t.server_version_text),
    status: status(t.status),
    warnings: t.warnings,
    createdAt: t.created_at,
    createdBy: un(t.created_by),
    updatedAt: t.updated_at,
    updatedBy: un(t.updated_by),
    cloudwatch:
      t.cloudwatch === null || t.cloudwatch === undefined
        ? null
        : {
            enabled: t.cloudwatch.enabled,
            auth: t.cloudwatch.auth,
            accessKeyId: t.cloudwatch.access_key_id,
            secretSet: t.cloudwatch.secret_set,
            roleArn: un(t.cloudwatch.role_arn),
            externalId: un(t.cloudwatch.external_id),
            instanceIdentifier: un(t.cloudwatch.instance_identifier),
            intervalSeconds: t.cloudwatch.interval_seconds,
            updatedAt: t.cloudwatch.updated_at,
          },
  };
}

/**
 * The `cloudwatch` object of a request, or undefined to send none (keep the stored settings).
 * The masked key id of a stored key is never sent back: an empty key id keeps the stored key id
 * and its secret.
 */
export function cloudwatchBody(c: CloudWatchInput): Record<string, unknown> | undefined {
  if (c.mode === 'off') {
    return c.stored ? { auth: 'access_key', remove: true } : undefined;
  }
  const body: Record<string, unknown> = { auth: c.mode };
  if (c.mode === 'access_key') {
    if (c.accessKeyId.trim() !== '') {
      body.access_key_id = c.accessKeyId.trim();
    }
    if (c.secretAccessKey !== '') {
      body.secret_access_key = c.secretAccessKey;
    }
  }
  for (const [key, value] of [
    ['role_arn', c.roleArn],
    ['external_id', c.externalId],
    ['instance_identifier', c.instanceIdentifier],
  ] as const) {
    if (value.trim() !== '') {
      body[key] = value.trim();
    }
  }
  if (c.intervalSeconds !== null) {
    body.interval_seconds = c.intervalSeconds;
  }
  return body;
}

function jar(j: z.infer<typeof JarDto>): DriverJar {
  return {
    file: u(j.file),
    sizeBytes: j.size_bytes,
    sha256: j.sha256,
    version: un(j.version),
    vendor: j.vendor,
    note: j.note,
  };
}

/**
 * The request body of a TargetInput (optional fields left out when empty). For a connection test
 * (`test` given) the name, the switch and the items are left out, and a saved target's id is added
 * when the stored password should be used.
 */
export function requestBody(
  input: TargetInput,
  test?: { readonly targetId?: string | undefined },
): Record<string, unknown> {
  const body: Record<string, unknown> = {
    vendor: input.vendor,
    variant: input.variant,
    name: input.name.trim(),
    host: input.host.trim(),
    username: input.username,
    tls_mode: input.tlsMode,
    driver: input.driver === '' ? 'auto' : input.driver,
    enabled: input.enabled,
  };
  if (input.port !== null) {
    body.port = input.port;
  }
  if (input.vendor === 'oracle' && input.oracleService.trim() !== '') {
    body.oracle_service = input.oracleService.trim();
  }
  if (input.vendor !== 'oracle' && input.database.trim() !== '') {
    body.database = input.database.trim();
  }
  if (input.password !== '') {
    body.password = input.password;
  }
  if (input.caBundle !== null) {
    body.ca_bundle = input.caBundle;
  }
  if (input.variant !== 'self_hosted') {
    for (const [key, value] of [
      ['aws_region', input.awsRegion],
      ['cluster_identifier', input.clusterIdentifier],
      ['cluster_endpoint', input.clusterEndpoint],
      ['reader_endpoint', input.readerEndpoint],
    ] as const) {
      if (value.trim() !== '') {
        body[key] = value.trim();
      }
    }
  }
  const items: Record<string, { enabled: boolean; interval_seconds: number | null }> = {};
  for (const [id, setting] of Object.entries(input.items)) {
    items[id] = { enabled: setting.enabled, interval_seconds: setting.intervalSeconds };
  }
  if (Object.keys(items).length > 0) {
    body.items = items;
  }
  if (input.variant !== 'self_hosted' && input.cloudwatch !== undefined && test === undefined) {
    const cw = cloudwatchBody(input.cloudwatch);
    if (cw !== undefined) {
      body.cloudwatch = cw;
    }
  }
  if (test !== undefined) {
    delete body.name;
    delete body.enabled;
    delete body.items;
    if (test.targetId !== undefined) {
      body.target_id = test.targetId;
    }
  }
  return body;
}

// ---------------------------------------------------------------------------------------------
// Requests
// ---------------------------------------------------------------------------------------------

function invalid(status: number): ApiError {
  return new ApiError({
    kind: 'invalid_response',
    status,
    code: 'invalid_response',
    message: 'The response does not have the documented form',
  });
}

async function request<T extends z.ZodType>(
  method: 'GET' | 'POST' | 'PUT' | 'DELETE',
  path: string,
  schema: T | null,
  body?: unknown,
  signal?: AbortSignal,
): Promise<{ data: z.infer<T>; truncated: boolean }> {
  const runtime = api();
  const headers: Record<string, string> = { Accept: 'application/json' };
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
  }
  const req = new Request(runtime.transport.url(path), {
    method,
    credentials: 'include',
    headers,
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    ...(signal === undefined ? {} : { signal }),
  });
  let response: Response;
  try {
    response = await runtime.transport.fetch(req);
  } catch (error) {
    if (error instanceof DOMException && error.name === 'AbortError') {
      throw error;
    }
    throw networkError();
  }
  let json: unknown = null;
  if (response.status !== 204) {
    try {
      json = await response.json();
    } catch {
      json = null;
    }
  }
  if (!response.ok) {
    throw toApiError(response, json);
  }
  if (schema === null) {
    return { data: undefined as z.infer<T>, truncated: false };
  }
  const envelope = Envelope.safeParse(json);
  if (!envelope.success) {
    throw invalid(response.status);
  }
  const data = schema.safeParse(envelope.data.data);
  if (!data.success) {
    throw invalid(response.status);
  }
  return { data: data.data, truncated: envelope.data.meta?.truncated === true };
}

export const integrationKeys = {
  all: () => ['admin', 'integrations'] as const,
  targets: () => ['admin', 'integrations', 'targets'] as const,
  health: (id: string) => ['admin', 'integrations', 'health', id] as const,
  drivers: () => ['admin', 'integrations', 'drivers'] as const,
  items: () => ['admin', 'integrations', 'items'] as const,
};

export async function listTargets(
  signal?: AbortSignal,
): Promise<{ targets: Target[]; truncated: boolean }> {
  const r = await request(
    'GET',
    `${BASE}/targets`,
    z.array(TargetDto).max(TARGETS_MAX + 1),
    undefined,
    signal,
  );
  return { targets: r.data.map(target), truncated: r.truncated };
}

export async function createTarget(input: TargetInput): Promise<Target> {
  return target((await request('POST', `${BASE}/targets`, TargetDto, requestBody(input))).data);
}

export async function updateTarget(id: string, input: TargetInput): Promise<Target> {
  return target(
    (
      await request(
        'PUT',
        `${BASE}/targets/${encodeURIComponent(id)}`,
        TargetDto,
        requestBody(input),
      )
    ).data,
  );
}

export async function deleteTarget(id: string): Promise<void> {
  await request('DELETE', `${BASE}/targets/${encodeURIComponent(id)}`, null);
}

/** A dry connection test; with `targetId` and no password the stored one is used. */
export async function testConnection(input: TargetInput, targetId?: string): Promise<TestResult> {
  const r = (
    await request('POST', `${BASE}/targets/test`, TestDto, requestBody(input, { targetId }))
  ).data;
  return {
    status: r.status,
    reason: r.reason,
    hint: un(r.hint),
    detail: un(r.detail),
    durationMs: r.duration_ms,
    steps: r.steps.map((s) => ({
      step: s.step,
      status: s.status,
      reason: s.reason,
      durationMs: s.duration_ms,
    })),
    serverVersion: un(r.server_version),
    serverVersionText: un(r.server_version_text),
    driver: un(r.driver),
    driverVersion: un(r.driver_version),
    driverSupport: r.driver_support,
    unsupportedSettings: r.unsupported_settings.map(u),
    refusedSettings: r.refused_settings.map(u),
    warnings: r.warnings,
  };
}

/**
 * The CloudWatch access test (credentials, instance, one metric, events) of the form's fields;
 * with `targetId` and no secret the stored one is used when the key id is unchanged.
 */
export async function testCloudWatch(
  input: TargetInput,
  cloudwatch: CloudWatchInput,
  targetId?: string,
): Promise<CloudWatchTestResult> {
  const body: Record<string, unknown> = {
    vendor: input.vendor,
    variant: input.variant,
    host: input.host.trim(),
    aws_region: input.awsRegion.trim(),
    cloudwatch: cloudwatchBody({
      ...cloudwatch,
      mode: cloudwatch.mode === 'off' ? 'access_key' : cloudwatch.mode,
    }),
  };
  if (input.clusterIdentifier.trim() !== '') {
    body.cluster_identifier = input.clusterIdentifier.trim();
  }
  if (targetId !== undefined) {
    body.target_id = targetId;
  }
  const r = (await request('POST', `${BASE}/targets/test-cloudwatch`, CloudWatchTestDto, body))
    .data;
  return {
    status: r.status,
    reason: r.reason,
    hint: un(r.hint),
    durationMs: r.duration_ms,
    steps: r.steps.map((s) => ({
      step: s.step,
      status: s.status,
      reason: s.reason,
      detail: un(s.detail),
      durationMs: s.duration_ms,
    })),
    facts: Object.entries(r.facts)
      .sort(([a], [b]) => a.localeCompare(b))
      .map(([k, v]) => [k, u(v)] as const),
  };
}

export async function getHealth(id: string, signal?: AbortSignal): Promise<TargetHealth> {
  const h = (
    await request(
      'GET',
      `${BASE}/targets/${encodeURIComponent(id)}/health`,
      HealthDto,
      undefined,
      signal,
    )
  ).data;
  return {
    status: status(h.status),
    serverVersion: un(h.server_version),
    serverVersionText: un(h.server_version_text),
    driverInUse: un(h.driver_in_use),
    driverVersion: un(h.driver_version),
    driverSupport: h.driver_support,
    items: h.items.map((i) => ({
      item: i.item,
      status: i.status,
      reason: i.reason,
      hint: un(i.hint),
      detail: un(i.detail),
      facts: Object.entries(i.facts)
        .sort(([a], [b]) => a.localeCompare(b))
        .map(([k, v]) => [k, u(v)] as const),
      lastRunAt: i.last_run_at,
      lastOkAt: i.last_ok_at,
      durationMs: i.duration_ms,
      nextRunAt: i.next_run_at,
    })),
  };
}

export async function getDrivers(signal?: AbortSignal): Promise<Drivers> {
  const d = (await request('GET', `${BASE}/drivers`, DriversDto, undefined, signal)).data;
  return {
    directory: u(d.directory),
    directoryState: d.directory_state,
    scannedAt: d.scanned_at,
    vendors: d.vendors.map((v) => ({
      vendor: v.vendor,
      shipped: v.shipped,
      candidates: v.candidates.map((c) => ({
        id: u(c.id),
        source: c.source,
        driverClass: c.driver_class,
        version: un(c.version),
        supportedServers: c.supported_servers,
        jar: c.jar === null ? null : jar(c.jar),
        helpers: c.helpers.map(jar),
        usable: c.usable,
        reason: c.reason,
        detail: un(c.detail),
        usedBy: c.used_by.map((x) => ({ targetId: x.target_id, name: u(x.name) })),
      })),
    })),
    ignored: d.ignored.map(jar),
  };
}

export async function getItems(signal?: AbortSignal): Promise<CollectionItem[]> {
  return (await request('GET', `${BASE}/items`, z.array(ItemDto).max(64), undefined, signal)).data;
}

export function useTargets() {
  return useQuery({
    queryKey: integrationKeys.targets(),
    queryFn: ({ signal }) => listTargets(signal),
    refetchInterval: STATUS_REFRESH_MS,
    staleTime: 5_000,
  });
}

export function useTargetHealth(id: string | null) {
  return useQuery({
    queryKey: integrationKeys.health(id ?? ''),
    queryFn: ({ signal }) => getHealth(id ?? '', signal),
    enabled: id !== null,
    refetchInterval: STATUS_REFRESH_MS,
  });
}

export function useDrivers() {
  return useQuery({
    queryKey: integrationKeys.drivers(),
    queryFn: ({ signal }) => getDrivers(signal),
    staleTime: 30_000,
  });
}

export function useCollectionItems() {
  return useQuery({
    queryKey: integrationKeys.items(),
    queryFn: ({ signal }) => getItems(signal),
    staleTime: 300_000,
  });
}

/** The drivers a target of `vendor` can select: `auto` first, then each usable candidate. */
export function driverChoices(
  drivers: Drivers | undefined,
  vendor: Vendor,
): readonly DriverCandidate[] {
  return drivers?.vendors.find((v) => v.vendor === vendor)?.candidates ?? [];
}

/** An AWS cluster, reader or custom endpoint (TargetRules.warnings: connect to an instance). */
export function looksLikeClusterEndpoint(host: string): boolean {
  return /\.cluster-(?:ro-|custom-)?[a-z0-9]+\./i.test(`${host}.`);
}
