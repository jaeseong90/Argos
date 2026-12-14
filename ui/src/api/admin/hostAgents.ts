// SPDX-License-Identifier: Apache-2.0
//
// Server calls of Administration > Integrations > Host agents (docs/27 §3.3, §4, ADR-0011 C-336):
// the host tokens (list, issue, revoke), the hosts that reported through a host agent (retire,
// make active again) and the agent configuration with its install.sh command line for the choices
// of the install form. Generated types only (03 §3.3).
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

/** Days a new token may live (empty: no expiry). */
export const HOST_TOKEN_DAYS_MAX = 3650;
/**
 * Most watched processes and nginx status pages of one install (HostAgentConfigRenderer
 * MAX_PROCESSES, HostAgentTracker.MAX_NGINX).
 */
export const HOST_PROCESSES_MAX = 50;
export const HOST_NGINX_MAX = 8;
/** `name` or `name=regex` (HostAgentConfigRenderer.process). */
export const HOST_PROCESS_NAME_PATTERN = /^[A-Za-z0-9._-]{1,64}(=.{1,256})?$/;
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
}

export const hostAgentKeys = {
  all: () => ['admin', 'host-agents'] as const,
  tokens: () => ['admin', 'host-agents', 'tokens'] as const,
  agents: () => ['admin', 'host-agents', 'agents'] as const,
  config: (choices: HostAgentConfigChoices) => ['admin', 'host-agents', 'config', choices] as const,
};

function signalOf(signal: AbortSignal | undefined): { signal?: AbortSignal } {
  return signal === undefined ? {} : { signal };
}

export async function listHostTokens(signal?: AbortSignal): Promise<Enveloped<HostToken[]>> {
  return unwrap<EnvelopeOf<'/api/v1/admin/host-agents/tokens', 'get'>>(
    api().client.GET('/api/v1/admin/host-agents/tokens', signalOf(signal)),
  );
}

/** Issues a host token: the result carries the token once. */
export async function issueHostToken(
  name: string,
  expiresInDays: number | null,
): Promise<IssuedHostToken> {
  const result = await unwrap<EnvelopeOf<'/api/v1/admin/host-agents/tokens', 'post'>>(
    api().client.POST('/api/v1/admin/host-agents/tokens', {
      body: expiresInDays === null ? { name } : { name, expires_in_days: expiresInDays },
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
} {
  const query: ReturnType<typeof hostAgentConfigQuery> = {};
  const text = (value: string): string | null => (value.trim() === '' ? null : value.trim());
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

export function useHostTokens(enabled = true): UseQueryResult<Enveloped<HostToken[]>> {
  return useQuery({
    queryKey: hostAgentKeys.tokens(),
    queryFn: ({ signal }) => listHostTokens(signal),
    enabled,
  });
}

export function useHostAgents(enabled = true): UseQueryResult<Enveloped<HostAgent[]>> {
  return useQuery({
    queryKey: hostAgentKeys.agents(),
    queryFn: ({ signal }) => listHostAgents(signal),
    enabled,
    refetchInterval: 30_000,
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
