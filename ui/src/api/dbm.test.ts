// SPDX-License-Identifier: Apache-2.0
//
// T-UI-dbm-24: the database monitoring readers on the final contract (ADR-0011 C-306,
// docs/api/openapi.yaml `Dbm*`): the generated client asks the documented paths and parameters
// (ISO date-times, comma lists for the summary and APM links), date-times come back as epoch ms,
// a read whose range is longer than its own limit asks for the newest part and says from when
// (samples and snapshots 24 hours, blocking and waits 15 days, deadlocks 30 days), and an answer of
// the wrong shape is an `invalid_response` error rather than a blank screen.
// Requirements (test/README.md §5): { type: 'req', description: 'C-306' }
import { afterEach, beforeEach, describe, expect, it } from 'vitest';

import { envelope, installApiStub, uninstallApiStub, type ApiStub } from '../../test/apiStub';
import {
  activityAnswer,
  activitySession,
  blockingAnswer,
  deadlockAnswer,
  planAnswer,
  queryDetail,
  snapshotsAnswer,
  summaryRow,
  T0,
  T0_ISO,
} from '../features/databases/testing/dbmFixtures';

import {
  clampRange,
  DBM_RANGE_MAX,
  getDbmActivity,
  getDbmBlocking,
  getDbmDeadlocks,
  getDbmLinks,
  getDbmPlan,
  getDbmQueries,
  getDbmQuery,
  getDbmSnapshots,
  getDbmSummary,
  getDbmWaits,
  getInstallSql,
} from './dbm';
import { isApiError } from './errors';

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

describe('T-UI-dbm-24 database monitoring readers', () => {
  it('T-UI-dbm-24 the summary asks with one comma list and ISO times', async () => {
    stub.on('GET /api/v1/databases/dbm/summary', () =>
      envelope([summaryRow('1'), summaryRow('2')]),
    );
    const answer = await getDbmSummary(['1', '2'], { from: T0 - 15 * 60_000, to: T0 });
    expect(answer.data.map((r) => r.entity_id)).toEqual(['1', '2']);
    const query = stub.calls('GET /api/v1/databases/dbm/summary')[0]?.query;
    expect(query?.getAll('entity_ids')).toEqual(['1,2']);
    expect(query?.get('from')).toBe(new Date(T0 - 15 * 60_000).toISOString());
    expect(query?.get('to')).toBe(T0_ISO);
    expect(answer.clamped).toBeNull();
  });

  it('T-UI-dbm-24 APM links ask with one comma list', async () => {
    stub.on('GET /api/v1/apps/7/sql/dbm-links', () =>
      envelope([{ sql_id: '21', entity_id: '42', signature: '1001' }]),
    );
    const answer = await getDbmLinks(7, ['21', '22']);
    expect(answer.data).toHaveLength(1);
    expect(stub.calls('GET /api/v1/apps/7/sql/dbm-links')[0]?.query.getAll('sql_ids')).toEqual([
      '21,22',
    ]);
  });

  it('T-UI-dbm-24 date-times become epoch ms; the query list is cut at 200 and sorted as asked', async () => {
    stub.on(`GET ${DB}/queries`, () => envelope([], { truncated: true }));
    stub.on(`GET ${DB}/queries/1001`, () => envelope(queryDetail('1001', 'SELECT 1')));
    const list = await getDbmQueries('42', { from: T0 - HOUR, to: T0 }, { sort: 'calls:desc' });
    expect(list.truncated).toBe(true);
    const query = stub.calls(`GET ${DB}/queries`)[0]?.query;
    expect(query?.get('limit')).toBe('200');
    expect(query?.get('sort')).toBe('calls:desc');
    const detail = await getDbmQuery('42', '1001', { from: T0 - HOUR, to: T0 });
    expect(detail.data.buckets[3]).toBe(T0);
    expect(detail.data.last_seen).toBe(T0 - 60_000);
    expect(detail.data.plans[0]?.first_seen).toBe(T0 - 60 * 60_000);
    expect(detail.data.series.avg_ms).toEqual([20, 25, 35, 40]);
  });

  it('T-UI-dbm-24 the activity snapshot: `at` as ISO, sessions and snapshot time in ms', async () => {
    stub.on(`GET ${DB}/activity`, () => envelope(activityAnswer([activitySession('7')])));
    const now = await getDbmActivity('42', null);
    expect(stub.calls(`GET ${DB}/activity`)[0]?.query.has('at')).toBe(false);
    expect(now.data.snapshot?.ts).toBe(T0);
    expect(now.data.sessions[0]?.ts).toBe(T0);
    await getDbmActivity('42', T0 - 30_000);
    expect(stub.calls(`GET ${DB}/activity`)[1]?.query.get('at')).toBe(
      new Date(T0 - 30_000).toISOString(),
    );
  });

  it('T-UI-dbm-24 a range longer than the read allows reads its newest part and says from when', async () => {
    expect(clampRange({ from: 0, to: 10 }, 20)).toEqual({ from: 0, to: 10 });
    expect(clampRange({ from: 0, to: 30 }, 20)).toEqual({ from: 10, to: 30 });
    const month = { from: T0 - 30 * DAY, to: T0 };
    stub.on(`GET ${DB}/blocking`, () => envelope(blockingAnswer()));
    stub.on(`GET ${DB}/waits`, () =>
      envelope({ buckets: [], step_seconds: 3600, groups: [], events: [], queries: [] }),
    );
    stub.on(`GET ${DB}/deadlocks`, () => envelope([deadlockAnswer('dl-1')]));
    stub.on(`GET ${DB}/activity/snapshots`, () => envelope(snapshotsAnswer([T0 - 60_000])));
    const span = (route: string): number => {
      const query = stub.calls(route)[0]?.query;
      return Date.parse(query?.get('to') ?? '') - Date.parse(query?.get('from') ?? '');
    };
    const blocking = await getDbmBlocking('42', month);
    expect(span(`GET ${DB}/blocking`)).toBe(DBM_RANGE_MAX.blocking);
    expect(blocking.clamped).toEqual({ from: T0 - 15 * DAY, to: T0 });
    expect(blocking.data.root_blockers[0]?.first_seen).toBe(T0 - 10 * 60_000);
    const waits = await getDbmWaits('42', month);
    expect(span(`GET ${DB}/waits`)).toBe(DBM_RANGE_MAX.waits);
    expect(waits.clamped).not.toBeNull();
    // Deadlocks keep 30 days: the month fits.
    const deadlocks = await getDbmDeadlocks('42', month);
    expect(span(`GET ${DB}/deadlocks`)).toBe(30 * DAY);
    expect(deadlocks.clamped).toBeNull();
    expect(deadlocks.data[0]?.ts).toBe(T0 - 5 * 60_000);
    const snapshots = await getDbmSnapshots('42', { from: T0 - 7 * DAY, to: T0 });
    expect(span(`GET ${DB}/activity/snapshots`)).toBe(DBM_RANGE_MAX.snapshots);
    expect(snapshots.data[0]?.ts).toBe(T0 - 60_000);
    expect(snapshots.clamped).toEqual({ from: T0 - DAY, to: T0 });
  });

  it("T-UI-dbm-24 install SQL asks with the reader's version form; plans carry their node rows", async () => {
    stub.on('GET /api/v1/admin/integrations/install-sql', () =>
      envelope({ vendor: 'sqlserver', variant: 'self_hosted', steps: [], notes: [] }),
    );
    await getInstallSql({ vendor: 'sqlserver', variant: 'self_hosted', version: '16' });
    const query = stub.calls('GET /api/v1/admin/integrations/install-sql')[0]?.query;
    expect(query?.get('version')).toBe('16');
    expect(query?.get('variant')).toBe('self_hosted');
    stub.on(`GET ${DB}/plans/501`, () => envelope(planAnswer('501', '1001')));
    const plan = await getDbmPlan('42', '501', '1001');
    expect(plan.data.nodes).toHaveLength(1);
    expect(plan.data.last_seen).toBe(T0 - 60_000);
    expect(stub.calls(`GET ${DB}/plans/501`)[0]?.query.get('signature')).toBe('1001');
  });

  it('T-UI-dbm-24 an answer of the wrong shape is invalid_response', async () => {
    stub.on(`GET ${DB}/queries`, () => envelope({ not: 'a list' }));
    stub.on(`GET ${DB}/blocking`, () => envelope({ buckets: [] }));
    stub.on(`GET ${DB}/plans/501`, () => envelope({ plan: 'x' }));
    const range = { from: T0 - HOUR, to: T0 };
    for (const read of [
      () => getDbmQueries('42', range, {}),
      () => getDbmBlocking('42', range),
      () => getDbmPlan('42', '501', '1001'),
    ]) {
      const error: unknown = await read().then(
        () => null,
        (e: unknown) => e,
      );
      expect(isApiError(error) && error.kind).toBe('invalid_response');
    }
  });
});
