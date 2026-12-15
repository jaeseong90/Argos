// SPDX-License-Identifier: Apache-2.0
//
// The E2E stack (docs/18 §13, WO-30): PostgreSQL, ClickHouse and the Argos server built from this
// tree, each a Docker container labelled io.argos.e2e=<run id> with the name prefix argos-e2e-, on a
// network of their own, published on 127.0.0.1 only (random ports; never 8080 or 9100 of the host).
//
// - PostgreSQL: deploy/postgres/image.properties, bootstrap superuser `postgres`, then
//   deploy/postgres/roles.sql run with psql as the installer does (passwords as psql variables, given
//   on stdin so that they appear on no command line).
// - ClickHouse: deploy/clickhouse/image.properties with config.d/argos.xml and users.d/argos.xml
//   mounted read-only, the account passwords as the SHA-256 from_env variables of users.d (an env
//   file, like Compose's secrets/clickhouse.env), the RAM variables of a 1.5 GiB container
//   (test/storage/clickhouse-support MemoryBudget proportions).
// - Server: server/build/libs/argos-server-<version>.jar (with ui/dist under static/) on the Jib base
//   JRE (ServerImage.BASE_IMAGE) as uid 10001, configured through the documented short names and
//   *_FILE secrets (17 §3.8, ADR-0010 C-96) and canonical keys: unattended administrator
//   (ARGOS_ADMIN_USERNAME, ARGOS_ADMIN_PASSWORD_FILE, ARGOS_IP_MODE=masked; WO-24), the public URL =
//   the URL the browser uses (http://127.0.0.1:<port>; Chromium treats it as a secure context, so the
//   Secure session cookies work and cookie.secure stays true), plaintext gRPC only through the
//   collector's test settings (tls.enabled=false + allow-plaintext, as WO-21's tests do), the
//   management port published on 127.0.0.1 for readiness and the CSP violation counter.
// Readiness = /actuator/health/readiness UP (its group includes the migrations, the database pool,
// ClickHouse and the ingest dispatcher).
// Alert channels (WO-38, test stack only): the server may deliver to the fake receivers of
// e2e/fixtures/fakeReceivers.ts and nowhere else: plain http allowed, webhook destinations limited
// to 127.0.0.1/32 (the e2e:docker Playwright container shares the server's network namespace) and
// the Docker host gateway address (the host's receivers, through the alias argos-e2e-receivers that
// --add-host <alias>:host-gateway puts in the container's /etc/hosts; a short probe container
// resolves it before the server starts), and SMTP to that alias on a port chosen here (STARTTLS
// optional with insecure, the receiver offers none). The settings go to receivers.json of the run.
// Memory limits: ClickHouse 1.5 GiB + PostgreSQL 0.5 GiB + server 1.25 GiB + the seeded targets
// (the PostgreSQL target of database monitoring 192 MiB, three snmpsim devices 80 MiB each and the
// short-lived trap sender 32 MiB, e2e/stack/seed/) = 3.71 GiB, plus the Linux Playwright container
// of e2e:docker (PLAYWRIGHT_MEMORY_BYTES, 1.25 GiB) = 4.96 GiB per run at most (STACK_MEMORY_BYTES,
// at most 5 GiB, stack.test.ts).
import { copyFileSync, existsSync, mkdirSync, rmSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

import {
  RECEIVER_HOST_ALIAS,
  RECEIVERS_FILE,
  writeReceiverConfig,
  type ReceiverStackConfig,
} from '../fixtures/fakeReceivers.ts';

import {
  containerLogs,
  docker,
  NAME_PREFIX,
  publishedPort,
  removeRun,
  run,
  STACK_LABEL,
} from './docker.ts';
import { stackImages } from './images.ts';
import { snapshotJars, stackJars, type StackJars } from './jars.ts';
import {
  cspControlFile,
  jarsDir,
  logsDir,
  MANIFEST_FILE,
  REPO_ROOT,
  runDir,
  secretsDir,
} from './paths.ts';
import {
  DETACHED_OWNER,
  processAlive,
  readRunState,
  removeRunState,
  writeRunState,
  type RunState,
} from './runState.ts';
import {
  createStackSecrets,
  loadStackSecrets,
  optionalSecrets,
  SECRET_FILES,
  SETUP_TOKEN_FILE,
  secretValues,
  sha256Hex,
  type StackSecrets,
} from './secrets.ts';
import { DBM_TARGET_MEMORY_BYTES } from './seed/dbmTarget.ts';
import { DEVICES, SNMPSIM_MEMORY_BYTES, TRAPPER_MEMORY_BYTES } from './seed/ndmDevices.ts';
import { SESSION_FILE } from './session.ts';
import { FatalWait, freePorts, httpGet, waitFor } from './wait.ts';

const GIB = 1024 * 1024 * 1024;
/** 1.5 GiB since the seeded targets (C-306, C-307) joined the 5 GiB of a run (was 2 GiB). */
export const CLICKHOUSE_MEMORY_BYTES = 1.5 * GIB;
export const POSTGRES_MEMORY_BYTES = 0.5 * GIB;
/** The server runs with -Xmx768m; heap plus metaspace, code cache and threads stay below this. */
export const SERVER_MEMORY_BYTES = 1.25 * GIB;
/** The Linux Playwright container of e2e:docker (Chromium with one page, Node.js). */
export const PLAYWRIGHT_MEMORY_BYTES = 1.25 * GIB;

/**
 * The memory limits of everything one run starts: the stack, the seeded targets and the Playwright
 * container of e2e:docker (docs/18 §13: at most 5 GiB).
 */
export const STACK_MEMORY_BYTES =
  CLICKHOUSE_MEMORY_BYTES +
  POSTGRES_MEMORY_BYTES +
  SERVER_MEMORY_BYTES +
  DBM_TARGET_MEMORY_BYTES +
  DEVICES.length * SNMPSIM_MEMORY_BYTES +
  TRAPPER_MEMORY_BYTES +
  PLAYWRIGHT_MEMORY_BYTES;

/** The unattended administrator (17 §6.4 default name). */
export const ADMIN_USERNAME = 'admin';

/** Mount point of the per-run secrets directory in the PostgreSQL and server containers. */
const SECRETS_MOUNT = '/run/argos-secrets';

/**
 * The login rate limit of the E2E server (argos.ratelimit.login-per-ip-per-minute, default 20): the
 * suite logs in once per test (fresh sessions keep tests independent, and refresh-token rotation
 * makes shared sessions unsafe), all from one address. The limit itself is tested by WO-24's
 * securityTest, not here.
 */
export const E2E_LOGIN_RATE_PER_MINUTE = 600;

export interface StartedStack {
  readonly state: RunState;
  readonly secrets: StackSecrets;
  readonly jars: StackJars;
}

export type Log = (line: string) => void;

/** Names of the objects of a run. */
export function stackNames(runId: string): {
  network: string;
  postgres: string;
  clickhouse: string;
  server: string;
} {
  return {
    network: `${NAME_PREFIX}${runId}`,
    postgres: `${NAME_PREFIX}${runId}-pg`,
    clickhouse: `${NAME_PREFIX}${runId}-ch`,
    server: `${NAME_PREFIX}${runId}-server`,
  };
}

/** The RAM substitution variables of deploy/clickhouse for a container limit (MemoryBudget). */
export function clickHouseMemoryEnv(limitBytes: number): Record<string, string> {
  const server = Math.floor(limitBytes / 10) * 9;
  return {
    ARGOS_CH_MAX_SERVER_MEMORY_USAGE: String(server),
    ARGOS_CH_READER_MAX_MEMORY_USAGE: String(Math.floor(server / 5) * 2),
    ARGOS_CH_WRITER_MAX_MEMORY_USAGE: String(Math.floor(server / 15) * 4),
  };
}

/** The psql script (stdin) that runs roles.sql with the passwords as psql variables. */
export function rolesScript(secrets: StackSecrets): string {
  const set = (name: string, value: string): string => {
    if (!/^[A-Za-z0-9_-]+$/.test(value)) {
      throw new Error(`${name}: generated password has unexpected characters`);
    }
    return `\\set ${name} '${value}'\n`;
  };
  return (
    set('owner_password', secrets.pgOwner) +
    set('app_password', secrets.pgApp) +
    set('audit_password', secrets.pgAudit) +
    set('backup_password', secrets.pgBackup) +
    '\\set owner_role argos\n' +
    '\\i /argos-deploy/roles.sql\n'
  );
}

/**
 * Which stack a run starts: `seeded` (the unattended administrator, users and seed data of the
 * stack project) or `fresh` (WO-46, ADR-0010 C-192 (1): a new installation for the setup wizard of
 * the fresh-install project: no administrator, so the server writes a setup token to
 * /data/setup-token and the wizard asks for it; no IP mode either, the wizard step chooses it).
 */
export type StackVariant = 'seeded' | 'fresh';

/** Environment of the server container (documented short names and *_FILE secrets). */
export function serverEnvironment(
  runId: string,
  port: number,
  masterKey?: string,
  variant: StackVariant = 'seeded',
): Record<string, string> {
  const names = stackNames(runId);
  const secret = (key: keyof StackSecrets): string => `${SECRETS_MOUNT}/${SECRET_FILES[key]}`;
  return {
    HOME: '/data',
    LOGGING_FILE_PATH: '/logs/server',
    SERVER_PORT: String(port),
    // The management port listens on every interface of the container so that Docker can publish
    // it, on the host's 127.0.0.1 only (02 C-7 keeps it off the public interface).
    MANAGEMENT_SERVER_ADDRESS: '0.0.0.0',
    ARGOS_LOG_LEVEL: 'INFO',
    ARGOS_PG_URL: `jdbc:postgresql://${names.postgres}:5432/argos`,
    ARGOS_PG_PASSWORD_FILE: secret('pgApp'),
    ARGOS_PG_OWNER_PASSWORD_FILE: secret('pgOwner'),
    ARGOS_CH_URL: `http://${names.clickhouse}:8123`,
    ARGOS_CH_WRITER_PASSWORD_FILE: secret('chWriter'),
    ARGOS_CH_READER_PASSWORD_FILE: secret('chReader'),
    ARGOS_CH_MIGRATOR_PASSWORD_FILE: secret('chMigrator'),
    // A fresh installation has no unattended administrator (and no IP mode: SEC-31 makes the
    // wizard's step choose it), so the server issues a setup token instead (16 §7.8).
    ...(variant === 'fresh'
      ? {}
      : {
          ARGOS_ADMIN_USERNAME: ADMIN_USERNAME,
          ARGOS_ADMIN_PASSWORD_FILE: secret('adminInitial'),
          ARGOS_IP_MODE: 'masked',
        }),
    ARGOS_JWT_KEY_FILE: '/data/jwt.key',
    ARGOS_WAL_DIR: '/data/wal',
    // The master key of the alert channel secrets (WO-38: channels can be created and test-sent).
    // In the env file (secrets directory, deleted at teardown) rather than a key file: the server
    // ignores a key file that others can read, which a Windows bind mount always shows.
    ...(masterKey === undefined ? {} : { ARGOS_MASTER_KEY: masterKey }),
  };
}

/** Sender address of the test stack's alert mails (argos.alert.smtp.from). */
export const E2E_SMTP_FROM = 'argos-e2e@example.test';

/** The single-address range of an IP literal (IPv4 /32, IPv6 /128), or null for anything else. */
export function hostCidr(address: string): string | null {
  if (/^\d{1,3}(\.\d{1,3}){3}$/.test(address)) {
    return address.split('.').every((part) => Number(part) <= 255) ? `${address}/32` : null;
  }
  if (/^[0-9a-fA-F:.]+$/.test(address) && address.includes(':')) {
    return `${address.toLowerCase()}/128`;
  }
  return null;
}

/** The receiver settings of a run: allowed webhook ranges and the SMTP port (file comment). */
export function receiverConfig(
  gatewayAddress: string | readonly string[] | null,
  smtpPort: number,
): ReceiverStackConfig {
  const given =
    gatewayAddress === null
      ? []
      : typeof gatewayAddress === 'string'
        ? [gatewayAddress]
        : gatewayAddress;
  const valid = given.filter((address) => hostCidr(address) !== null);
  const cidrs = [...new Set(valid.map((address) => hostCidr(address) ?? ''))];
  return {
    host_alias: RECEIVER_HOST_ALIAS,
    gateway_address: valid[0] ?? null,
    allow_cidrs: ['127.0.0.1/32', ...cidrs],
    smtp_port: smtpPort,
    smtp_from: E2E_SMTP_FROM,
  };
}

/** Server arguments of the alert channel settings (test stack only, file comment). */
export function receiverArguments(config: ReceiverStackConfig): string[] {
  return [
    '--argos.alert.webhook.allow-http=true',
    `--argos.alert.webhook.allow-cidrs=${config.allow_cidrs.join(',')}`,
    `--argos.alert.smtp.host=${config.host_alias}`,
    `--argos.alert.smtp.port=${String(config.smtp_port)}`,
    '--argos.alert.smtp.starttls=optional',
    '--argos.alert.smtp.insecure=true',
    `--argos.alert.smtp.from=${config.smtp_from}`,
  ];
}

/**
 * The addresses `host-gateway` stands for in a container of this Docker (Docker Desktop: addresses
 * that forward to the host's loopback), from a short probe container of the server's JRE image on
 * the server's network. Docker Desktop writes an IPv4 and an IPv6 line for the alias into
 * /etc/hosts and the server's destination check (16 §8.1) resolves and checks every address of the
 * name, so every address of the alias in the probe's /etc/hosts is returned and allowed (getent
 * shows only one of them). Empty when the probe fails (the webhook deliveries are then skipped,
 * fakeReceivers.ts).
 */
export async function resolveHostGateway(
  runId: string,
  image: string,
  network: string,
  log: Log,
): Promise<string[]> {
  const result = await run(
    'docker',
    [
      'run',
      '--rm',
      '--name',
      `${NAME_PREFIX}${runId}-gateway-probe`,
      ...labelArgs(runId),
      '--network',
      network,
      '--add-host',
      `${RECEIVER_HOST_ALIAS}:host-gateway`,
      '--entrypoint',
      'cat',
      image,
      '/etc/hosts',
    ],
    { allowFailure: true, timeoutMs: 60_000 },
  );
  const addresses = result.code === 0 ? gatewayAddresses(result.stdout, RECEIVER_HOST_ALIAS) : [];
  if (addresses.length === 0) {
    log(
      `WARNING the Docker host gateway did not resolve (${String(result.code)}): webhook test sends to the host receivers will be skipped`,
    );
    return [];
  }
  log(
    `Docker host gateway ${RECEIVER_HOST_ALIAS} = ${addresses.join(', ')} (fake alert receivers)`,
  );
  return addresses;
}

/** The distinct IP addresses of `alias` in an /etc/hosts text, in order (comments ignored). */
export function gatewayAddresses(hosts: string, alias: string): string[] {
  const out: string[] = [];
  for (const line of hosts.split(/\r?\n/)) {
    const [address, ...names] = (line.split('#')[0] ?? '').trim().split(/\s+/);
    if (
      address !== undefined &&
      names.includes(alias) &&
      hostCidr(address) !== null &&
      !out.includes(address)
    ) {
      out.push(address);
    }
  }
  return out;
}

/** Command line of the server process (canonical keys that have no short name). */
export function serverArguments(
  publicUrl: string,
  receivers: ReceiverStackConfig | null = null,
): string[] {
  return [
    'java',
    '-Xmx768m',
    '-XX:+ExitOnOutOfMemoryError',
    '-Djava.io.tmpdir=/data',
    '-jar',
    '/opt/argos/argos-server.jar',
    `--argos.web.public-url=${publicUrl}`,
    '--argos.auth.setup-token-file=/data/setup-token',
    '--argos.collector.tls.enabled=false',
    '--argos.collector.allow-plaintext=true',
    `--argos.metrics.token-file=${SECRETS_MOUNT}/${SECRET_FILES.metricsToken}`,
    '--argos.metrics.allow-cidrs=0.0.0.0/0,::/0',
    `--argos.ratelimit.login-per-ip-per-minute=${String(E2E_LOGIN_RATE_PER_MINUTE)}`,
    // No AWS call leaves the stack (ADR-0011 C-333): the AWS account tests of infra.spec.ts reach a
    // closed port of the server's own loopback instead of the regional endpoints (development
    // builds only; a release build ignores argos.testing.*).
    '--argos.testing.aws-endpoint=http://127.0.0.1:9',
    // ADR-0011 C-320: the server defaults (5 s heartbeat, STALE 12 s and DOWN 20 s after the last
    // heartbeat) are short enough for the collection outage seed (seed/outage.ts); the E2E stack
    // no longer sets its own (ADR-0010 C-216 (1) set 5 s and a 20 s stale-after).
    ...(receivers === null ? [] : receiverArguments(receivers)),
  ];
}

function envFile(path: string, values: Readonly<Record<string, string>>): string {
  writeFileSync(
    path,
    Object.entries(values)
      .map(([k, v]) => `${k}=${v}\n`)
      .join(''),
    { encoding: 'utf8', mode: 0o600 },
  );
  return path;
}

function labelArgs(runId: string): string[] {
  return ['--label', `${STACK_LABEL}=${runId}`];
}

function memoryArgs(bytes: number): string[] {
  return ['--memory', String(bytes), '--memory-swap', String(bytes)];
}

function bind(source: string, target: string): string[] {
  return ['--mount', `type=bind,source=${source},target=${target},readonly`];
}

/**
 * Removes the containers of an earlier run whose owner process is gone (a run killed before its
 * teardown). Objects of a live run, or of any other label, are never touched. The caller holds the
 * server-it lock (e2e/stack/lock.ts), so no other stack of this working tree is starting meanwhile.
 * The directory ui/e2e/.stack/<run> of the earlier run is kept (ADR-0010 C-235 (8): only the run
 * that made it deletes it); its path is logged for removal by hand.
 */
export async function removeLeftovers(log: Log): Promise<void> {
  const previous = readRunState();
  if (previous === null || previous.reused) {
    clearSharedRunFiles();
    return;
  }
  if (previous.owner_pid === DETACHED_OWNER) {
    throw new Error(
      `The stack ${previous.run_id} started by "node e2e/stack/cli.ts up" is running at ${previous.stack_url}: reuse it with ARGOS_E2E_STACK_URL=${previous.stack_url}, or remove it with "node e2e/stack/cli.ts down"`,
    );
  }
  if (previous.owner_pid !== process.pid && processAlive(previous.owner_pid)) {
    throw new Error(
      `Another E2E stack (${previous.run_id}, process ${String(previous.owner_pid)}) is running from this working tree: wait for it or stop it (node e2e/stack/cli.ts down)`,
    );
  }
  const removed = await removeRun(previous.run_id);
  if (removed.length > 0) {
    log(`removed leftovers of ${previous.run_id}: ${removed.join(', ')}`);
  }
  removeRunState();
  clearSharedRunFiles();
  if (existsSync(runDir(previous.run_id))) {
    log(
      `the directory ${runDir(previous.run_id)} of the dead run ${previous.run_id} is kept (its logs, and secrets/ if it crashed before its teardown): delete it by hand when it is no longer needed`,
    );
  }
}

/**
 * Deletes the seed manifest and the session of an earlier run (the files of the working tree's
 * current stack, which a new run replaces). Run directories ui/e2e/.stack/<run> are never deleted
 * here: only the run that made one deletes it (stopStack, removeRunOutputs).
 */
export function clearSharedRunFiles(): void {
  rmSync(MANIFEST_FILE, { force: true });
  rmSync(SESSION_FILE, { force: true });
}

async function waitPostgres(name: string, log: Log): Promise<void> {
  await waitFor(
    async () => {
      await assertRunning(name);
      // TCP, not the socket: the image's init phase runs a socket-only temporary server.
      const result = await run(
        'docker',
        [
          'exec',
          name,
          'pg_isready',
          '-h',
          '127.0.0.1',
          '-p',
          '5432',
          '-U',
          'postgres',
          '-d',
          'argos',
        ],
        { allowFailure: true, timeoutMs: 10_000 },
      );
      return result.code === 0 ? true : undefined;
    },
    { timeoutMs: 120_000, what: `PostgreSQL ${name}`, intervalMs: 1000 },
  );
  log(`PostgreSQL ${name} accepts connections`);
}

async function assertRunning(name: string): Promise<void> {
  const status = await docker(['inspect', '-f', '{{.State.Status}}', name], { allowFailure: true });
  if (status !== 'running') {
    throw new FatalWait(
      `container ${name} is ${status === '' ? 'gone' : status}:\n${await containerLogs(name, 80)}`,
    );
  }
}

/**
 * Starts the stack of a new run and writes run.json. A `fresh` stack (WO-46) has the same
 * containers, limits and labels but no unattended administrator and no fake alert receivers.
 */
export async function startStack(
  runId: string,
  log: Log,
  variant: StackVariant = 'seeded',
): Promise<StartedStack> {
  const timings: Record<string, number> = {};
  const started = Date.now();
  const built = stackJars();
  for (const warning of built.warnings) {
    log(`WARNING ${warning}`);
  }
  const jars = snapshotJars(built, jarsDir(runId));
  const images = stackImages();
  const names = stackNames(runId);
  const secretDir = secretsDir(runId);
  mkdirSync(logsDir(runId), { recursive: true });
  const secrets = createStackSecrets(secretDir);
  const redact = secretValues(secrets);

  await docker(['network', 'create', ...labelArgs(runId), names.network]);

  // PostgreSQL ---------------------------------------------------------------------------------
  await docker([
    'run',
    '-d',
    '--name',
    names.postgres,
    ...labelArgs(runId),
    '--network',
    names.network,
    ...memoryArgs(POSTGRES_MEMORY_BYTES),
    '-e',
    'POSTGRES_USER=postgres',
    '-e',
    `POSTGRES_PASSWORD_FILE=${SECRETS_MOUNT}/${SECRET_FILES.pgSuperuser}`,
    '-e',
    'POSTGRES_DB=argos',
    ...bind(secretDir, SECRETS_MOUNT),
    ...bind(join(REPO_ROOT, 'deploy', 'postgres'), '/argos-deploy'),
    '-p',
    '127.0.0.1::5432',
    images.postgres,
  ]);
  // ClickHouse ---------------------------------------------------------------------------------
  const chEnv = envFile(join(secretDir, 'clickhouse.env'), {
    CLICKHOUSE_SKIP_USER_SETUP: '1',
    ...clickHouseMemoryEnv(CLICKHOUSE_MEMORY_BYTES),
    ARGOS_CH_WRITER_PASSWORD_SHA256: sha256Hex(secrets.chWriter),
    ARGOS_CH_READER_PASSWORD_SHA256: sha256Hex(secrets.chReader),
    ARGOS_CH_MIGRATOR_PASSWORD_SHA256: sha256Hex(secrets.chMigrator),
  });
  const chDir = join(REPO_ROOT, 'deploy', 'clickhouse');
  await docker([
    'run',
    '-d',
    '--name',
    names.clickhouse,
    ...labelArgs(runId),
    '--network',
    names.network,
    ...memoryArgs(CLICKHOUSE_MEMORY_BYTES),
    '--ulimit',
    'nofile=262144:262144',
    '--env-file',
    chEnv,
    ...bind(join(chDir, 'config.d', 'argos.xml'), '/etc/clickhouse-server/config.d/argos.xml'),
    ...bind(join(chDir, 'users.d', 'argos.xml'), '/etc/clickhouse-server/users.d/argos.xml'),
    '-p',
    '127.0.0.1::8123',
    images.clickhouse,
  ]);

  await waitPostgres(names.postgres, log);
  await run(
    'docker',
    [
      'exec',
      '-i',
      names.postgres,
      'psql',
      '-X',
      '-q',
      '-v',
      'ON_ERROR_STOP=1',
      '-U',
      'postgres',
      '-d',
      'argos',
    ],
    { input: rolesScript(secrets), secrets: redact, timeoutMs: 60_000 },
  );
  log('PostgreSQL roles created (deploy/postgres/roles.sql)');
  const pgPort = await publishedPort(names.postgres, 5432);
  const chPort = await publishedPort(names.clickhouse, 8123);
  const clickhouseUrl = `http://127.0.0.1:${String(chPort)}`;
  await waitFor(
    async () => {
      await assertRunning(names.clickhouse);
      const ping = await httpGet(`${clickhouseUrl}/ping`);
      return ping.status === 200 ? true : undefined;
    },
    { timeoutMs: 180_000, what: `ClickHouse ${names.clickhouse}` },
  );
  log(`ClickHouse ${names.clickhouse} answers /ping`);
  timings.databases_s = (Date.now() - started) / 1000;

  // Server ---------------------------------------------------------------------------------------
  const serverStart = Date.now();
  // Fixed host ports (the API, the management port, the gRPC port and, for a seeded stack, the fake
  // SMTP receiver), all distinct: restart-server keeps the same published ports, so running agents
  // reconnect to the restarted server.
  const [port = 0, managementPort = 0, grpcHostPort = 0, smtpPort = 0] = await freePorts(
    variant === 'seeded' ? 4 : 3,
  );
  const publicUrl = `http://127.0.0.1:${String(port)}`;
  const serverEnv = envFile(
    join(secretDir, 'server.env'),
    serverEnvironment(runId, port, secrets.masterKey, variant),
  );
  // Fake alert receivers (WO-38): the SMTP port is fixed now (a server setting); a free host port,
  // which the alert spec's SMTP receiver binds on 127.0.0.1. A fresh stack has no alert tests.
  let receivers: ReceiverStackConfig | null = null;
  if (variant === 'seeded') {
    receivers = receiverConfig(
      await resolveHostGateway(runId, images.serverJre, names.network, log),
      smtpPort,
    );
    writeReceiverConfig(runId, receivers);
  }
  await docker([
    'run',
    '-d',
    '--name',
    names.server,
    ...labelArgs(runId),
    '--network',
    names.network,
    ...memoryArgs(SERVER_MEMORY_BYTES),
    '--user',
    '10001:10001',
    '--tmpfs',
    '/data:rw,uid=10001,gid=10001,mode=0700',
    '--tmpfs',
    '/logs:rw,uid=10001,gid=10001,mode=0700',
    '--workdir',
    '/data',
    '--env-file',
    serverEnv,
    ...(receivers === null ? [] : ['--add-host', `${RECEIVER_HOST_ALIAS}:host-gateway`]),
    ...bind(jars.server, '/opt/argos/argos-server.jar'),
    ...bind(secretDir, SECRETS_MOUNT),
    ...serverPortArgs({ api: port, management: managementPort, grpc: grpcHostPort }),
    images.serverJre,
    ...serverArguments(publicUrl, receivers),
  ]);
  const { managementUrl, grpcPort } = await waitServerReady(names.server);
  timings.server_s = (Date.now() - serverStart) / 1000;
  log(`server ${names.server} ready at ${publicUrl} (${String(timings.server_s)} s)`);

  const state: RunState = {
    run_id: runId,
    created_at: new Date().toISOString(),
    owner_pid: process.pid,
    reused: false,
    stack_url: publicUrl,
    management_url: managementUrl,
    grpc_port: grpcPort,
    clickhouse_url: clickhouseUrl,
    postgres_jdbc_url: `jdbc:postgresql://127.0.0.1:${String(pgPort)}/argos`,
    containers: names,
    csp_violations_at_start: null,
    timings,
  };
  writeRunState(state);
  return { state, secrets, jars };
}

/** The host ports of the server container (all on 127.0.0.1). */
export interface ServerPorts {
  readonly api: number;
  readonly management: number;
  readonly grpc: number;
}

/**
 * The server container's port publications: every one on a fixed 127.0.0.1 host port, so a
 * stopped and started container (restart-server) keeps them (Docker picks a new host port on every
 * start only for a publication without one).
 */
export function serverPortArgs(ports: ServerPorts): string[] {
  return [
    '-p',
    `127.0.0.1:${String(ports.api)}:${String(ports.api)}`,
    '-p',
    `127.0.0.1:${String(ports.management)}:8081`,
    '-p',
    `127.0.0.1:${String(ports.grpc)}:9100`,
  ];
}

/**
 * Waits until the server container is ready (/actuator/health/readiness UP on the management
 * port; the group includes the migrations) and returns its published management URL and gRPC port.
 */
async function waitServerReady(
  server: string,
): Promise<{ managementUrl: string; grpcPort: number }> {
  const managementUrl = `http://127.0.0.1:${String(await publishedPort(server, 8081))}`;
  const grpcPort = await publishedPort(server, 9100);
  await waitFor(
    async () => {
      await assertRunning(server);
      const health = await httpGet(`${managementUrl}/actuator/health/readiness`);
      return health.status === 200 && health.text.includes('"UP"') ? true : undefined;
    },
    {
      timeoutMs: 240_000,
      intervalMs: 2000,
      what: `server readiness ${managementUrl}/actuator/health/readiness`,
    },
  );
  return { managementUrl, grpcPort };
}

/**
 * Restarts the server of a running stack with the current boot jar (development of the UI or the
 * server against a seeded stack: `node e2e/stack/cli.ts restart-server`). The databases keep their
 * data; the server's /data tmpfs (JWT key, WAL, setup token) starts empty, so earlier sessions end.
 * The published host ports stay the same (serverPortArgs; a stack started before they were fixed
 * gets new management and gRPC ports, which run.json records).
 */
export async function restartServer(state: RunState, log: Log): Promise<RunState> {
  if (state.containers === null) {
    throw new Error(`run ${state.run_id} did not record its containers`);
  }
  const built = stackJars();
  for (const warning of built.warnings) {
    log(`WARNING ${warning}`);
  }
  const server = state.containers.server;
  await docker(['stop', '-t', '30', server]);
  copyFileSync(built.server, join(jarsDir(state.run_id), 'argos-server.jar'));
  await docker(['start', server]);
  const { managementUrl, grpcPort } = await waitServerReady(server);
  const next: RunState = { ...state, management_url: managementUrl, grpc_port: grpcPort };
  writeRunState(next);
  log(`server ${server} restarted with ${built.server}`);
  return next;
}

/** The secrets of a run started by this working tree (for a reused stack: from its run dir). */
export function runSecrets(runId: string): StackSecrets {
  return loadStackSecrets(secretsDir(runId));
}

/**
 * Stops a run: saves the container logs below the run's logs directory, removes the containers,
 * the network and the volumes, and deletes the run directory (secrets) unless `keep`.
 */
export async function stopStack(state: RunState, keep: boolean, log: Log): Promise<void> {
  if (state.reused) {
    log(`stack ${state.run_id} was reused (ARGOS_E2E_STACK_URL): left running`);
    return;
  }
  // The setup token of a fresh stack (WO-46) is in one server log line (16 §7.8): redacted too.
  const secrets = existsSync(secretsDir(state.run_id))
    ? [
        ...secretValues(runSecrets(state.run_id)),
        ...optionalSecrets(secretsDir(state.run_id), [SETUP_TOKEN_FILE]),
      ]
    : [];
  if (state.containers !== null) {
    const dir = logsDir(state.run_id);
    mkdirSync(dir, { recursive: true });
    // The stack's containers and the seeded targets (database target, SNMP devices) of the run.
    const labelled = (
      await docker(
        ['ps', '-a', '--filter', `label=${STACK_LABEL}=${state.run_id}`, '--format', '{{.Names}}'],
        { allowFailure: true },
      )
    )
      .split(/\s+/)
      .filter((n) => n.startsWith(NAME_PREFIX));
    const names = [
      ...new Set([
        state.containers.server,
        state.containers.clickhouse,
        state.containers.postgres,
        ...labelled,
      ]),
    ];
    for (const name of names) {
      writeFileSync(join(dir, `${name}.log`), await containerLogs(name, 2000, secrets), 'utf8');
    }
  }
  if (keep) {
    log(
      `ARGOS_E2E_KEEP=1: stack ${state.run_id} left running at ${state.stack_url} (node e2e/stack/cli.ts down removes it)`,
    );
    return;
  }
  const removed = await removeRun(state.run_id);
  log(`stack ${state.run_id} removed: ${removed.join(', ') || 'nothing left'}`);
  removeRunOutputs(state.run_id);
  removeRunState();
}

/**
 * Deletes what a removed run leaves below ui/e2e/.stack except its logs: the secrets, the loader
 * and seed-traffic outputs, the seeded targets' env files and recording (targets/), the XSS
 * sweep's record and smoke reports (xss-seed/, WO-46), the CSP
 * control record, the fake receiver settings (receivers.json), the
 * seed manifest and the session. Only `*.log`
 * files stay (diagnostics),
 * so the next `prettier --check .` of the UI does not trip over JSON and Markdown of a finished run.
 */
export function removeRunOutputs(runId: string): void {
  rmSync(secretsDir(runId), { recursive: true, force: true });
  for (const name of [
    'querydata',
    'seed-traffic',
    'jars',
    'container-install',
    'xss-seed',
    'targets',
  ]) {
    rmSync(join(runDir(runId), name), { recursive: true, force: true });
  }
  rmSync(cspControlFile(runId), { force: true });
  rmSync(join(runDir(runId), RECEIVERS_FILE), { force: true });
  rmSync(MANIFEST_FILE, { force: true });
  rmSync(SESSION_FILE, { force: true });
}

/** argos_csp_violations_total summed over its label sets, or null when it cannot be read. */
export function parseCspViolations(prometheusText: string): number | null {
  let found = false;
  let total = 0;
  for (const line of prometheusText.split(/\r?\n/)) {
    const match = /^argos_csp_violations_total(?:\{[^}]*\})?\s+([0-9.eE+-]+)/.exec(line);
    if (match?.[1] !== undefined) {
      found = true;
      total += Number.parseFloat(match[1]);
    }
  }
  return found ? total : null;
}

/** Reads the server's CSP violation counter (management port, Prometheus, metrics token). */
export async function readCspViolations(
  managementUrl: string,
  metricsToken: string,
): Promise<number | null> {
  try {
    const response = await httpGet(`${managementUrl}/actuator/prometheus`, {
      Authorization: `Bearer ${metricsToken}`,
    });
    return response.status === 200 ? parseCspViolations(response.text) : null;
  } catch {
    return null;
  }
}
