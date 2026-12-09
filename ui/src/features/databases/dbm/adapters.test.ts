// SPDX-License-Identifier: Apache-2.0
//
// T-UI-dbm-24, T-UI-dbm-25, T-UI-dbm-27 (ADR-0011 C-306): the adapters from the final contract
// to the screens' models. Sessions: an empty collected string is "not reported" (the dash), the
// wait group `none` is no wait (on CPU when active), an Oracle `sid,serial` id stays one id, the
// application matched by name links to APM. Recommendations: most severe first, then by kind,
// evidence by key in a fixed order with names as text. Plans: the server's node rows make the tree
// when the engine document does not read (orphans and parent cycles kept, no row lost).
// Requirements (test/README.md §5): { type: 'req', description: 'C-306' }
import { describe, expect, it } from 'vitest';

import { untrusted } from '../../../api/untrusted';
import { SAMPLE_ID_PATTERN } from '../../../state/urlState';
import {
  activitySession,
  installSqlAnswer,
  planAnswer,
  queryRow,
  recommendation,
  T0,
} from '../testing/dbmFixtures';

import { installScriptOf, planViewOf, queryRowsOf, sessionsOf, sessionWaitGroup } from './adapters';
import { planFromNodes, type PlanNodeRow } from './planTree';
import { recommendationDetails, sortRecommendations } from './recommendations';
import { countSessions } from './sessions';

function sample(id: string, overrides: Parameters<typeof activitySession>[1] = {}) {
  return { ...activitySession(id, overrides), ts: T0 };
}

describe('T-UI-dbm-24 sessions and statements from the contract', () => {
  it('T-UI-dbm-24 empty strings are not reported; `none` is no wait group; an active one is on CPU', () => {
    const [idle, active, waiting] = sessionsOf(
      [
        sample('1', {
          state: 'idle',
          wait_group: 'none',
          user: untrusted(''),
          application: untrusted(''),
          client_addr: untrusted(''),
          matched_app: null,
        }),
        sample('2', { wait_group: 'none' }),
        sample('3', {
          wait_group: 'lock',
          wait_event: untrusted('Lock:tuple'),
          blocked_by: [untrusted('2'), untrusted('')],
        }),
      ],
      T0,
    );
    expect(idle?.user).toBeNull();
    expect(idle?.application).toBeNull();
    expect(idle?.client).toBeNull();
    expect(idle?.waitGroup).toBeNull();
    expect(idle?.app).toBeNull();
    expect(active?.waitGroup).toBeNull();
    expect(active?.waitEvent).toBeNull();
    expect(active?.app).toEqual({ appId: 7, appName: 'shop' });
    expect(waiting?.waitGroup).toBe('lock');
    expect(waiting?.blockedBy).toEqual(['2']);
    expect(waiting?.statementStart).toBe(T0 - 1500);
    // The active session without a wait counts as CPU.
    const counts = countSessions([idle, active, waiting].filter((s) => s !== undefined));
    expect(counts.byWaitGroup.cpu).toBe(1);
    expect(sessionWaitGroup('none')).toBeNull();
    expect(sessionWaitGroup('commit_log')).toBe('commit_log');
  });

  it('T-UI-dbm-24 an Oracle session id (sid,serial) is one sample id', () => {
    const [oracle] = sessionsOf([sample('123,4567')], T0);
    expect(oracle?.id).toBe('123,4567');
    expect(SAMPLE_ID_PATTERN.test('123,4567')).toBe(true);
    expect(SAMPLE_ID_PATTERN.test('123 4567')).toBe(false);
  });

  it('T-UI-dbm-24 query rows: empty database or user is not reported; MySQL counters are kept', () => {
    const [row] = queryRowsOf([
      queryRow('1001', 'SELECT 1', {
        database: untrusted(''),
        user: null,
        columns: { ROWS_EXAMINED: 9000, no_good_index_used: 3, unknown_counter: 1 },
      }),
    ]);
    expect(row?.database).toBeNull();
    expect(row?.user).toBeNull();
    expect(row?.engine).toEqual({ rows_examined: 9000, no_good_index_used: 3 });
  });

  it('T-UI-dbm-24 the setup script: every server-written part is text', () => {
    const script = installScriptOf(installSqlAnswer());
    expect(script.steps).toHaveLength(2);
    expect(script.steps[0]?.database).toBeNull();
    expect(script.steps[1]?.database).toBe('orders');
    expect(script.steps[0]?.connectAs).toBe('superuser');
    expect(script.notes[0]).toContain('shared_preload_libraries');
  });
});

describe('T-UI-dbm-25 recommendations', () => {
  it('T-UI-dbm-25 most severe first, then the kind order, then as answered', () => {
    const sorted = sortRecommendations([
      recommendation('unused_index', { severity: 'info' }),
      recommendation('missing_index', { severity: 'warning' }),
      recommendation('long_running', { severity: 'warning' }),
      recommendation('query_regression', { severity: 'critical' }),
      recommendation('high_impact_blocker', { severity: 'warning' }),
    ]);
    expect(sorted.map((r) => r.kind)).toEqual([
      'query_regression',
      'high_impact_blocker',
      'long_running',
      'missing_index',
      'unused_index',
    ]);
  });

  it('T-UI-dbm-25 evidence by key: numbers by their kind, names as text, empty values dropped', () => {
    const details = recommendationDetails({
      calls: 120,
      equality_columns: '[customer_id]',
      inequality_columns: '',
      avg_user_impact: 87.5,
      source: 'optimizer',
      something_new: 4,
      flag: true,
      nothing: null,
    });
    expect(details.map((d) => [d.key, d.kind])).toEqual([
      ['source', 'text'],
      ['equality_columns', 'text'],
      ['avg_user_impact', 'percent'],
      ['calls', 'count'],
      ['flag', 'text'],
      ['something_new', 'number'],
    ]);
    expect(recommendationDetails({ max_seconds: 400, ratio: 2.5, size_bytes: 1024 })).toEqual([
      { key: 'max_seconds', kind: 'seconds', value: 400 },
      { key: 'ratio', kind: 'ratio', value: 2.5 },
      { key: 'size_bytes', kind: 'bytes', value: 1024 },
    ]);
  });

  it('T-UI-450d a full disk ranks right after long running statements of the same severity', () => {
    const sorted = sortRecommendations([
      recommendation('query_regression', { severity: 'warning' }),
      recommendation('disk_queue_depth', { severity: 'warning' }),
      recommendation('low_storage', { severity: 'warning' }),
      recommendation('long_running', { severity: 'warning' }),
    ]);
    expect(sorted.map((r) => r.kind)).toEqual([
      'long_running',
      'low_storage',
      'disk_queue_depth',
      'query_regression',
    ]);
  });

  it('T-UI-450d the CloudWatch evidence of the managed database recommendations by its kind', () => {
    const details = recommendationDetails({
      source: 'cloudwatch',
      storage_autoscaling: true,
      max_allocated_storage_bytes: 4096,
      allocated_storage_bytes: 2048,
      free_storage_bytes: 1024,
      free_storage_percent: 12.5,
      minutes: 60,
      max_disk_queue_depth: 12,
      avg_disk_queue_depth: 6.1,
    });
    expect(details.map((d) => [d.key, d.kind])).toEqual([
      ['source', 'text'],
      ['avg_disk_queue_depth', 'number'],
      ['max_disk_queue_depth', 'number'],
      ['minutes', 'count'],
      ['free_storage_percent', 'percent'],
      ['free_storage_bytes', 'bytes'],
      ['allocated_storage_bytes', 'bytes'],
      ['max_allocated_storage_bytes', 'bytes'],
      ['storage_autoscaling', 'text'],
    ]);
  });
});

function node(id: number, parent: number | null, operation: string): PlanNodeRow {
  return {
    id,
    parent_id: parent,
    operation: untrusted(operation),
    object: null,
    index: null,
    detail: null,
    estimated_rows: null,
    total_cost: null,
  };
}

describe('T-UI-dbm-27 plans from the server node rows', () => {
  it('T-UI-dbm-27 the tree of the rows: root, children in order, cost and detail kept', () => {
    const rows = [
      { ...node(1, null, 'Hash Join'), total_cost: 200, detail: untrusted('Hash Cond: (a = b)') },
      { ...node(2, 1, 'Seq Scan'), object: untrusted('orders'), total_cost: 120 },
      { ...node(3, 1, 'Index Scan'), index: untrusted('customers_pkey'), total_cost: 8 },
    ];
    const view = planFromNodes(rows, 'postgresql_json');
    expect(view?.nodeCount).toBe(3);
    expect(view?.totalCost).toBe(200);
    expect(view?.root.operation).toBe('Hash Join');
    expect(view?.root.category).toBe('join');
    expect(view?.root.details).toEqual([['detail', 'Hash Cond: (a = b)']]);
    expect(view?.root.children.map((c) => [c.id, c.operation, c.category])).toEqual([
      ['0.0', 'Seq Scan', 'scan'],
      ['0.1', 'Index Scan', 'index'],
    ]);
    // A SQL Server "Index Scan" reads the whole index: a scan, not index access.
    expect(planFromNodes(rows, 'sqlserver_xml')?.root.children[1]?.category).toBe('scan');
    expect(planFromNodes([])).toBeNull();
  });

  it('T-UI-dbm-27 orphans and parent cycles hang under the root; no row is lost', () => {
    const view = planFromNodes([
      node(1, null, 'Sort'),
      node(2, 1, 'Seq Scan'),
      node(5, 99, 'Orphan'),
      node(7, 8, 'Cycle A'),
      node(8, 7, 'Cycle B'),
      node(2, 1, 'Duplicate id'),
    ]);
    expect(view?.nodeCount).toBe(5);
    const names = view?.root.children.map((c) => String(c.operation));
    expect(names).toEqual(['Seq Scan', 'Orphan', 'Cycle A']);
    expect(view?.root.children[2]?.children.map((c) => String(c.operation))).toEqual(['Cycle B']);
    // Every node id is unique.
    const ids: string[] = [];
    const walk = (n: NonNullable<typeof view>['root']): void => {
      ids.push(n.id);
      n.children.forEach(walk);
    };
    if (view !== null) {
      walk(view.root);
    }
    expect(new Set(ids).size).toBe(ids.length);
  });

  it('T-UI-dbm-27 the engine document first; its node rows when it does not read', () => {
    const readable = planViewOf({ ...planAnswer('501', '1001'), last_seen: T0 });
    expect(readable?.root.operation).toBe('Index Scan');
    expect(readable?.root.object).toBe('orders');
    const unreadable = planViewOf({
      ...planAnswer('501', '1001', { plan: untrusted('{not json') }),
      last_seen: T0,
    });
    expect(unreadable?.root.operation).toBe('Index Scan');
    expect(unreadable?.nodeCount).toBe(1);
    const neither = planViewOf({
      ...planAnswer('501', '1001', { plan: untrusted(''), nodes: [] }),
      last_seen: T0,
    });
    expect(neither).toBeNull();
  });
});
