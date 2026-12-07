// SPDX-License-Identifier: Apache-2.0
//
// T-UI-158: the database calls of the Databases area (api/databases.ts, ADR-0011 C-295 (5)): the
// entity API's paths and parameters (docs/14 §4.23), answers checked by form (an answer of another
// form is an invalid_response error, never a half-filled row), 64-bit ids kept as strings, the
// vendor and address from the identity key, the monitoring state from `monitored` and `sources`,
// cluster membership and aliases (C-301), relations seen from the entity, and the last connection
// check from `argos_integration_status` (the metrics query API).
// Requirements (test/README.md §5): { type: 'req', description: 'C-293' }, { type: 'req', description: 'SEC-60' }
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import {
  envelope,
  errorBody,
  installApiStub,
  uninstallApiStub,
  type ApiStub,
} from '../../test/apiStub';
import {
  dbEntity,
  DB_BILLING,
  DB_ORDERS,
  healthAnswer,
  relation,
  serviceRef,
} from '../features/databases/testing/fixtures';

import {
  getDatabase,
  getDatabaseHealth,
  getEntityRelations,
  HEALTH_WINDOW_MS,
  listDatabases,
  parseVendor,
  splitIdentity,
  usedByOf,
  withHealth,
} from './databases';
import { isApiError } from './errors';

let stub: ApiStub;

beforeEach(() => {
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
});

const isCode = (code: string) => (error: unknown) => isApiError(error) && error.code === code;

describe('T-UI-158 database calls of the Databases area', () => {
  it('T-UI-158 lists database entities with kind, limit, search, team and cursor, keeping 64-bit ids as strings', async () => {
    stub.on('GET /api/v1/entities', () =>
      envelope(
        [
          dbEntity(DB_ORDERS, 'postgresql://pg-orders.internal:5432', {
            name: 'orders-db',
            teams: [{ id: 't-1', name: 'Payments' }],
            aliases: [{ identity_key: 'postgresql://orders-rw:5432', source: 'admin' }],
            member_count: 3,
          }),
          // Another kind is left out even if a server answered it.
          serviceRef('7', 7),
        ],
        { next_cursor: 'c2' },
      ),
    );
    const page = await listDatabases({ q: 'orders', team: 'mine', cursor: 'c1' });
    const request = stub.calls('GET /api/v1/entities')[0];
    expect(request?.query.get('kind')).toBe('database');
    expect(request?.query.get('limit')).toBe('200');
    expect(request?.query.get('q')).toBe('orders');
    expect(request?.query.get('team')).toBe('mine');
    expect(request?.query.get('cursor')).toBe('c1');
    expect(page.nextCursor).toBe('c2');
    expect(page.items).toHaveLength(1);
    const [db] = page.items;
    expect(db?.id).toBe(DB_ORDERS);
    expect(db?.vendor).toBe('postgresql');
    expect(db?.address).toBe('pg-orders.internal:5432');
    expect(db?.monitoring).toBe('unmonitored');
    expect(db?.health).toBeNull();
    expect(db?.teams).toEqual(['Payments']);
    expect(db?.aliases).toEqual(['postgresql://orders-rw:5432']);
    expect(db?.memberCount).toBe(3);
  });

  it('T-UI-158 caps the limit at 200 and the search at 128 characters, and leaves out empty parameters', async () => {
    stub.on('GET /api/v1/entities', () => envelope([]));
    await listDatabases({ limit: 5000, q: '' });
    const first = stub.calls('GET /api/v1/entities')[0];
    expect(first?.query.get('limit')).toBe('200');
    expect(first?.query.has('q')).toBe(false);
    expect(first?.query.has('team')).toBe(false);
    expect(first?.query.has('cursor')).toBe(false);
    await listDatabases({ q: 'x'.repeat(300) });
    expect(stub.calls('GET /api/v1/entities')[1]?.query.get('q')).toHaveLength(128);
  });

  it('T-UI-158 refuses an answer of another form (a numeric id, a missing field, no envelope) as invalid_response', async () => {
    // A JSON number: 64-bit ids lose precision as numbers, so the documented form is a string.
    stub.on(
      'GET /api/v1/entities',
      () =>
        new Response(
          `{"data":[{"id":18446744073709551615,"kind":"database","identity_key":"mysql://m:3306","name":"m","tags":{},"sources":[],"monitored":false}],"meta":{}}`,
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        ),
    );
    await expect(listDatabases()).rejects.toSatisfy(isCode('invalid_response'));
    const withoutMonitored = dbEntity('1', 'mysql://m:3306');
    delete withoutMonitored.monitored;
    stub.on('GET /api/v1/entities', () => envelope([withoutMonitored]));
    await expect(listDatabases()).rejects.toSatisfy(isCode('invalid_response'));
    stub.on('GET /api/v1/entities', () => new Response('[]', { status: 200 }));
    await expect(listDatabases()).rejects.toSatisfy(isCode('invalid_response'));
  });

  it('T-UI-158 passes the server error through (status, code)', async () => {
    stub.on('GET /api/v1/entities', () => errorBody(429, 'rate_limited'));
    await expect(listDatabases()).rejects.toSatisfy(
      (error) => isApiError(error) && error.status === 429 && error.code === 'rate_limited',
    );
  });

  it('T-UI-158 reads one database; another kind, an unknown or malformed id are not found', async () => {
    stub.on(`GET /api/v1/entities/${DB_BILLING}`, () =>
      envelope(
        dbEntity(DB_BILLING, 'oracle://ora1:1521/BILLING', {
          sources: ['discovery', 'integration'],
          monitored: true,
          tags: { db_vendor: 'oracle', team: 'payments' },
          member_of: [{ id: '77', name: 'billing-cluster' }],
        }),
      ),
    );
    const db = await getDatabase(DB_BILLING);
    expect(db.vendor).toBe('oracle');
    expect(db.address).toBe('ora1:1521/BILLING');
    expect(db.monitoring).toBe('monitored');
    expect(db.tags.map(([key]) => key)).toEqual(['db_vendor', 'team']);
    expect(db.memberOf.map((c) => [c.id, c.name])).toEqual([['77', 'billing-cluster']]);
    stub.on('GET /api/v1/entities/5', () => envelope({ ...dbEntity('5', 'host-a'), kind: 'host' }));
    await expect(getDatabase('5')).rejects.toSatisfy(
      (error) => isApiError(error) && error.status === 404,
    );
    await expect(getDatabase('6')).rejects.toSatisfy(
      (error) => isApiError(error) && error.status === 404,
    );
    // The API answers 400 entityId invalid for an id beyond 64 bits: not found here.
    stub.on('GET /api/v1/entities/99999999999999999999', () =>
      errorBody(400, 'invalid_request', { details: [{ field: 'entityId', reason: 'invalid' }] }),
    );
    await expect(getDatabase('99999999999999999999')).rejects.toSatisfy(
      (error) => isApiError(error) && error.status === 404,
    );
    await expect(getDatabase('-1')).rejects.toSatisfy(
      (error) => isApiError(error) && error.status === 404,
    );
    expect(stub.calls('GET /api/v1/entities/-1')).toHaveLength(0);
  });

  it('T-UI-158 a database is monitored when `monitored` says so or an integration registered it', async () => {
    stub.on('GET /api/v1/entities', () =>
      envelope([
        dbEntity('1', 'mysql://a:3306', { monitored: true, sources: ['integration'] }),
        dbEntity('2', 'mysql://b:3306', { monitored: false, sources: ['integration'] }),
        dbEntity('3', 'mysql://c:3306', { monitored: false, sources: ['discovery', 'admin'] }),
      ]),
    );
    const { items } = await listDatabases();
    expect(items.map((db) => db.monitoring)).toEqual(['monitored', 'monitored', 'unmonitored']);
  });

  it('T-UI-158 normalises relations seen from the entity and keeps the services that use the database', async () => {
    stub.on(`GET /api/v1/entities/${DB_ORDERS}/relations`, () =>
      envelope(
        [
          relation('uses', 'in', serviceRef('11', 1, 'order-api')),
          relation('uses', 'in', serviceRef('12', 2)),
          relation('hosted_on', 'out', dbEntity('30', 'db-host-1', { kind: 'host' })),
          relation('member_of', 'out', dbEntity('40', 'postgresql://cluster:5432')),
          // The same service twice (two producers): one entry.
          relation('uses', 'in', serviceRef('11', 1, 'order-api')),
        ],
        { truncated: true },
      ),
    );
    const { relations, truncated } = await getEntityRelations(DB_ORDERS);
    expect(truncated).toBe(true);
    expect(relations.map((r) => [r.relation, r.direction, r.other.id, r.other.kind])).toEqual([
      ['uses', 'in', '11', 'service'],
      ['uses', 'in', '12', 'service'],
      ['hosted_on', 'out', '30', 'host'],
      ['member_of', 'out', '40', 'database'],
      ['uses', 'in', '11', 'service'],
    ]);
    expect(usedByOf(relations).map((ref) => ref.id)).toEqual(['11', '12']);
  });

  it('T-UI-158 reads the last connection check per address from argos_integration_status', async () => {
    const now = Date.parse('2026-12-07T09:01:00Z');
    stub.on('POST /api/v1/metrics/query', () =>
      envelope(
        healthAnswer([
          ['pg-orders:5432', [0, 2, null]],
          ['billing:3306', [null, null, 1]],
          ['silent:1433', [null, null, null]],
          ['odd:1521', [null, 7, null]],
        ]),
      ),
    );
    const health = await getDatabaseHealth(null, now);
    const request = stub.calls('POST /api/v1/metrics/query')[0];
    expect(request?.body).toEqual({
      from: new Date(now - HEALTH_WINDOW_MS).toISOString(),
      to: new Date(now).toISOString(),
      queries: [
        {
          id: 'health',
          name: 'argos_integration_status',
          filters: { item: ['connection'] },
          time_aggregation: 'last',
          space_aggregation: 'max',
          group_by: ['db_instance'],
        },
      ],
    });
    expect(request?.headers.get('X-Argos-CSRF')).toBe('csrf-token-1');
    expect(health.get('pg-orders:5432')).toEqual({
      health: 'critical',
      at: '2026-12-07T08:55:00Z',
    });
    expect(health.get('billing:3306')).toEqual({ health: 'warning', at: '2026-12-07T09:00:00Z' });
    expect(health.has('silent:1433')).toBe(false);
    expect(health.get('odd:1521')?.health).toBe('unknown');
    // One address: the filter names it.
    await getDatabaseHealth(['pg-orders:5432'], now);
    expect(
      (stub.calls('POST /api/v1/metrics/query')[1]?.body as { queries: { filters: unknown }[] })
        .queries[0]?.filters,
    ).toEqual({ item: ['connection'], db_instance: ['pg-orders:5432'] });
  });

  it('T-UI-158 a health query error is an error, and the merge marks monitored databases without a point', async () => {
    stub.on('POST /api/v1/metrics/query', () =>
      envelope({
        results: [
          {
            ...((healthAnswer([]).results as unknown[])[0] as object),
            error: { code: 'limit_exceeded' },
          },
        ],
      }),
    );
    await expect(getDatabaseHealth(null, Date.now())).rejects.toSatisfy(isCode('limit_exceeded'));
    stub.on('GET /api/v1/entities', () =>
      envelope([
        dbEntity('1', 'mysql://a:3306', { monitored: true }),
        dbEntity('2', 'mysql://b:3306', { monitored: true }),
        dbEntity('3', 'mysql://c:3306'),
      ]),
    );
    const { items } = await listDatabases();
    const map = new Map([['a:3306', { health: 'ok' as const, at: '2026-12-07T09:00:00Z' }]]);
    expect(items.map((db) => withHealth(db, map).health)).toEqual([
      { health: 'ok', at: '2026-12-07T09:00:00Z' },
      'none',
      null,
    ]);
    // Not read: unchanged.
    expect(items.map((db) => withHealth(db, null).health)).toEqual([null, null, null]);
  });

  it('T-UI-158 parses vendors as the server does and splits identity keys', () => {
    expect(['postgres', 'pgsql', 'POSTGRESQL'].map(parseVendor)).toEqual([
      'postgresql',
      'postgresql',
      'postgresql',
    ]);
    expect(parseVendor('mariadb')).toBe('mysql');
    expect(parseVendor('jtds')).toBe('sqlserver');
    expect(parseVendor('mssql')).toBe('sqlserver');
    expect(parseVendor('db2')).toBe('other');
    expect(parseVendor(null)).toBe('other');
    expect(splitIdentity('oracle://h:1521/SVC')).toEqual({
      vendor: 'oracle',
      address: 'h:1521/SVC',
    });
    expect(splitIdentity('no-scheme')).toEqual({ vendor: null, address: 'no-scheme' });
  });
});
