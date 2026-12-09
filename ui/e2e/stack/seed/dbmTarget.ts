// SPDX-License-Identifier: Apache-2.0
//
// Seed (f): a monitored PostgreSQL target of database monitoring (ADR-0011 C-306, docs/21, docs/18
// A.26; T-E2E-dbm-1 .. 6). The setup starts a PostgreSQL 16 container on the stack network (the
// pinned image of deploy/postgres/image.properties, pg_stat_statements preloaded, labelled and
// named like every stack container, no published port: the server reaches it by its container
// name), creates a small schema, runs the setup SQL of the administration API
// (GET /admin/integrations/install-sql, the operator's own script) as the superuser with a random
// password for the read-only monitoring account, registers the target through
// POST /admin/integrations/targets and starts a small workload inside the container (pgbench at a
// low rate over the local socket: one prepared lookup and one join, and one session blocked by
// another that holds a row lock). It waits until the collection items report ok and the busiest
// statement and an activity snapshot answer, then the setup records it in the manifest (`dbm`).
//
// Passwords: the superuser's goes to the container through an env file (0600, the run's targets
// directory, deleted at teardown); the monitoring account's only through psql's standard input and
// the API request body. Neither is on a command line or in a log line.
import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

import { docker, NAME_PREFIX, run, STACK_LABEL } from '../docker.ts';
import { FatalWait, waitFor } from '../wait.ts';

const MIB = 1024 * 1024;

/**
 * PostgreSQL with 32 MB shared buffers, 30 connections and the pgbench workload stays well below
 * this (measured about 90 MiB); counted in the stack's 5 GiB (e2e/stack/stack.ts).
 */
export const DBM_TARGET_MEMORY_BYTES = 192 * MIB;

/** The database of the target (and of its setup SQL). */
export const DBM_DATABASE = 'shop';
/** The read-only monitoring account the setup SQL creates. */
export const DBM_MONITOR_USER = 'argos_monitor';
/** The application account of the workload. */
export const DBM_APP_USER = 'shop_app';
/** The target's display name in Argos. */
export const DBM_TARGET_NAME = 'e2e-postgres';
/** The PostgreSQL major version of the pinned image (the install SQL's `version`). */
export const DBM_POSTGRES_VERSION = '16';

/**
 * The workload's lookup as the server shows it (the busiest statement): pg_stat_statements writes
 * `$1`, the server's statement text has `?` for every parameter (seen on the stack).
 */
export const DBM_BUSY_STATEMENT = 'SELECT id, note FROM orders WHERE customer = ?';

/** Collection intervals of the target (the shortest each item allows). */
export const DBM_ITEMS: Readonly<Record<string, number>> = {
  pg_query_metrics: 10,
  pg_activity: 5,
  pg_plans: 10,
  pg_metrics: 10,
};

/** The items that must report ok before the target counts as collected. */
export const DBM_READY_ITEMS = ['pg_query_metrics', 'pg_activity', 'pg_metrics', 'pg_settings'];

/** The container of the run's target. */
export function dbmContainerName(runId: string): string {
  return `${NAME_PREFIX}${runId}-dbm`;
}

/** The postgres command line: the settings the collector needs, small for a test stack. */
export function dbmTargetCommand(): string[] {
  const settings = [
    'shared_preload_libraries=pg_stat_statements',
    'pg_stat_statements.track=top',
    'track_io_timing=on',
    'track_activity_query_size=4096',
    'deadlock_timeout=200ms',
    'shared_buffers=32MB',
    'max_connections=30',
    'fsync=off',
    'synchronous_commit=off',
    'full_page_writes=off',
  ];
  return ['postgres', ...settings.flatMap((s) => ['-c', s])];
}

/** `docker run` arguments of the target container (the password comes in through `envFile`). */
export function dbmContainerArgs(
  runId: string,
  network: string,
  image: string,
  envFile: string,
): string[] {
  return [
    'run',
    '-d',
    '--name',
    dbmContainerName(runId),
    '--label',
    `${STACK_LABEL}=${runId}`,
    '--network',
    network,
    '--memory',
    String(DBM_TARGET_MEMORY_BYTES),
    '--memory-swap',
    String(DBM_TARGET_MEMORY_BYTES),
    '--env-file',
    envFile,
    image,
    ...dbmTargetCommand(),
  ];
}

/** The application schema and its account (run by the superuser in the target database). */
export function dbmSchemaSql(): string {
  return [
    `CREATE ROLE ${DBM_APP_USER} LOGIN;`,
    'CREATE TABLE orders (id bigserial PRIMARY KEY, customer integer NOT NULL, note text NOT NULL);',
    "INSERT INTO orders (customer, note) SELECT g % 100, 'note-' || g FROM generate_series(1, 5000) g;",
    'CREATE INDEX orders_customer ON orders (customer);',
    'CREATE TABLE lock_demo (id integer PRIMARY KEY, v integer NOT NULL);',
    'INSERT INTO lock_demo VALUES (1, 0);',
    `GRANT SELECT, UPDATE ON ALL TABLES IN SCHEMA public TO ${DBM_APP_USER};`,
    'ANALYZE;',
    '',
  ].join('\n');
}

/**
 * The pgbench script of the workload: the busiest statement (prepared: pg_stat_statements shows it
 * with $1) and a join that makes a second, slower statement.
 */
export function dbmWorkloadScript(): string {
  return [
    '\\set c random(1, 100)',
    'SELECT id, note FROM orders WHERE customer = :c;',
    'SELECT o.customer, count(*) FROM orders o JOIN orders p ON p.customer = o.customer WHERE o.customer = :c GROUP BY o.customer;',
    '',
  ].join('\n');
}

/** Where the workload script is written inside the container. */
export const DBM_WORKLOAD_FILE = '/tmp/argos-e2e-workload.sql';

/** pgbench: two clients, 10 transactions per second in all, a day long (ends with the container). */
export function dbmWorkloadArgs(container: string): string[] {
  return [
    'exec',
    '-d',
    '-u',
    'postgres',
    container,
    'pgbench',
    '-n',
    '-h',
    '/var/run/postgresql',
    '-U',
    DBM_APP_USER,
    '-M',
    'prepared',
    '-c',
    '2',
    '-j',
    '1',
    '-R',
    '10',
    '-T',
    '86400',
    '-f',
    DBM_WORKLOAD_FILE,
    DBM_DATABASE,
  ];
}

/** psql in the container over the local socket (trust) as `user`, `sql` on the command line. */
function psqlCommand(container: string, user: string, sql: string, detached: boolean): string[] {
  return [
    'exec',
    ...(detached ? ['-d'] : []),
    '-u',
    'postgres',
    container,
    'psql',
    '-X',
    '-q',
    '-h',
    '/var/run/postgresql',
    '-U',
    user,
    '-d',
    DBM_DATABASE,
    '-c',
    sql,
  ];
}

/** The session that holds the row lock (a transaction kept open by pg_sleep). */
export function dbmLockHolderArgs(container: string): string[] {
  return psqlCommand(
    container,
    DBM_APP_USER,
    'BEGIN; UPDATE lock_demo SET v = v + 1 WHERE id = 1; SELECT pg_sleep(86400) /* argos-e2e lock holder */; COMMIT;',
    true,
  );
}

/** The session blocked by the holder (waits for the row lock until the container ends). */
export function dbmLockWaiterArgs(container: string): string[] {
  return psqlCommand(
    container,
    DBM_APP_USER,
    'UPDATE lock_demo SET v = v + 1 WHERE id = 1 /* argos-e2e blocked session */',
    true,
  );
}

/** A setup SQL step of GET /admin/integrations/install-sql (docs/14 §4.x). */
export interface InstallStep {
  readonly purpose?: string;
  readonly sql: string;
  readonly database?: string | null;
  readonly connect_as?: string | null;
}

/** The step's SQL with the password placeholder filled (never logged). */
export function stepSql(step: InstallStep, password: string): string {
  if (!/^[A-Za-z0-9]{16,}$/.test(password)) {
    throw new Error('the monitoring password must be 16 or more letters and digits');
  }
  return `${step.sql.split('<password>').join(password)}\n`;
}

/** The database a step runs in: its own, else the target database. */
export function stepDatabase(step: InstallStep): string {
  return typeof step.database === 'string' && step.database !== '' ? step.database : DBM_DATABASE;
}

/** The body of POST /admin/integrations/targets. */
export function dbmTargetRequest(host: string, password: string): Record<string, unknown> {
  return {
    vendor: 'postgresql',
    name: DBM_TARGET_NAME,
    host,
    port: 5432,
    database: DBM_DATABASE,
    username: DBM_MONITOR_USER,
    password,
    tls_mode: 'disable',
    items: Object.fromEntries(
      Object.entries(DBM_ITEMS).map(([id, seconds]) => [
        id,
        { enabled: true, interval_seconds: seconds },
      ]),
    ),
  };
}

/** GET /databases/{entityId}/monitoring (the part the seed reads). */
export interface DbmMonitoring {
  readonly instances?: readonly {
    readonly items?: readonly {
      readonly item: string;
      readonly status: string;
      readonly reason?: string | null;
    }[];
  }[];
}

/** The ready items' status, and the ones not ok yet (with their status and reason). */
export function itemsNotReady(monitoring: DbmMonitoring): string[] {
  const status = new Map<string, string>();
  for (const instance of monitoring.instances ?? []) {
    for (const item of instance.items ?? []) {
      status.set(
        item.item,
        item.reason === undefined || item.reason === null
          ? item.status
          : `${item.status} (${item.reason})`,
      );
    }
  }
  return DBM_READY_ITEMS.filter((id) => status.get(id) !== 'ok').map(
    (id) => `${id}=${status.get(id) ?? 'absent'}`,
  );
}

/** A row of GET /databases/{id}/dbm/queries (the part the seed reads). */
export interface DbmQueryRow {
  readonly signature: string;
  readonly text: string | null;
  readonly calls?: number | null;
}

/** The workload's lookup among the collected statements, or undefined. */
export function busyStatement(rows: readonly DbmQueryRow[]): DbmQueryRow | undefined {
  return rows.find(
    (row) =>
      row.signature !== '0' &&
      row.text !== null &&
      /FROM orders WHERE customer = (\?|\$1)/.test(row.text.replace(/\s+/g, ' ')),
  );
}

/** What the manifest records of the target (e2e/stack/manifest.ts ManifestDbm). */
export interface SeedDbm {
  readonly target_id: string;
  readonly entity_id: string;
  readonly name: string;
  readonly vendor: 'postgresql';
  readonly database: string;
  readonly container: string;
  readonly monitor_user: string;
  readonly busy_signature: string;
  readonly registered_at: string;
  readonly ready_at: string;
}

/** The part of ApiSession the seed uses. */
export interface DbmSeedApi {
  request(
    method: string,
    path: string,
    options?: {
      readonly body?: unknown;
      readonly query?: Readonly<Record<string, string | number | boolean | undefined>>;
      readonly expect?: readonly number[];
    },
  ): Promise<{ readonly status: number; readonly body: unknown }>;
  data<T>(
    path: string,
    query?: Readonly<Record<string, string | number | boolean | undefined>>,
  ): Promise<T>;
}

export interface DbmSeedOptions {
  readonly runId: string;
  readonly network: string;
  readonly image: string;
  /** Directory of the run's target secrets (0600 files, deleted at teardown). */
  readonly secretsDir: string;
  readonly api: DbmSeedApi;
  readonly newPassword: () => string;
  readonly log: (line: string) => void;
  /** Longest wait for the collection (default 240 s). */
  readonly timeoutMs?: number;
}

function iso(ms: number): string {
  return new Date(ms).toISOString();
}

async function waitTargetPostgres(container: string, timeoutMs: number): Promise<void> {
  await waitFor(
    async () => {
      const state = await docker(['inspect', '-f', '{{.State.Status}}', container], {
        allowFailure: true,
      });
      if (state !== 'running') {
        throw new FatalWait(`container ${container} is ${state === '' ? 'gone' : state}`);
      }
      // The image's entrypoint runs a temporary server for the initialization first: wait for the
      // final one (it listens on TCP; the temporary one does not).
      const ready = await run(
        'docker',
        ['exec', container, 'pg_isready', '-h', '127.0.0.1', '-U', 'postgres', '-d', DBM_DATABASE],
        { allowFailure: true },
      );
      return ready.code === 0 ? true : undefined;
    },
    { timeoutMs, intervalMs: 1000, what: `PostgreSQL target ${container}` },
  );
}

/**
 * Starts, prepares, registers and loads the target; resolves with what the manifest records, or
 * throws with the reason (the caller records it in missing_optional, category dbm_target).
 */
export async function seedDbmTarget(options: DbmSeedOptions): Promise<SeedDbm> {
  const { runId, api, log } = options;
  const timeoutMs = options.timeoutMs ?? 240_000;
  const container = dbmContainerName(runId);
  const superPassword = options.newPassword();
  const monitorPassword = options.newPassword();
  mkdirSync(options.secretsDir, { recursive: true, mode: 0o700 });
  const envFile = join(options.secretsDir, 'dbm-target.env');
  writeFileSync(
    envFile,
    `POSTGRES_USER=postgres\nPOSTGRES_PASSWORD=${superPassword}\nPOSTGRES_DB=${DBM_DATABASE}\n`,
    { encoding: 'utf8', mode: 0o600 },
  );
  const secrets = [superPassword, monitorPassword];

  await docker(dbmContainerArgs(runId, options.network, options.image, envFile));
  await waitTargetPostgres(container, 120_000);
  await run(
    'docker',
    [
      'exec',
      '-i',
      '-u',
      'postgres',
      container,
      'psql',
      '-X',
      '-q',
      '-v',
      'ON_ERROR_STOP=1',
      '-h',
      '/var/run/postgresql',
      '-U',
      'postgres',
      '-d',
      DBM_DATABASE,
    ],
    { input: dbmSchemaSql(), timeoutMs: 60_000, secrets },
  );

  // The operator's setup SQL, as the administration API writes it for this engine and version.
  const install = await api.data<{ steps: InstallStep[] }>('/admin/integrations/install-sql', {
    vendor: 'postgresql',
    version: DBM_POSTGRES_VERSION,
    username: DBM_MONITOR_USER,
    databases: DBM_DATABASE,
  });
  if (install.steps.length === 0) {
    throw new Error('GET /admin/integrations/install-sql answered no step');
  }
  for (const [i, step] of install.steps.entries()) {
    await run(
      'docker',
      [
        'exec',
        '-i',
        '-u',
        'postgres',
        container,
        'psql',
        '-X',
        '-q',
        '-v',
        'ON_ERROR_STOP=1',
        '-h',
        '/var/run/postgresql',
        '-U',
        'postgres',
        '-d',
        stepDatabase(step),
      ],
      { input: stepSql(step, monitorPassword), timeoutMs: 60_000, secrets },
    ).catch((error: unknown) => {
      throw new Error(
        `setup SQL step ${String(i + 1)} (${step.purpose ?? 'no purpose'}) failed: ${error instanceof Error ? error.message : String(error)}`,
      );
    });
  }
  log(`DBM target ${container}: setup SQL of the API run (${String(install.steps.length)} steps)`);

  const created = await api.request('POST', '/admin/integrations/targets', {
    body: dbmTargetRequest(container, monitorPassword),
    expect: [201],
  });
  const target = (created.body as { data?: { target_id?: string; entity_id?: string } }).data;
  if (target?.entity_id === undefined || target.target_id === undefined) {
    throw new Error('POST /admin/integrations/targets answered no target_id or entity_id');
  }
  const registeredAt = Date.now();
  log(`DBM target registered: entity ${target.entity_id}`);

  // The workload: the script written through stdin, pgbench and the lock pair detached.
  await run('docker', ['exec', '-i', container, 'sh', '-c', `cat > ${DBM_WORKLOAD_FILE}`], {
    input: dbmWorkloadScript(),
    timeoutMs: 30_000,
  });
  await docker(dbmWorkloadArgs(container));
  await docker(dbmLockHolderArgs(container));
  // The waiter only after the holder has the lock (it would take the lock itself otherwise).
  await waitFor(
    async () => {
      const held = await run(
        'docker',
        [
          'exec',
          '-u',
          'postgres',
          container,
          'psql',
          '-X',
          '-tA',
          '-h',
          '/var/run/postgresql',
          '-U',
          'postgres',
          '-d',
          DBM_DATABASE,
          '-c',
          "SELECT count(*) FROM pg_stat_activity WHERE query LIKE '%argos-e2e lock holder%' AND state = 'active' AND pid <> pg_backend_pid()",
        ],
        { allowFailure: true },
      );
      return held.stdout.trim() === '1' ? true : undefined;
    },
    { timeoutMs: 30_000, what: 'the lock holder session' },
  );
  await docker(dbmLockWaiterArgs(container));

  const id = encodeURIComponent(target.entity_id);
  await waitFor(
    async () => {
      const monitoring = await api.data<DbmMonitoring>(`/databases/${id}/monitoring`);
      const pending = itemsNotReady(monitoring);
      if (pending.length > 0) {
        throw new Error(`items not ok: ${pending.join(', ')}`);
      }
      return true;
    },
    { timeoutMs, intervalMs: 3000, what: `the collection of ${DBM_TARGET_NAME}` },
  );
  const busy = await waitFor(
    async () => {
      const now = Date.now();
      const rows = await api.data<DbmQueryRow[]>(`/databases/${id}/dbm/queries`, {
        from: iso(now - 60 * 60_000),
        to: iso(now),
        sort: 'total_time_ms:desc',
        limit: 50,
      });
      const row = busyStatement(rows);
      if (row === undefined) {
        throw new Error(`the workload's statement is not among ${String(rows.length)} statements`);
      }
      return row;
    },
    { timeoutMs, intervalMs: 3000, what: `the workload's statement on ${DBM_TARGET_NAME}` },
  );
  await waitFor(
    async () => {
      const now = Date.now();
      const snapshots = await api.data<{ ts: string }[]>(
        `/databases/${id}/dbm/activity/snapshots`,
        { from: iso(now - 60 * 60_000), to: iso(now) },
      );
      return snapshots.length > 0 ? true : undefined;
    },
    { timeoutMs, intervalMs: 3000, what: `an activity snapshot of ${DBM_TARGET_NAME}` },
  );
  const readyAt = Date.now();
  log(
    `DBM target ready in ${String(Math.round((readyAt - registeredAt) / 1000))} s (busiest statement ${busy.signature})`,
  );
  return {
    target_id: target.target_id,
    entity_id: target.entity_id,
    name: DBM_TARGET_NAME,
    vendor: 'postgresql',
    database: DBM_DATABASE,
    container,
    monitor_user: DBM_MONITOR_USER,
    busy_signature: busy.signature,
    registered_at: iso(registeredAt),
    ready_at: iso(readyAt),
  };
}
