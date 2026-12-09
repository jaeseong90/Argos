// SPDX-License-Identifier: Apache-2.0
//
// T-UI-430 to T-UI-434: the pure parts of the database screens' ADR-0011 C-323 additions. The list
// nests each cluster's loaded members under it in the table's sort (a member whose cluster is not
// loaded stays a row of its own); role summaries, member order and the recent failover; the
// deadlock graph's layout (one arrow per wait and hold, the cycle found); the recommendations'
// sequential-scan evidence (lists of names as text, a 0..1 share as a percent, query signatures as
// links) and a kind filter that keeps kinds the screen does not know; the query grouping keys from
// the URL, the events of a type and whether a sample filter is set.
// Requirements (test/README.md §5): { type: 'req', description: 'C-323' }
import { describe, expect, it } from 'vitest';

import type { DbmEvent } from '../../../api/dbm';
import { untrusted } from '../../../api/untrusted';
import { compareCellValues } from '../../../components/DataTable';
import { deadlockGraph, dbmEvent } from '../testing/dbmC323Fixtures';
import { T0 } from '../testing/dbmFixtures';

import {
  nestClusters,
  recentRoleChange,
  roleCounts,
  sortMembers,
  valueComparator,
  type ClusterAware,
} from './clusters';
import { cycleProcesses, layoutDeadlock } from './deadlockGraph';
import { eventsOfType } from './EventsTab';
import { groupKeysOf } from './QueryGroups';
import { presentKinds, recommendationDetails, recommendationSource } from './recommendations';
import { hasSampleFilter } from './SamplesTab';

interface Row extends ClusterAware {
  readonly name: string;
  readonly load: number | null;
}

function row(id: string, name: string, load: number | null, extra: Partial<Row> = {}): Row {
  return { id, name, load, memberOf: [], memberCount: 0, ...extra };
}

const ROWS: Row[] = [
  row('c1', 'aurora-orders', null, { memberCount: 2 }),
  row('m1', 'orders-1', 3, { memberOf: [{ id: 'c1' }] }),
  row('m2', 'orders-2', 7, { memberOf: [{ id: 'c1' }] }),
  row('m3', 'billing-1', 5, { memberOf: [{ id: 'c-not-loaded' }] }),
  row('p1', 'pg-reports', 1),
];

function eventOf(e: ReturnType<typeof dbmEvent>): DbmEvent {
  return { ...e, ts: Date.parse(e.ts) };
}

describe('T-UI-430 the database list nests cluster members', () => {
  it('T-UI-430 closed clusters list their loaded members but show only the cluster', () => {
    const rows = nestClusters(ROWS, new Set());
    expect(rows.map((r) => r.id)).toEqual(['c1', 'm3', 'p1']);
    expect(rows[0]?.listMembers).toEqual(['m1', 'm2']);
    expect(rows.every((r) => r.listDepth === 0)).toBe(true);
  });

  it('T-UI-430 an open cluster has its members right under it; a member of an unloaded cluster stays on top', () => {
    const rows = nestClusters(ROWS, new Set(['c1']));
    expect(rows.map((r) => [r.id, r.listDepth, r.listParent])).toEqual([
      ['c1', 0, null],
      ['m1', 1, 'c1'],
      ['m2', 1, 'c1'],
      ['m3', 0, null],
      ['p1', 0, null],
    ]);
  });

  it('T-UI-430 the sort orders the top rows and, apart, each cluster’s members; missing values last', () => {
    const byLoadDesc = valueComparator<Row>((r) => r.load, true, compareCellValues);
    const rows = nestClusters(ROWS, new Set(['c1']), byLoadDesc);
    expect(rows.map((r) => r.id)).toEqual(['m3', 'p1', 'c1', 'm2', 'm1']);
    const byLoadAsc = valueComparator<Row>((r) => r.load, false, compareCellValues);
    expect(nestClusters(ROWS, new Set(['c1']), byLoadAsc).map((r) => r.id)).toEqual([
      'p1',
      'm3',
      'c1',
      'm1',
      'm2',
    ]);
  });
});

describe('T-UI-431 roles and failovers', () => {
  it('T-UI-431 role counts put the writer side first; unknown roles are not counted', () => {
    expect(roleCounts(['reader', 'writer', 'reader', null, undefined])).toEqual([
      ['writer', 1],
      ['reader', 2],
    ]);
    expect(roleCounts([null])).toEqual([]);
  });

  it('T-UI-431 members: writers first, then by name', () => {
    const member = (name: string, role: 'writer' | 'reader' | null) => ({
      entity_id: name,
      name: untrusted(name),
      replication_role: role,
      role_changed_at: null,
      role_seen_at: null,
    });
    expect(
      sortMembers([
        member('b', 'reader'),
        member('c', null),
        member('a', 'reader'),
        member('z', 'writer'),
      ]).map((m) => m.name),
    ).toEqual(['z', 'a', 'b', 'c']);
  });

  it('T-UI-431 the recent role change: newest within a day, of the instance or its whole cluster', () => {
    const changes = [
      eventOf(
        dbmEvent('a', 'role_change', {
          entity_id: '1',
          ts: new Date(T0 - 3_600_000).toISOString(),
        }),
      ),
      eventOf(
        dbmEvent('b', 'role_change', { entity_id: '2', ts: new Date(T0 - 60_000).toISOString() }),
      ),
      eventOf(
        dbmEvent('c', 'plan_cost_change', { entity_id: '1', ts: new Date(T0).toISOString() }),
      ),
      eventOf(
        dbmEvent('d', 'role_change', {
          entity_id: '1',
          ts: new Date(T0 - 2 * 86_400_000).toISOString(),
        }),
      ),
    ];
    expect(recentRoleChange(changes, '1', T0, false)?.id).toBe('a');
    expect(recentRoleChange(changes, '1', T0, true)?.id).toBe('b');
    expect(recentRoleChange(changes, '3', T0, false)).toBeNull();
  });
});

describe('T-UI-432 deadlock graph layout', () => {
  it('T-UI-432 processes left, resources right, one wait and one hold arrow per pair', () => {
    const graph = deadlockGraph();
    const layout = layoutDeadlock(graph);
    expect(layout.processes.map((p) => p.id)).toEqual(['processA', 'processB']);
    expect(layout.resources.map((r) => r.id)).toEqual(['keyA', 'keyB']);
    expect(layout.processes.every((p) => p.x < (layout.resources[0]?.x ?? 0))).toBe(true);
    // The edges and the resources' own owner and waiter lists name the same pairs: drawn once.
    expect(layout.edges.map((e) => `${e.kind}:${e.from}>${e.to}:${e.mode ?? ''}`)).toEqual([
      'waits:processA>keyA:U',
      'holds:keyA>processB:X',
      'waits:processB>keyB:U',
      'holds:keyB>processA:X',
    ]);
    expect(layout.width).toBeGreaterThan(0);
    expect(layout.height).toBeGreaterThan(0);
  });

  it('T-UI-432 the cycle: both processes; an arrow to an unknown node is not drawn', () => {
    const graph = deadlockGraph();
    expect([...cycleProcesses(graph)].sort()).toEqual(['processA', 'processB']);
    const open = deadlockGraph({
      edges: [
        {
          waiter: untrusted('processA'),
          resource: untrusted('keyA'),
          owner: untrusted('processB'),
          waiter_mode: null,
          owner_mode: null,
        },
        {
          waiter: untrusted('processA'),
          resource: untrusted('nowhere'),
          owner: untrusted('processB'),
          waiter_mode: null,
          owner_mode: null,
        },
      ],
      resources: [],
    });
    expect(cycleProcesses(open).size).toBe(0);
    expect(layoutDeadlock(open).edges).toEqual([]);
  });
});

describe('T-UI-433 recommendation evidence', () => {
  it('T-UI-433 sequential-scan missing index: column lists as text, the share as a percent, queries as signatures', () => {
    const detail = {
      source: 'seq_scan',
      equality_columns: ['customer', 'state'],
      inequality_columns: [],
      live_rows: 2_400_000,
      seq_scans: 1800,
      seq_rows_read: 4.3e9,
      index_scans: 12,
      seq_scan_share: 0.993,
      size_bytes: 512 * 1024 * 1024,
      queries: ['1001', 'not-a-signature', '00000000deadbeef'],
    };
    const details = recommendationDetails(detail);
    const byKey = new Map(details.map((d) => [d.key, d]));
    expect(byKey.get('equality_columns')).toEqual({
      key: 'equality_columns',
      kind: 'text',
      value: 'customer, state',
    });
    expect(byKey.has('inequality_columns')).toBe(false);
    expect(byKey.get('seq_scan_share')).toEqual({
      key: 'seq_scan_share',
      kind: 'share',
      value: 0.993,
    });
    expect(byKey.get('live_rows')?.kind).toBe('count');
    expect(byKey.get('size_bytes')?.kind).toBe('bytes');
    expect(byKey.get('queries')).toEqual({
      key: 'queries',
      kind: 'queries',
      value: ['1001', '00000000deadbeef'],
    });
    expect(recommendationSource(detail)).toBe('seq_scan');
    expect(recommendationSource({})).toBeNull();
  });

  it('T-UI-433 the kind filter: known kinds in order, then kinds the screen does not know', () => {
    expect(
      presentKinds([
        { kind: 'future_kind' },
        { kind: 'missing_index' },
        { kind: 'long_running' },
        { kind: 'disk_queue_depth' },
        { kind: 'low_storage' },
        { kind: 'missing_index' },
      ]),
    ).toEqual(['long_running', 'low_storage', 'disk_queue_depth', 'missing_index', 'future_kind']);
  });
});

describe('T-UI-434 query grouping keys, event types and sample filters', () => {
  it('T-UI-434 the URL grouping: known keys once each, in order', () => {
    expect(groupKeysOf('database,user')).toEqual(['database', 'user']);
    expect(groupKeysOf('user,user,database')).toEqual(['user', 'database']);
    expect(groupKeysOf('host,database')).toEqual(['database']);
    expect(groupKeysOf('')).toEqual([]);
    expect(groupKeysOf(null)).toEqual([]);
  });

  it('T-UI-434 events of a type, newest first; all keeps unknown types', () => {
    const events = [
      eventOf(dbmEvent('1', 'role_change', { ts: new Date(T0 - 2000).toISOString() })),
      eventOf(dbmEvent('2', 'plan_cost_change', { ts: new Date(T0).toISOString() })),
      { ...eventOf(dbmEvent('3', 'role_change')), type: 'maintenance', ts: T0 - 1000 },
    ];
    expect(eventsOfType(events, 'all').map((e) => e.id)).toEqual(['2', '3', '1']);
    expect(eventsOfType(events, 'role_change').map((e) => e.id)).toEqual(['1']);
    expect(eventsOfType(events, 'aws_event')).toEqual([]);
  });

  it('T-UI-434 a sample filter is set when any dimension has a value', () => {
    expect(hasSampleFilter({})).toBe(false);
    expect(hasSampleFilter({ user: '', wait_group: null })).toBe(false);
    expect(hasSampleFilter({ client: '10.0.0.5' })).toBe(true);
  });
});
