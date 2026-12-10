// SPDX-License-Identifier: Apache-2.0
//
// T-UI-490 to T-UI-498 and T-UI-504 (part): the rules of the Database Monitoring area screens
// (docs/26 chapter 2, ADR-0011 C-326) as pure functions: the old database tab links, the live
// sessions' buckets and snapshot ages, the plan change verdict, the default order of the list,
// the previous-period line, the alert strip, the load sparkline, the scope parameters, the
// queries screen's sort, group and row target, the samples view's filters and facet links, and
// the overview line of the databases.

import { describe, expect, it } from 'vitest';

import type {
  DbmAlertBand,
  DbmFleetStatus,
  DbmLiveDatabase,
  DbmPlanChange,
} from '../../../api/dbmFleet';
import { untrusted } from '../../../api/untrusted';
import { SCREENS } from '../../../routes/screens';
import { DatabaseQ, DatabasesQ, DatabasesQueriesQ, parseUrl } from '../../../state/urlState';
import { databaseLineHref, databaseLineTone } from '../../overview/DatabaseStatusLine';
import { listDefaultOrder, type OrderedRow } from '../dbm/listSummary';
import { planChangeVerdict } from '../dbm/PlanChangeList';
import { summaryRow } from '../testing/dbmFixtures';

import { bandSpan } from './AlertStrip';
import { areaScopeOf, tagParam } from './areaScope';
import { fleetGroupOf, fleetSortOf, rowTarget } from './DatabasesQueriesPage';
import { facetPatch, fleetSampleFilter, FLEET_SAMPLE_ROWS } from './FleetSamplesView';
import { bucketBounds, bucketWidths, liveTotals, snapshotState } from './liveModel';
import { sparklinePath } from './LoadSparkline';
import { alignPrevious, previousRange, totalOf } from './previousPeriod';

const MIN = 60_000;

function liveDb(overrides: Partial<DbmLiveDatabase> = {}): DbmLiveDatabase {
  return {
    entity_id: '1',
    name: untrusted('orders-db'),
    engine: 'postgresql',
    snapshot_at: 1_000_000,
    gap_seconds: 5,
    sessions: 10,
    active: 4,
    buckets: [1, 1, 0, 2],
    lock_waits: 1,
    longest_running_seconds: 45,
    longest_wait_seconds: 12,
    idle_in_transaction: 0,
    idle_in_transaction_seconds: null,
    truncated: false,
    ...overrides,
  };
}

function fleetStatus(statuses: Partial<DbmFleetStatus['statuses']>): DbmFleetStatus {
  const partial: Partial<DbmFleetStatus> = {
    monitored: 5,
    statuses: { critical: 0, warning: 0, ok: 0, collection_failed: 0, ...statuses },
    unmonitored: 0,
    truncated: false,
  };
  return partial as DbmFleetStatus;
}

describe('T-UI-490 old database tab links open the tab that replaced them (docs/26 §2.2)', () => {
  it('T-UI-490 activity, blocking, deadlocks and plans', () => {
    expect(parseUrl(DatabaseQ, '?tab=activity').state.tab).toBe('sessions');
    const blocking = parseUrl(DatabaseQ, '?tab=blocking').state;
    expect([blocking.tab, blocking.view]).toEqual(['sessions', 'history']);
    const deadlocks = parseUrl(DatabaseQ, '?tab=deadlocks').state;
    expect([deadlocks.tab, deadlocks.view, deadlocks.focus]).toEqual([
      'sessions',
      'history',
      'deadlocks',
    ]);
    expect(parseUrl(DatabaseQ, '?tab=plans').state.tab).toBe('plan-changes');
    // The canonical URL is written with the new names.
    expect(parseUrl(DatabaseQ, '?tab=blocking').canonical).toContain('tab=sessions');
    expect(parseUrl(DatabaseQ, '?tab=queries').state.tab).toBe('queries');
    expect(parseUrl(DatabaseQ, '?cmp=week').state.cmp).toBe('week');
    expect(parseUrl(DatabaseQ, '?cmp=month').state.cmp).toBe('none');
  });
});

describe('T-UI-491 live sessions: buckets, snapshot age and totals (docs/26 §2.1.2)', () => {
  it('T-UI-491 bucket bounds, widths, snapshot states and the header totals', () => {
    expect(bucketBounds([500, 1500, 3000])).toEqual([0.5, 1.5, 3]);
    expect(bucketBounds([])).toEqual([1, 3, 8]);
    expect(bucketWidths([1, 1, 0, 2], 4)).toEqual([25, 25, 0, 50]);
    expect(bucketWidths([1, 1, 0, 2], 0)).toEqual([0, 0, 0, 0]);
    expect(snapshotState(liveDb({ gap_seconds: 5 }))).toBe('current');
    expect(snapshotState(liveDb({ gap_seconds: 30 }))).toBe('late');
    expect(snapshotState(liveDb({ gap_seconds: 61 }))).toBe('none');
    expect(snapshotState(liveDb({ snapshot_at: null, gap_seconds: null }))).toBe('none');
    const totals = liveTotals([
      liveDb(),
      liveDb({ entity_id: '2', active: 2, lock_waits: 0, buckets: [2, 0, 0, 0] }),
      liveDb({ entity_id: '3', snapshot_at: null, gap_seconds: null, active: 9 }),
    ]);
    expect(totals).toEqual({ withSnapshot: 2, active: 6, lockWaits: 1, slowest: 2 });
  });
});

describe('T-UI-492 plan change verdict (docs/26 §2.2)', () => {
  const change = (ratio: number | null): DbmPlanChange =>
    ({ latency_ratio: ratio }) as Partial<DbmPlanChange> as DbmPlanChange;
  it('T-UI-492 1.5 times slower is worse, 1.5 times faster better, else the same', () => {
    expect(planChangeVerdict(change(1.5))).toBe('worse');
    expect(planChangeVerdict(change(3))).toBe('worse');
    expect(planChangeVerdict(change(1 / 1.5))).toBe('better');
    expect(planChangeVerdict(change(1.2))).toBe('same');
    expect(planChangeVerdict(change(null))).toBeNull();
  });
});

describe('T-UI-493 default order of the database list (docs/26 §2.1.1)', () => {
  const row = (name: string, monitoring: string, summary?: OrderedRow['summary']): OrderedRow => ({
    name,
    monitoring,
    summary,
  });
  it('T-UI-493 critical, warning, collection failed, ok, no summary, unmonitored; then load and name', () => {
    const rows = [
      row('z-unmonitored', 'unmonitored'),
      row(
        'ok-light',
        'monitored',
        summaryRow('1', { status: 'ok', load_by_wait_group: { cpu: 1 } }),
      ),
      row('pending', 'monitored'),
      row(
        'ok-heavy',
        'monitored',
        summaryRow('2', { status: 'ok', load_by_wait_group: { cpu: 5 } }),
      ),
      row('failed', 'monitored', summaryRow('3', { status: 'collection_failed' })),
      row('warn', 'monitored', summaryRow('4', { status: 'warning' })),
      row('crit-b', 'monitored', summaryRow('5', { status: 'critical', load_by_wait_group: {} })),
      row('crit-a', 'monitored', summaryRow('6', { status: 'critical', load_by_wait_group: {} })),
    ];
    expect([...rows].sort(listDefaultOrder).map((r) => r.name)).toEqual([
      'crit-a',
      'crit-b',
      'warn',
      'failed',
      'ok-heavy',
      'ok-light',
      'pending',
      'z-unmonitored',
    ]);
  });
});

describe('T-UI-494 previous-period line (docs/26 §2.3)', () => {
  it('T-UI-494 the earlier range, nearest-bucket alignment within half a step and stacked totals', () => {
    const range = { from: 10 * MIN, to: 20 * MIN };
    expect(previousRange(range, 'none')).toBeNull();
    expect(previousRange(range, 'day')).toEqual({
      from: 10 * MIN - 86_400_000,
      to: 20 * MIN - 86_400_000,
    });
    expect(previousRange(range, 'week')?.from).toBe(10 * MIN - 7 * 86_400_000);
    const ts = [0, MIN, 2 * MIN, 3 * MIN];
    const offset = 86_400_000;
    // The earlier points 10 s off their buckets; the third is missing and the fourth is null.
    const previousTs = [-offset + 10_000, -offset + MIN + 10_000, -offset + 3 * MIN - 5_000];
    expect(alignPrevious(ts, previousTs, [1, 2, null], offset)).toEqual([1, 2, null, null]);
    // A point more than half a step away is not used.
    expect(alignPrevious([0, MIN], [-offset + 40_000], [7], offset)).toEqual([null, 7]);
    expect(alignPrevious([], [1], [1], 0)).toEqual([]);
    expect(
      totalOf(3, [
        [1, null, null],
        [2, 3, undefined],
      ]),
    ).toEqual([3, 3, null]);
  });
});

describe('T-UI-495 alert strip spans (docs/26 §2.1.1, §2.2)', () => {
  const band = (from: number, to: number | null): DbmAlertBand => ({
    from,
    to,
    severity: 'critical',
    rule_id: 'r',
  });
  const range = { from: 0, to: 100 * MIN };
  it('T-UI-495 a band is cut to the range; an open band ends now; outside is null', () => {
    expect(bandSpan(band(10 * MIN, 20 * MIN), range, 100 * MIN)).toEqual({ left: 10, width: 10 });
    expect(bandSpan(band(-5 * MIN, 5 * MIN), range, 100 * MIN)).toEqual({ left: 0, width: 5 });
    expect(bandSpan(band(90 * MIN, null), range, 95 * MIN)).toEqual({ left: 90, width: 5 });
    expect(bandSpan(band(90 * MIN, null), range, 200 * MIN)).toEqual({ left: 90, width: 10 });
    expect(bandSpan(band(110 * MIN, 120 * MIN), range, 200 * MIN)).toBeNull();
    expect(bandSpan(band(10, 20), { from: 5, to: 5 }, 30)).toBeNull();
  });
});

describe('T-UI-496 load sparkline of the list (docs/26 §2.1.1)', () => {
  it('T-UI-496 a missing point breaks the line; values are scaled to the column maximum', () => {
    expect(sparklinePath([], 1)).toBe('');
    expect(sparklinePath([1, 2], 0)).toBe('');
    const path = sparklinePath([0, 2, null, 4], 4);
    expect(path.split('M')).toHaveLength(3);
    expect(path.startsWith('M0.0 19.0 L')).toBe(true);
    // The highest value sits at the top (y = 1), above the scale's maximum it is clamped.
    expect(sparklinePath([8], 4)).toBe('M0.0 1.0');
  });
});

describe('T-UI-497 scope of the area screens (docs/26 §2.1 "공통 범위 필터")', () => {
  it('T-UI-497 engine, tag, team, calling application, cluster and database as API parameters', () => {
    expect(tagParam('tier=gold')).toBe('tier:gold');
    expect(tagParam('nogap')).toBeNull();
    expect(tagParam(undefined)).toBeNull();
    expect(areaScopeOf({ vendor: 'all' }, undefined)).toEqual({});
    expect(
      areaScopeOf(
        {
          vendor: 'mysql',
          tag: untrusted('tier=gold'),
          caller: '7',
          cluster: '11',
          db: '12',
        },
        'mine',
      ),
    ).toEqual({
      engine: ['mysql'],
      tag: ['tier:gold'],
      team: 'mine',
      caller: 7,
      cluster: '11',
      db: ['12'],
    });
    const list = parseUrl(DatabasesQ, '?status=critical').state;
    expect(list.status).toBe('critical');
    expect(parseUrl(DatabasesQ, '?status=burning').state.status).toBe('all');
  });
});

describe('T-UI-498 queries and samples screens: sort, groups, row target, filters (docs/26 §2.1.3)', () => {
  it('T-UI-498 sort and group keys of the URL', () => {
    expect(fleetSortOf(undefined)).toEqual({ key: 'total_time_ms', desc: true });
    expect(fleetSortOf('calls:asc')).toEqual({ key: 'calls', desc: false });
    expect(fleetSortOf('nonsense:asc')).toEqual({ key: 'total_time_ms', desc: false });
    expect(fleetGroupOf('engine,db,engine,table,user,database')).toEqual(['engine', 'db', 'user']);
    expect(fleetGroupOf(undefined)).toEqual([]);
  });

  it('T-UI-498 a row opens its database when it ran on one; the other-queries row opens none', () => {
    const base = {
      signature: 'abc',
      other: false,
      text: null,
      text_truncated: false,
      entity_id: null,
      entity_name: null,
      engine: 'postgresql',
      database: null,
      user: null,
      databases: 2,
      first_entity_id: '5',
      calls: 1,
      calls_per_second: null,
      total_time_ms: 1,
      avg_ms: 1,
      rows: 1,
      errors: null,
      share: null,
    } as const;
    expect(rowTarget(base)).toBeNull();
    expect(rowTarget({ ...base, databases: 1 })).toBe('5');
    expect(rowTarget({ ...base, entity_id: '9' })).toBe('9');
    expect(rowTarget({ ...base, other: true, databases: 1 })).toBeNull();
  });

  it('T-UI-498 the samples filter of the URL and the facet links', () => {
    const state = parseUrl(
      DatabasesQueriesQ,
      '?wait=lock&sstate=active&user=app&appname=shop&client=10.0.0.1&ssort=elapsed&sig=00000000000000ff',
    ).state;
    expect(fleetSampleFilter(state)).toEqual({
      wait_group: 'lock',
      state: 'active',
      user: 'app',
      application: 'shop',
      client: '10.0.0.1',
      signature: '00000000000000ff',
      sort: 'elapsed',
      limit: FLEET_SAMPLE_ROWS,
    });
    const plain = parseUrl(DatabasesQueriesQ, '').state;
    expect(fleetSampleFilter(plain)).toEqual({ sort: 'ts', limit: FLEET_SAMPLE_ROWS });
    expect(facetPatch('db', '42')).toEqual({ db: '42' });
    expect(facetPatch('wait_group', 'io')).toEqual({ wait: 'io' });
    expect(facetPatch('state', 'idle')).toEqual({ sstate: 'idle' });
    expect(String(facetPatch('client', '10.0.0.2').client)).toBe('10.0.0.2');
  });
});

describe('T-UI-504 the databases in the overview and the menu (docs/26 §2.1, §2.4)', () => {
  it('T-UI-504 the line takes the worst status and links the overview filtered to it', () => {
    expect(databaseLineTone(fleetStatus({ critical: 1, warning: 2 }))).toBe('critical');
    expect(databaseLineHref(fleetStatus({ critical: 1, warning: 2 }))).toBe(
      '/databases?status=critical',
    );
    expect(databaseLineTone(fleetStatus({ collection_failed: 1 }))).toBe('warn');
    expect(databaseLineHref(fleetStatus({ collection_failed: 1 }))).toBe(
      '/databases?status=collection_failed',
    );
    expect(databaseLineHref(fleetStatus({ warning: 1 }))).toBe('/databases?status=warning');
    expect(databaseLineTone(fleetStatus({ ok: 5 }))).toBe('ok');
    expect(databaseLineHref(fleetStatus({ ok: 5 }))).toBe('/databases');
  });

  it('T-UI-504 the area menu lists overview, live sessions and queries first', () => {
    const menu = SCREENS.filter((s) => s.area === 'databases' && s.menu).map((s) => s.id);
    expect(menu.slice(0, 3)).toEqual(['databases', 'databases-live', 'databases-queries']);
  });
});
