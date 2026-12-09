// SPDX-License-Identifier: Apache-2.0
//
// T-UI-445: the database monitoring readers added by ADR-0011 C-323 on the generated contract:
// the grouping parameter (at most three distinct keys), query groups with their filters and sort,
// the sample explorer (its own 24-hour limit, filters, top list, times as epoch ms), the cluster
// and the events (90-day limit, times as epoch ms), calling services' last deploy time, and an
// explorer answer of the wrong shape as an `invalid_response` error.
// Requirements (test/README.md §5): { type: 'req', description: 'C-323' }
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../test/apiStub';
import {
  callingService,
  clusterAnswer,
  dbmEvent,
  explorerAnswer,
  queryGroup,
} from '../features/databases/testing/dbmC323Fixtures';
import { T0, T0_ISO } from '../features/databases/testing/dbmFixtures';

import {
  DBM_RANGE_MAX,
  getDbmCluster,
  getDbmEvents,
  getDbmQueries,
  getDbmQueryGroups,
  getDbmSampleExplorer,
  getDbmServices,
  groupByParam,
} from './dbm';
import { isApiError } from './errors';
import { untrusted } from './untrusted';

const DB = '/api/v1/databases/42/dbm';
const HOUR = 3_600_000;
const DAY = 24 * HOUR;
let stub: ApiStub;

beforeEach(() => {
  stub = installApiStub();
});

afterEach(() => {
  uninstallApiStub();
});

describe('T-UI-445 database monitoring readers of ADR-0011 C-323', () => {
  it('T-UI-445 grouping: distinct keys, at most three, none means no parameter', async () => {
    expect(groupByParam(['database', 'user', 'database'])).toBe('database,user');
    expect(groupByParam(['a', 'b', 'c', 'd'])).toBe('a,b,c');
    expect(groupByParam([])).toBeNull();
    expect(groupByParam(undefined)).toBeNull();
    stub.on(`GET ${DB}/queries`, () => envelope([]));
    await getDbmQueries('42', { from: T0 - HOUR, to: T0 }, { groupBy: ['user'], database: 'shop' });
    const asked = stub.calls(`GET ${DB}/queries`)[0];
    expect(asked?.query.get('group_by')).toBe('user');
    expect(asked?.query.get('database')).toBe('shop');
    expect(asked?.query.has('user')).toBe(false);
  });

  it('T-UI-445 query groups: keys, sort, per-group top and filters; each group keeps its queries', async () => {
    stub.on(`GET ${DB}/query-groups`, () => envelope([queryGroup()], { truncated: true }));
    const answer = await getDbmQueryGroups(
      '42',
      { from: T0 - HOUR, to: T0 },
      ['database', 'user'],
      { sort: 'calls:desc', perGroup: 3, limit: 10, search: 'orders' },
    );
    const asked = stub.calls(`GET ${DB}/query-groups`)[0];
    expect(asked?.query.get('group_by')).toBe('database,user');
    expect(asked?.query.get('sort')).toBe('calls:desc');
    expect(asked?.query.get('per_group')).toBe('3');
    expect(asked?.query.get('limit')).toBe('10');
    expect(asked?.query.get('search')).toBe('orders');
    expect(asked?.query.get('from')).toBe(new Date(T0 - HOUR).toISOString());
    expect(answer.truncated).toBe(true);
    expect(answer.data[0]?.top.map((q) => q.signature)).toEqual(['1001', '1002']);
    await expect(getDbmQueryGroups('42', { from: T0 - HOUR, to: T0 }, [], {})).rejects.toThrow();
  });

  it('T-UI-445 the sample explorer: newest 24 hours of a longer range, filters and top list, ms times', async () => {
    stub.on(`GET ${DB}/samples`, () => envelope(explorerAnswer()));
    const range = { from: T0 - 3 * DAY, to: T0 };
    const answer = await getDbmSampleExplorer('42', range, {
      wait_group: 'lock',
      user: 'app',
      database: '',
      signature: null,
      top: 'client',
      topBy: 'max_elapsed',
      sort: 'elapsed',
      limit: 50,
    });
    const asked = stub.calls(`GET ${DB}/samples`)[0];
    expect(asked?.query.get('from')).toBe(new Date(T0 - DBM_RANGE_MAX.samples).toISOString());
    expect(asked?.query.get('wait_group')).toBe('lock');
    expect(asked?.query.get('user')).toBe('app');
    expect(asked?.query.has('database')).toBe(false);
    expect(asked?.query.has('signature')).toBe(false);
    expect(asked?.query.get('top')).toBe('client');
    expect(asked?.query.get('top_by')).toBe('max_elapsed');
    expect(asked?.query.get('top_limit')).toBe('10');
    expect(asked?.query.get('sort')).toBe('elapsed');
    expect(asked?.query.get('limit')).toBe('50');
    expect(answer.clamped).toEqual({ from: T0 - DAY, to: T0 });
    expect(answer.data.samples[0]?.ts).toBe(T0);
    expect(answer.data.series.buckets.at(-1)).toBe(T0);
    expect(answer.data.facets.wait_group.map((f) => f.value)).toEqual(['lock', 'cpu']);
  });

  it('T-UI-445 an explorer answer without its facets or series is invalid_response', async () => {
    const broken: Record<string, unknown> = { ...explorerAnswer() };
    delete broken.facets;
    stub.on(`GET ${DB}/samples`, () => envelope(broken));
    const error: unknown = await getDbmSampleExplorer('42', { from: T0 - HOUR, to: T0 }, {}).catch(
      (e: unknown) => e,
    );
    expect(isApiError(error) && error.code).toBe('invalid_response');
  });

  it('T-UI-445 cluster and events: ms times, the events read its newest 90 days', async () => {
    stub.on(`GET ${DB}/cluster`, () => envelope(clusterAnswer('42', '77')));
    const cluster = await getDbmCluster('42');
    expect(cluster.data.members.map((m) => m.role_seen_at)).toEqual([T0, T0]);
    expect(cluster.data.role_changes[0]?.ts).toBe(T0 - 30 * 60_000);
    stub.on(`GET ${DB}/events`, () => envelope([dbmEvent('e-1', 'plan_cost_change')]));
    const range = { from: T0 - 200 * DAY, to: T0 };
    const events = await getDbmEvents('42', range, 'plan_cost_change');
    const asked = stub.calls(`GET ${DB}/events`)[0];
    expect(asked?.query.get('from')).toBe(new Date(T0 - 90 * DAY).toISOString());
    expect(asked?.query.get('type')).toBe('plan_cost_change');
    expect(events.clamped).toEqual({ from: T0 - 90 * DAY, to: T0 });
    expect(events.data[0]?.ts).toBe(T0);
    await getDbmEvents('42', { from: T0 - HOUR, to: T0 }, null);
    expect(stub.calls(`GET ${DB}/events`)[1]?.query.has('type')).toBe(false);
  });

  it('T-UI-445 calling services: the last deploy time in ms, none stays null', async () => {
    stub.on(`GET ${DB}/services`, () =>
      envelope([
        callingService(7, 'shop', {
          last_deploy: { ts: T0_ISO, version: untrusted('1.2'), title: null },
        }),
        callingService(9, null, { last_deploy: null }),
      ]),
    );
    const answer = await getDbmServices('42', { from: T0 - HOUR, to: T0 });
    expect(answer.data.map((s) => s.last_deploy?.ts ?? null)).toEqual([T0, null]);
    expect(answer.data[0]?.requests_per_second).toBe(25.5);
  });
});
