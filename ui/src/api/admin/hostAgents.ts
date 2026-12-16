// SPDX-License-Identifier: Apache-2.0
//
// Server calls of Administration > Integrations > Host agents (docs/27 §3.3, §4, ADR-0011 C-336,
// C-339, C-340, C-341): the host tokens (list, issue with an expiry or explicitly none and with
// the teams its hosts join, revoke), the hosts that reported through a host agent (retire, make
// active again, rebind to a token) and the agent configuration with its install.sh command line
// for the choices of the install form (metrics, and since C-340 the log files, nginx logs and
// system journal). Generated types only (03 §3.3).
//
// Secrets (SEC-01, SEC-52): an issued token is returned once; the caller shows it in a one-time
// dialog from component state and never caches, stores or puts it in a URL. The configuration and
// the install command never carry a token (the host reads it from its token file).
import { useQuery, type UseQueryResult } from '@tanstack/react-query';

import { api, expectNoContent, unwrap, type Enveloped, type EnvelopeOf } from '../client';
import type { components } from '../generated/schema';

type Schemas = components['schemas'];

export type HostToken = Schemas['HostTokenView'];
export type IssuedHostToken = Schemas['IssuedHostTokenResponse'];
export type HostAgent = Schemas['HostAgentRow'];
export type HostAgentConfig = Schemas['HostAgentConfigView'];

/** Days a new token may live (1..3650; no expiry is a choice of its own, C-339 (3)). */
export const HOST_TOKEN_DAYS_MAX = 3650;
/** Days a new token lives unless the administrator chooses otherwise (the server's default). */
export const HOST_TOKEN_DAYS_DEFAULT = 365;
/** Teams a host token gives its hosts (IssueHostTokenRequest.teams, C-341 (1)). */
export const HOST_TOKEN_TEAMS_MAX = 20;
/**
 * Most watched processes and nginx status pages of one install (HostAgentConfigRenderer
 * MAX_PROCESSES, HostAgentTracker.MAX_NGINX).
 */
export const HOST_PROCESSES_MAX = 50;
export const HOST_NGINX_MAX = 8;
/** `name` or `name=regex` (HostAgentConfigRenderer.process). */
export const HOST_PROCESS_NAME_PATTERN = /^[A-Za-z0-9._-]{1,64}(=.{1,256})?$/;
/**
 * Log choices of one install (HostAgentConfigRenderer, docs/27 §3.3.10): `--log` lines, nginx
 * access and error log paths, journal units.
 */
export const HOST_LOGS_MAX = 20;
export const HOST_NGINX_LOGS_MAX = 8;
export const HOST_JOURNALD_UNITS_MAX = 50;
/** A `--log` source name (HostAgentConfigRenderer.LOG_SOURCE). */
export const HOST_LOG_SOURCE_PATTERN = /^[a-z][a-z0-9_.-]{0,31}$/;
/** Sources the agent sets itself; a `--log` line may not take them. */
export const HOST_RESERVED_LOG_SOURCES: readonly string[] = [
  'java',
  'nginx',
  'nginx_error',
  'journald',
];
/** A journal unit (HostAgentConfigRenderer.JOURNALD_UNIT). */
export const HOST_JOURNALD_UNIT_PATTERN = /^[A-Za-z0-9_@:][A-Za-z0-9_.@:-]{0,127}$/;
/** An absolute log path or glob (HostAgentConfigRenderer.LOG_GLOB). */
const LOG_GLOB = /^\/[A-Za-z0-9._-]+\/[A-Za-z0-9._/*?[\]-]{1,240}$/;
/** Directories the agent never reads (HostAgentConfigRenderer.FORBIDDEN_LOG_DIRS). */
const FORBIDDEN_LOG_DIRS = [
  '/proc',
  '/sys',
  '/dev',
  '/run',
  '/etc/argos-host-agent',
  '/var/lib/argos-host-agent',
];

/**
 * Whether `path` is a log path or glob the server accepts: absolute, at most 255 characters,
 * letters, digits and `. _ - / * ? [ ]`, no `//`, no `..` part, not ending in `/`, outside the
 * agent's own and the kernel's directories. The server checks it again.
 */
export function isLogPath(path: string): boolean {
  if (path.length > 255 || !LOG_GLOB.test(path)) return false;
  if (path.includes('//') || path.endsWith('/') || path.split('/').includes('..')) return false;
  return !FORBIDDEN_LOG_DIRS.some((dir) => path === dir || path.startsWith(`${dir}/`));
}

/**
 * Whether a `--log` line `<glob>[=<source>]` is one the server accepts: a log path, and a source
 * name that is not one of the agent's own.
 */
export function isLogLine(line: string): boolean {
  const at = line.lastIndexOf('=');
  const path = at < 0 ? line : line.slice(0, at);
  const source = at < 0 ? null : line.slice(at + 1);
  if (!isLogPath(path)) return false;
  return (
    source === null ||
    (HOST_LOG_SOURCE_PATTERN.test(source) && !HOST_RESERVED_LOG_SOURCES.includes(source))
  );
}

/** The scheme of a local stub_status URL: the host agent reads the page over plain HTTP. */
const NGINX_SCHEME = 'http:';
/** What follows the scheme's `//` (HostAgentConfigRenderer.NGINX_URL). */
const NGINX_ADDRESS = /^(127\.0\.0\.1|localhost|\[::1\])(:\d{1,5})?(\/[A-Za-z0-9._~/-]*)?$/;

/**
 * Whether `value` is a local stub_status URL the server accepts (HostAgentConfigRenderer.nginxLabel):
 * http, a loopback host, an optional port and path. The server checks it again.
 */
export function isNginxStatusUrl(value: string): boolean {
  const separator = value.indexOf('//');
  return (
    separator === NGINX_SCHEME.length &&
    value.startsWith(NGINX_SCHEME) &&
    NGINX_ADDRESS.test(value.slice(separator + 2))
  );
}

/** The choices of the install form. */
export interface HostAgentConfigChoices {
  /** host:port of the collector; empty uses the server's public address. */
  readonly server: string;
  readonly env: string;
  readonly processes: readonly string[];
  readonly nginxStatusUrls: readonly string[];
  readonly caFile: string;
  readonly serverName: string;
  readonly ec2: boolean;
  readonly plaintext: boolean;
  /** `--log` lines `<glob>[=<source>]` (C-340). */
  readonly logs: readonly string[];
  readonly nginxAccessLogs: readonly string[];
  readonly nginxErrorLogs: readonly string[];
  /** Send the system journal; `journaldUnits` narrows it to some units (none: every unit). */
  readonly journald: boolean;
  readonly journaldUnits: readonly string[];
  /** The `--telemetry-port` field text; empty: the default 8888 (see `telemetryPortOf`). */
  readonly telemetryPort: string;
}

export const hostAgentKeys = {
  all: () => ['admin', 'host-agents'] as const,
  tokens: () => ['admin', 'host-agents', 'tokens'] as const,
  agents: () => ['admin', 'host-agents', 'agents'] as const,
  config: (choices: HostAgentConfigChoices) => ['admin', 'host-agents', 'config', choices] as const,
  remoteConfig: (choices: HostAgentRemoteChoices) =>
    ['admin', 'host-agents', 'config', 'remote', choices] as const,
};

function signalOf(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

export async function listHostTokens(signal?: AbortSignal): Promise<Enveloped<HostToken[]>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/host-agents/tokens', 'get'>>(
    api().client.GET('/api/v1/admin/host-agents/tokens', signalOf(signal)),
  );
}

/**
 * Issues a host token: the result carries the token once. `expiresInDays` null is the explicit
 * choice of no expiry (`no_expiry`); `teams` (team ids, at most 20) are given to every host the
 * token binds (C-341 (1)); `defaultProfileId` is the collection profile of its hosts without one
 * of their own (C-342 (3)).
 */
export async function issueHostToken(
  name: string,
  expiresInDays: number | null,
  teams: readonly string[] = [],
  defaultProfileId: string | null = null,
): Promise<IssuedHostToken> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/host-agents/tokens', 'post'>>(
    api().client.POST('/api/v1/admin/host-agents/tokens', {
      body: {
        name,
        ...(expiresInDays === null ? { no_expiry: true } : { expires_in_days: expiresInDays }),
        ...(teams.length === 0 ? {} : { teams: [...teams] }),
        // The collection profile of the token's hosts that have none of their own (C-342 (3));
        // none: the built-in Default.
        ...(defaultProfileId === null ? {} : { default_profile_id: defaultProfileId }),
      },
    }),
  );
  return result.data;
}

export async function revokeHostToken(tokenId: string): Promise<void> {
  await expectNoContent(
    api().client.DELETE('/api/v1/admin/host-agents/tokens/{tokenId}', {
      params: { path: { tokenId } },
    }),
  );
}

export async function listHostAgents(signal?: AbortSignal): Promise<Enveloped<HostAgent[]>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/host-agents', 'get'>>(
    api().client.GET('/api/v1/admin/host-agents', signalOf(signal)),
  );
}

/** Retires a host (its down alert ends) or makes it active again. */
export async function setHostAgentState(
  entityId: string,
  state: 'active' | 'retired',
): Promise<HostAgent> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/host-agents/{entityId}', 'put'>>(
    api().client.PUT('/api/v1/admin/host-agents/{entityId}', {
      params: { path: { entityId } },
      body: { state },
    }),
  );
  return result.data;
}

/**
 * Rebinds a host (C-339 (2)): `tokenId` null unbinds it, so the next report the server accepts
 * binds it to that report's token (a host moved to a new token after a rotation); a token id
 * binds it to that active token at once (its teams are added).
 */
export async function rebindHostAgent(
  entityId: string,
  tokenId: string | null,
): Promise<HostAgent> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/host-agents/{entityId}/rebind', 'post'>>(
    api().client.POST('/api/v1/admin/host-agents/{entityId}/rebind', {
      params: { path: { entityId } },
      body: tokenId === null ? {} : { token_id: tokenId },
    }),
  );
  return result.data;
}

/** The query of a configuration request (empty choices left out). */
export function hostAgentConfigQuery(choices: HostAgentConfigChoices): {
  server?: string;
  env?: string;
  process?: string[];
  nginx_status_url?: string[];
  ca_file?: string;
  server_name?: string;
  ec2?: boolean;
  plaintext?: boolean;
  log?: string[];
  nginx_access_log?: string[];
  nginx_error_log?: string[];
  journald?: boolean;
  journald_unit?: string[];
  telemetry_port?: number;
} {
  const query: ReturnType<typeof hostAgentConfigQuery> = {};
  const text = (value: string): string | null => (value.trim() === '' ? null : value.trim());
  const list = (values: readonly string[] | undefined): string[] =>
    (values ?? []).map((v) => v.trim()).filter((v) => v !== '');
  const server = text(choices.server);
  if (server !== null) query.server = server;
  const env = text(choices.env);
  if (env !== null) query.env = env;
  const processes = choices.processes.map((p) => p.trim()).filter((p) => p !== '');
  if (processes.length > 0) query.process = processes;
  const nginx = choices.nginxStatusUrls.map((u) => u.trim()).filter((u) => u !== '');
  if (nginx.length > 0) query.nginx_status_url = nginx;
  if (!choices.plaintext) {
    const caFile = text(choices.caFile);
    if (caFile !== null) query.ca_file = caFile;
    const serverName = text(choices.serverName);
    if (serverName !== null) query.server_name = serverName;
  }
  if (choices.ec2) query.ec2 = true;
  if (choices.plaintext) query.plaintext = true;
  const logs = list(choices.logs);
  if (logs.length > 0) query.log = logs;
  const access = list(choices.nginxAccessLogs);
  if (access.length > 0) query.nginx_access_log = access;
  const errors = list(choices.nginxErrorLogs);
  if (errors.length > 0) query.nginx_error_log = errors;
  if (choices.journald) {
    query.journald = true;
    const units = list(choices.journaldUnits);
    if (units.length > 0) query.journald_unit = units;
  }
  const telemetry = telemetryPortOf(choices.telemetryPort);
  if (telemetry !== null && !Number.isNaN(telemetry)) query.telemetry_port = telemetry;
  return query;
}

export async function getHostAgentConfig(
  choices: HostAgentConfigChoices,
  signal?: AbortSignal,
): Promise<HostAgentConfig> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/host-agents/config', 'get'>>(
    api().client.GET('/api/v1/admin/host-agents/config', {
      params: { query: hostAgentConfigQuery(choices) },
      ...signalOf(signal),
    }),
  );
  return result.data;
}

// ---------------------------------------------------------------------------------------------
// Remote settings installation (ADR-0011 C-342 (5), C-345 (1))
// ---------------------------------------------------------------------------------------------

/** The features `install.sh --deny-remote` keeps away from remote settings. */
export const HOST_DENY_FEATURES = [
  'logs',
  'journald',
  'process',
  'http_check',
  'custom_metrics',
] as const;
export type HostDenyFeature = (typeof HOST_DENY_FEATURES)[number];

/** Most values of one policy flag (`--allow-log-root`, `--allow-log-pattern`). */
export const HOST_POLICY_VALUES_MAX = 20;

/** `--api-url`: http(s)://host[:port][/path] (HostAgentsController.API_URL). */
const API_URL_PATTERN =
  /^https?:\/\/(\[[0-9A-Fa-f:.]{2,45}\]|[A-Za-z0-9.-]{1,253})(:[0-9]{1,5})?(\/[A-Za-z0-9._~/-]*)?$/;
/** `--allow-log-root`: an absolute directory (HostAgentsController.LOG_ROOT). */
const LOG_ROOT_PATTERN = /^\/[A-Za-z0-9._/-]{1,200}$/;
/** `--allow-log-pattern`: a file name pattern (HostAgentsController.LOG_PATTERN). */
const LOG_PATTERN_PATTERN = /^[\]A-Za-z0-9._*?[-]{1,64}$/;
/** Paths no host reads, whatever its policy says (HostLogPolicy.DENIED_PREFIXES). */
const DENIED_LOG_PREFIXES = [
  '/etc/shadow',
  '/etc/gshadow',
  '/proc/',
  '/sys/',
  '/dev/',
  '/run/',
  '/root/',
  '/etc/argos-host-agent/',
  '/var/lib/argos-host-agent/',
  '/opt/argos-host-agent/',
  '/var/log/btmp',
  '/var/log/wtmp',
  '/var/log/lastlog',
  '/var/log/faillog',
];

/** Whether `url` is an `--api-url` the server accepts (http only with `plaintext`). */
export function isApiUrl(url: string, plaintext: boolean): boolean {
  return API_URL_PATTERN.test(url) && (plaintext || url.startsWith('https:'));
}

/** Whether `dir` is an `--allow-log-root` the server accepts. */
export function isLogRoot(dir: string): boolean {
  // A file under the directory must be readable at all (HostLogPolicy.denied(dir + "/x.log")).
  const probe = `${dir}/x.log`;
  return (
    LOG_ROOT_PATTERN.test(dir) &&
    dir !== '/' &&
    !dir.includes('//') &&
    !dir.includes('/../') &&
    !dir.endsWith('/..') &&
    !dir.endsWith('/.') &&
    !dir.endsWith('/') &&
    dir !== '/root' &&
    !probe.includes('/.ssh/') &&
    !DENIED_LOG_PREFIXES.some((prefix) => probe.startsWith(prefix))
  );
}

/** Whether `pattern` is an `--allow-log-pattern` the server accepts (not wildcards only). */
export function isLogPattern(pattern: string): boolean {
  return LOG_PATTERN_PATTERN.test(pattern) && pattern.replace(/[*?[\]]/g, '') !== '';
}

/** The `--telemetry-port` rule of install.sh: 1024 to 65535, not the OTLP ports. */
export function isTelemetryPort(port: number): boolean {
  return Number.isInteger(port) && port >= 1024 && port <= 65535 && port !== 4317 && port !== 4318;
}

/**
 * The `--telemetry-port` of a field: null when empty (the default 8888), NaN when not a port.
 * The configuration endpoint takes it as `telemetry_port` in both modes: the command it returns
 * carries `--telemetry-port` (unless 8888) and the configuration uses the port.
 */
export function telemetryPortOf(text: string): number | null {
  const value = text.trim();
  if (value === '') return null;
  if (!/^[0-9]{1,5}$/.test(value)) return Number.NaN;
  const port = Number(value);
  return isTelemetryPort(port) ? port : Number.NaN;
}

/** The choices of a remote settings installation: only installation options and the policy. */
export interface HostAgentRemoteChoices {
  readonly server: string;
  readonly caFile: string;
  readonly serverName: string;
  readonly plaintext: boolean;
  readonly ec2: boolean;
  /** The Argos address users open, reachable from the host (`--api-url`). */
  readonly apiUrl: string;
  /** The profile whose configuration is shown; null: the built-in Default. */
  readonly profileId: string | null;
  readonly allowLogRoots: readonly string[];
  readonly allowLogPatterns: readonly string[];
  readonly deny: readonly HostDenyFeature[];
  /** The `--telemetry-port` field text; empty: the default 8888 (see `telemetryPortOf`). */
  readonly telemetryPort: string;
}

/** The query of a remote settings configuration request (empty choices left out). */
export function hostAgentRemoteQuery(choices: HostAgentRemoteChoices): {
  server?: string;
  ca_file?: string;
  server_name?: string;
  ec2?: boolean;
  plaintext?: boolean;
  api_url: string;
  allow_log_root?: string[];
  allow_log_pattern?: string[];
  deny_remote?: string[];
  profile_id?: string;
  telemetry_port?: number;
} {
  const text = (value: string): string | null => (value.trim() === '' ? null : value.trim());
  const list = (values: readonly string[]): string[] =>
    values.map((v) => v.trim()).filter((v) => v !== '');
  const query: ReturnType<typeof hostAgentRemoteQuery> = { api_url: choices.apiUrl.trim() };
  const server = text(choices.server);
  if (server !== null) query.server = server;
  if (!choices.plaintext) {
    const caFile = text(choices.caFile);
    if (caFile !== null) query.ca_file = caFile;
    const serverName = text(choices.serverName);
    if (serverName !== null) query.server_name = serverName;
  }
  if (choices.ec2) query.ec2 = true;
  if (choices.plaintext) query.plaintext = true;
  const roots = list(choices.allowLogRoots);
  if (roots.length > 0) query.allow_log_root = roots;
  const patterns = list(choices.allowLogPatterns);
  if (patterns.length > 0) query.allow_log_pattern = patterns;
  if (choices.deny.length > 0) query.deny_remote = [...choices.deny];
  if (choices.profileId !== null) query.profile_id = choices.profileId;
  const telemetry = telemetryPortOf(choices.telemetryPort);
  if (telemetry !== null && !Number.isNaN(telemetry)) query.telemetry_port = telemetry;
  return query;
}

export async function getHostAgentRemoteConfig(
  choices: HostAgentRemoteChoices,
  signal?: AbortSignal,
): Promise<HostAgentConfig> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/host-agents/config', 'get'>>(
    api().client.GET('/api/v1/admin/host-agents/config', {
      params: { query: hostAgentRemoteQuery(choices) },
      ...signalOf(signal),
    }),
  );
  return result.data;
}

export function useHostTokens(enabled = true): UseQueryResult<Enveloped<HostToken[]>> {
  return useQuery({
    queryKey: hostAgentKeys.tokens(),
    queryFn: ({ signal }) => listHostTokens(signal),
    enabled,
  });
}

/**
 * The hosts reporting through a host agent, asked again every `refetchMs` (30 s; the "Add hosts"
 * view asks every few seconds while it waits for new hosts).
 */
export function useHostAgents(
  enabled = true,
  refetchMs = 30_000,
): UseQueryResult<Enveloped<HostAgent[]>> {
  return useQuery({
    queryKey: hostAgentKeys.agents(),
    queryFn: ({ signal }) => listHostAgents(signal),
    enabled,
    refetchInterval: refetchMs,
    refetchIntervalInBackground: false,
  });
}

export function useHostAgentConfig(
  choices: HostAgentConfigChoices,
  enabled = true,
): UseQueryResult<HostAgentConfig> {
  return useQuery({
    queryKey: hostAgentKeys.config(choices),
    queryFn: ({ signal }) => getHostAgentConfig(choices, signal),
    enabled,
    retry: false,
  });
}

export function useHostAgentRemoteConfig(
  choices: HostAgentRemoteChoices,
  enabled = true,
): UseQueryResult<HostAgentConfig> {
  return useQuery({
    queryKey: hostAgentKeys.remoteConfig(choices),
    queryFn: ({ signal }) => getHostAgentRemoteConfig(choices, signal),
    enabled,
    retry: false,
  });
}
