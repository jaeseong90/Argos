// SPDX-License-Identifier: Apache-2.0
//
// The database target seed (e2e/stack/seed/dbmTarget.ts, ADR-0011 C-306): the container is labelled
// and limited like every stack container with pg_stat_statements preloaded and no published port,
// the password reaches it through the env file only, the setup SQL steps get the password and their
// database, the target request asks for the short intervals, the readiness reads the monitoring
// answer, and the busiest statement is the workload's lookup.
import { describe, expect, it } from 'vitest';

import { NAME_PREFIX, STACK_LABEL } from '../docker';

import {
  busyStatement,
  DBM_BUSY_STATEMENT,
  DBM_DATABASE,
  DBM_MONITOR_USER,
  DBM_TARGET_MEMORY_BYTES,
  dbmContainerArgs,
  dbmContainerName,
  dbmLockHolderArgs,
  dbmLockWaiterArgs,
  dbmSchemaSql,
  dbmTargetCommand,
  dbmTargetRequest,
  dbmWorkloadArgs,
  dbmWorkloadScript,
  itemsNotReady,
  stepDatabase,
  stepSql,
} from './dbmTarget';

const RUN = 'r20301231-0000-abcd';
const IMAGE =
  'postgres:16.15@sha256:5db6dac2ef5dcff512f4f00a009c3c332b9f2f28f24277175bf3e4a3d02ef83a';
const PASSWORD = 'a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6'; // gitleaks:allow (test value)

describe('the target container', () => {
  it('is named, labelled and limited like the stack, on its network, without a published port', () => {
    const args = dbmContainerArgs(RUN, `${NAME_PREFIX}${RUN}`, IMAGE, '/x/targets/dbm-target.env');
    expect(dbmContainerName(RUN)).toBe(`${NAME_PREFIX}${RUN}-dbm`);
    expect(args.slice(0, 4)).toEqual(['run', '-d', '--name', `${NAME_PREFIX}${RUN}-dbm`]);
    expect(args).toContain(`${STACK_LABEL}=${RUN}`);
    expect(args[args.indexOf('--network') + 1]).toBe(`${NAME_PREFIX}${RUN}`);
    expect(args[args.indexOf('--memory') + 1]).toBe(String(DBM_TARGET_MEMORY_BYTES));
    expect(args[args.indexOf('--memory-swap') + 1]).toBe(String(DBM_TARGET_MEMORY_BYTES));
    expect(args[args.indexOf('--env-file') + 1]).toBe('/x/targets/dbm-target.env');
    expect(args).not.toContain('-p');
    expect(args.join(' ')).not.toMatch(/PASSWORD/);
    expect(args).toContain(IMAGE);
  });

  it('preloads pg_stat_statements and keeps PostgreSQL small', () => {
    const command = dbmTargetCommand();
    expect(command[0]).toBe('postgres');
    expect(command).toContain('shared_preload_libraries=pg_stat_statements');
    expect(command).toContain('track_activity_query_size=4096');
    expect(command).toContain('shared_buffers=32MB');
    expect(command).toContain('max_connections=30');
  });
});

describe('schema and workload', () => {
  it('creates the application account, the orders table and the lock table', () => {
    const sql = dbmSchemaSql();
    expect(sql).toMatch(/CREATE ROLE shop_app LOGIN;/);
    expect(sql).toMatch(/CREATE TABLE orders/);
    expect(sql).toMatch(/CREATE TABLE lock_demo/);
    expect(sql).not.toMatch(/PASSWORD/);
  });

  it('runs the busiest statement prepared, at a low rate, over the local socket', () => {
    expect(dbmWorkloadScript()).toContain('SELECT id, note FROM orders WHERE customer = :c;');
    const args = dbmWorkloadArgs('c1');
    expect(args.slice(0, 2)).toEqual(['exec', '-d']);
    expect(args).toContain('pgbench');
    expect(args[args.indexOf('-M') + 1]).toBe('prepared');
    expect(args[args.indexOf('-R') + 1]).toBe('10');
    expect(args[args.indexOf('-h') + 1]).toBe('/var/run/postgresql');
    expect(args.at(-1)).toBe(DBM_DATABASE);
  });

  it('starts one session that holds the row lock and one that waits for it, both detached', () => {
    const holder = dbmLockHolderArgs('c1');
    const waiter = dbmLockWaiterArgs('c1');
    expect(holder.slice(0, 2)).toEqual(['exec', '-d']);
    expect(waiter.slice(0, 2)).toEqual(['exec', '-d']);
    expect(holder.at(-1)).toMatch(/^BEGIN; UPDATE lock_demo .* pg_sleep\(86400\)/);
    expect(waiter.at(-1)).toMatch(/^UPDATE lock_demo SET v = v \+ 1 WHERE id = 1/);
  });
});

describe('the setup SQL of the API', () => {
  it('fills every password placeholder and runs a step in its own database or the target one', () => {
    const step = {
      sql: "CREATE ROLE argos_monitor WITH LOGIN PASSWORD '<password>';\n-- ALTER ROLE argos_monitor WITH LOGIN PASSWORD '<password>';",
      database: null,
    };
    const sql = stepSql(step, PASSWORD);
    expect(sql).not.toContain('<password>');
    expect(sql.split(PASSWORD)).toHaveLength(3);
    expect(stepDatabase(step)).toBe(DBM_DATABASE);
    expect(stepDatabase({ sql: 'x', database: 'postgres' })).toBe('postgres');
  });

  it('refuses a password that would need quoting', () => {
    expect(() => stepSql({ sql: '<password>' }, "x'; DROP ROLE x; --")).toThrow(
      /letters and digits/,
    );
    expect(() => stepSql({ sql: '<password>' }, 'short1')).toThrow(/letters and digits/);
  });
});

describe('registration and readiness', () => {
  it('registers the container by name with the monitoring account and short intervals', () => {
    const body = dbmTargetRequest(dbmContainerName(RUN), PASSWORD);
    expect(body).toMatchObject({
      vendor: 'postgresql',
      host: `${NAME_PREFIX}${RUN}-dbm`,
      port: 5432,
      database: DBM_DATABASE,
      username: DBM_MONITOR_USER,
      password: PASSWORD,
      tls_mode: 'disable',
      items: {
        pg_query_metrics: { enabled: true, interval_seconds: 10 },
        pg_activity: { enabled: true, interval_seconds: 5 },
      },
    });
  });

  it('names the items that are not ok yet, with their status and reason', () => {
    expect(
      itemsNotReady({
        instances: [
          {
            items: [
              { item: 'pg_query_metrics', status: 'ok' },
              { item: 'pg_activity', status: 'ok' },
              { item: 'pg_metrics', status: 'critical', reason: 'connection_refused' },
            ],
          },
        ],
      }),
    ).toEqual(['pg_metrics=critical (connection_refused)', 'pg_settings=absent']);
    expect(
      itemsNotReady({
        instances: [
          {
            items: ['pg_query_metrics', 'pg_activity', 'pg_metrics', 'pg_settings'].map((item) => ({
              item,
              status: 'ok',
            })),
          },
        ],
      }),
    ).toEqual([]);
  });

  it('finds the workload lookup among the statements, not a summary row', () => {
    expect(DBM_BUSY_STATEMENT).toContain('customer = ?');
    expect(
      busyStatement([
        { signature: '0', text: 'other statements' },
        { signature: '11', text: 'SELECT 1' },
        { signature: '12', text: 'SELECT id, note\n  FROM orders WHERE customer = ?' },
      ])?.signature,
    ).toBe('12');
    // The text of pg_stat_statements itself (before the server's normalization) also counts.
    expect(
      busyStatement([{ signature: '14', text: 'SELECT id, note FROM orders WHERE customer = $1' }])
        ?.signature,
    ).toBe('14');
    expect(busyStatement([{ signature: '13', text: null }])).toBeUndefined();
  });
});
