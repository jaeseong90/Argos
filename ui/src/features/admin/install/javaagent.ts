// SPDX-License-Identifier: Apache-2.0
//
// Agent install snippets (docs/install/agent.md, docs/agent-config.md, 05 §2.11-7, docs/15 §9.10
// "설치 안내", §9.11). The main path (ADR-0010 C-273): download the agent from this server
// (`wget <server>/downloads/argos-agent.tar.gz`), run its `install.sh` as root with the application,
// environment, application user and the collector address, and add the one `-javaagent` option
// that reads argos-agent.yml; upgrades run the same commands again. The manual path (other
// systems, container images): the -javaagent JVM options, the argos-agent.yml and the `--check`
// command. Shared by the setup wizard's first application step (features/auth/SetupFirstApp.tsx),
// the install guide drawer of the application list and the "new token" dialog (WO-39). Pure
// functions: no token value ever enters them; install.sh asks for the token (hidden input) and the
// manual path names a token file (`server.token-file`) the operator fills.

/** Where the guide puts the token file, the agent jar and its configuration (docs/install). */
export const TOKEN_FILE = '/opt/argos-agent/token';
export const AGENT_JAR = '/opt/argos-agent/argos-agent.jar';
export const AGENT_CONFIG = '/opt/argos-agent/argos-agent.yml';
export const COLLECTOR_PORT = 9100;
/** The agent tarball the server serves without login (C-273 (1)). */
export const AGENT_TARBALL = 'argos-agent.tar.gz';
export const DOWNLOAD_PATH = `/downloads/${AGENT_TARBALL}`;
/** The install script inside the tarball, run from the directory it was unpacked in. */
export const INSTALL_SCRIPT = './argos-agent/install.sh';
/** Placeholder of the operating system account that runs the application (`--user`). */
export const APP_USER_PLACEHOLDER = '<app-user>';

/** A JVM option value: plain when it needs no quoting, else in double quotes. */
function optionValue(value: string): string {
  return /^[A-Za-z0-9._-]+$/.test(value) ? value : `"${value.replace(/(["\\$`])/g, '\\$1')}"`;
}

/** A YAML scalar: plain when it is safe as is, else double-quoted with escapes (agent subset). */
export function yamlScalar(value: string): string {
  if (
    /^[A-Za-z0-9][A-Za-z0-9._/:-]*$/.test(value) &&
    !value.endsWith(':') &&
    !/^(true|false|null|~|yes|no)$/i.test(value)
  ) {
    return value;
  }
  const escaped = value.replace(/\\/g, '\\\\').replace(/"/g, '\\"');
  return `"${escaped}"`;
}

/** The collector host as this browser reached the server (IPv6 literals in brackets). */
export function collectorHost(): string {
  const host = typeof window === 'undefined' ? '' : window.location.hostname;
  if (host === '') {
    return '<argos-host>';
  }
  return host.includes(':') && !host.startsWith('[') ? `[${host}]` : host;
}

/**
 * The address this browser reached the Argos server on (scheme, host and port): the server's
 * public URL as the users know it. The UI has no other source for it (no API carries the public
 * URL); behind the HTTPS proxy it is the proxy's address, which also serves /downloads.
 */
export function serverOrigin(): string {
  const origin = typeof window === 'undefined' ? '' : window.location.origin;
  // No absolute URL literal in the bundle (scripts/check-no-external.mjs): a placeholder instead.
  return origin === '' || origin === 'null' ? '<argos-url>' : origin;
}

/** The download address of the agent tarball on this server. */
export function downloadUrl(origin: string = serverOrigin()): string {
  return `${origin.replace(/\/+$/, '')}${DOWNLOAD_PATH}`;
}

/** A shell word: plain when it needs no quoting, else in single quotes. */
export function shellWord(value: string): string {
  return /^[A-Za-z0-9._:@/=+-]+$/.test(value) ? value : `'${value.replace(/'/g, "'\\''")}'`;
}

/**
 * The collector address the agents use: the server setting argos.collector.public-address when
 * known (ADR-0010 C-231 (9): a reverse proxy or NAT in front of the server), else the host this
 * browser reached the server on with port 9100.
 */
export function collectorAddress(
  host: string = collectorHost(),
  publicAddress: string | null = null,
): string {
  return publicAddress !== null && publicAddress.trim() !== ''
    ? publicAddress.trim()
    : `${host}:${String(COLLECTOR_PORT)}`;
}

/** The JVM options of the agent for this application (docs/agent-config.md, system properties). */
export function javaagentOptions(
  name: string,
  env: string,
  host = collectorHost(),
  publicAddress: string | null = null,
): string {
  return [
    `-javaagent:${AGENT_JAR}`,
    `-Dargos.server.address=${collectorAddress(host, publicAddress)}`,
    `-Dargos.server.token-file=${TOKEN_FILE}`,
    `-Dargos.app.name=${optionValue(name)}`,
    `-Dargos.app.env=${optionValue(env)}`,
  ].join('\n');
}

/** The single -javaagent option that reads everything else from argos-agent.yml. */
export function javaagentLine(): string {
  return `-javaagent:${AGENT_JAR}=config=${AGENT_CONFIG}`;
}

/**
 * argos-agent.yml for the application (docs/agent-config.md "The YAML file"): collector address,
 * token file (never the token itself) and the application name and environment.
 */
export function agentYaml(
  name: string,
  env: string,
  host = collectorHost(),
  publicAddress: string | null = null,
): string {
  return [
    'server:',
    `  address: ${yamlScalar(collectorAddress(host, publicAddress))}`,
    `  token-file: ${TOKEN_FILE}`,
    'app:',
    `  name: ${yamlScalar(name)}`,
    `  env: ${yamlScalar(env)}`,
  ].join('\n');
}

/** The pre-flight check of the agent (docs/10 §13.3, F-A27; the command itself is WO-19). */
export function checkCommand(): string {
  return `java -jar ${AGENT_JAR} --check --config ${AGENT_CONFIG}`;
}

/** A SHA-256 the server published (64 lower-case hex digits), or null for anything else. */
function sha256Value(value: string | null | undefined): string | null {
  return typeof value === 'string' && /^[0-9a-f]{64}$/.test(value) ? value : null;
}

/** Whether this page was opened over plain HTTP (ADR-0011 C-339 (7): download over HTTPS only). */
export function plainHttp(origin: string = serverOrigin()): boolean {
  return origin.startsWith('http:');
}

/**
 * Download, check and unpack the agent on the application host (docs/install/agent.md section 2).
 * With the tarball's SHA-256 the server published (`GET /about` `agent_download`, ADR-0011 C-339
 * (7)) a `sha256sum -c` line stops before unpacking a file that differs.
 */
export function downloadCommands(
  origin: string = serverOrigin(),
  tarballSha256: string | null = null,
): string {
  const sha = sha256Value(tarballSha256);
  return [
    `wget ${downloadUrl(origin)}`,
    ...(sha === null ? [] : [`echo '${sha}  ${AGENT_TARBALL}' | sha256sum -c -`]),
    `tar xzf ${AGENT_TARBALL}`,
  ].join('\n');
}

/**
 * The install command for the application (docs/install/agent.md section 3): application,
 * environment, the account that runs it (a placeholder to replace) and the collector address. The
 * script asks for the token; it never takes it as an argument.
 */
export function installCommand(
  name: string,
  env: string,
  host = collectorHost(),
  publicAddress: string | null = null,
  jarSha256: string | null = null,
): string {
  const sha = sha256Value(jarSha256);
  return [
    `sudo ${INSTALL_SCRIPT}`,
    `--app ${shellWord(name)}`,
    `--env ${shellWord(env)}`,
    `--user ${APP_USER_PLACEHOLDER}`,
    `--server ${shellWord(collectorAddress(host, publicAddress))}`,
    ...(sha === null ? [] : [`--jar-sha256 ${sha}`]),
  ].join(' ');
}

/**
 * Upgrade on an application host after the server was upgraded (docs/install/agent.md section 5):
 * the same download, then the script without options (it keeps argos-agent.yml and the token).
 */
export function upgradeCommands(
  origin: string = serverOrigin(),
  checksums: { readonly tarball: string | null; readonly jar: string | null } | null = null,
): string {
  const jar = sha256Value(checksums?.jar);
  return [
    downloadCommands(origin, checksums?.tarball ?? null),
    jar === null ? `sudo ${INSTALL_SCRIPT}` : `sudo ${INSTALL_SCRIPT} --jar-sha256 ${jar}`,
  ].join('\n');
}

/** Versions installed and in use, and the way back (docs/install/agent.md section 5). */
export function statusCommands(): string {
  return [`sudo ${INSTALL_SCRIPT} --status`, `sudo ${INSTALL_SCRIPT} --rollback`].join('\n');
}
